package app.smsmail

import android.app.Activity
import android.app.Instrumentation
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import org.linphone.core.Call
import org.linphone.core.Core
import org.linphone.core.CoreListenerStub
import org.linphone.core.Factory
import java.io.File
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Checks calls through LinphoneHub on a real phone, without accounts, server or SIM:
 * a second Linphone in this process plays the iPhone, answers, sends a tone and
 * measures what it hears.
 *
 *   ./gradlew :app:installDebug :app:installDebugAndroidTest
 *   adb shell am instrument -w app.smsmail.test/app.smsmail.LinphoneCheck
 *
 * Refuses to run if a Linphone account is set up, so it can't disturb one.
 */
class LinphoneCheck : Instrumentation() {
    private val report = StringBuilder()
    private fun note(s: String) { Log.i("LinphoneCheck", s); report.append(s).append('\n') }

    override fun onCreate(arguments: Bundle?) { super.onCreate(arguments); start() }

    override fun onStart() {
        super.onStart()
        val ok = try { check(targetContext); true } catch (e: Throwable) { note("FAILED: $e\n${Log.getStackTraceString(e).take(900)}"); false }
        finish(if (ok) Activity.RESULT_OK else Activity.RESULT_CANCELED,
            Bundle().apply { putString(REPORT_KEY_STREAMRESULT, "\n$report") })
    }

    private fun field(name: String) = LinphoneHub::class.java.getDeclaredField(name).apply { isAccessible = true }

    private fun check(ctx: Context) {
        val store = Store(ctx)
        // Its own account may be left over from a run that was cut off.
        check(store.linphone().let { it == null || it.domain == NOWHERE }) { "a Linphone account is set up on this phone" }
        check(LinphoneHub.supported(ctx)) { "Linphone isn't supported here" }
        check(store.isLan()) { "SmsMail isn't in iPhone mode" }
        val port = 15070
        store.setLinphone(Store.LinphoneAccount("smsmail", NOWHERE, "unused", "iphone@127.0.0.1:$port;transport=tcp"))
        var fake: FakeIphone? = null
        try {
            val begin = System.currentTimeMillis()
            LinphoneHub.sync(ctx)
            while (LinphoneHub.state in setOf("Off", "Starting") && System.currentTimeMillis() - begin < 40_000) Thread.sleep(100)
            note("started in ${System.currentTimeMillis() - begin} ms")
            Thread.sleep(1500)
            note("hub: ${LinphoneHub.state}; ${LinphoneHub.problem ?: "sound card loaded"}")
            check(field("core").get(LinphoneHub) != null) { "Linphone did not start" }
            val files = LinphoneHub.files(ctx)
            note("files: " + files.joinToString { "${it.name} (${it.length()})" })
            check(files.none { f -> f.readBytes().toString(Charsets.ISO_8859_1).let { "iphone@" in it || "SQLite format" in it || "[sip]" in it } }) {
                "Linphone's files are readable"
            }
            check(files.size > 3) { "expected Linphone's databases too" }
            fake = FakeIphone(ctx, port)
            // Send calls straight to it instead of to a server, and carry on as if one had accepted the account.
            val core = field("core").get(LinphoneHub) as Core
            val keys = StringBuffer()
            @Suppress("UNCHECKED_CAST")
            (field("h\$delegate").get(LinphoneHub) as Lazy<Handler>).value.post {
                core.addListener(object : CoreListenerStub() {
                    override fun onDtmfReceived(core: Core, call: Call, dtmf: Int) { keys.append(dtmf.toChar()) }
                })
                val account = core.defaultAccount!!
                account.params = account.params.clone().apply {
                    isRegisterEnabled = false
                    natPolicy = null
                    serverAddress = Factory.instance().createAddress("sip:127.0.0.1:$port;transport=tcp")
                }
            }
            Thread.sleep(1500)
            field("registered").setBoolean(LinphoneHub, true)
            val done = CountDownLatch(1)
            var result = ""
            LinphoneHub.testCall { result = it; done.countDown() }
            // Four seconds in, press 5 on the iPhone and listen to what would go into the SIM's call.
            while (fake.levels.size < 40 && done.count > 0) Thread.sleep(50)
            fake.press('5')
            var tone = 0.0
            val frame = ByteArray(AudioPipe.FRAME_BYTES)
            val until = System.currentTimeMillis() + 1500
            while (System.currentTimeMillis() < until)
                if (LinphoneCard.take(frame, 20)) tone = maxOf(tone, minOf(level(frame, 770.0), level(frame, 1336.0)))
            note("key 5: received \"$keys\", its tone in the voice ${tone.toInt()}")
            check(done.await(30, TimeUnit.SECONDS)) { "no answer in 30 s; ${LinphoneHub.problem}; ${fake.log}" }
            Thread.sleep(1500)
            note("result: $result")
            note("iPhone saw: ${fake.log}")
            check(keys.toString() == "5") { "the key didn't arrive" }
            // SimCalls.key makes the tone, so Linphone must not play it as well.
            check(tone < 1000) { "the key's tone would be sent twice" }
            check("was heard" in result) { "nothing came back from the iPhone" }
            // From a second into the call to its end: the chord never stops, so the level mustn't drop.
            val heard = fake.levels.drop(10).dropLast(5)
            note("iPhone heard: ${heard.size} readings, ${heard.minOrNull()}..${heard.maxOrNull()} dB")
            check(heard.size > 50 && heard.all { it > -40 }) { "the iPhone didn't hear SmsMail steadily: ${fake.levels}" }
        } finally {
            fake?.stop()
            LinphoneHub.forget(ctx)
            Thread.sleep(2500)
        }
        check(LinphoneHub.files(ctx).isEmpty()) { "left behind: ${LinphoneHub.files(ctx)}" }
        note("OK")
    }

    private val RATE = 16000
    /** Nothing listens on port 9, so the sign-in fails and stays on this phone. */
    private val NOWHERE = "127.0.0.1:9"

    /** How strong one frequency is in a frame (Goertzel). */
    private fun level(pcm: ByteArray, hz: Double): Double {
        val n = pcm.size / 2
        val k = 2 * Math.cos(2 * Math.PI * hz / RATE)
        var a = 0.0; var b = 0.0
        for (i in 0 until n) {
            val v = ((pcm[2 * i + 1].toInt() shl 8) or (pcm[2 * i].toInt() and 0xFF)) + k * a - b
            b = a; a = v
        }
        return 2 * Math.sqrt(Math.max(0.0, a * a + b * b - k * a * b)) / n
    }

    private inner class FakeIphone(val ctx: Context, port: Int) {
        val log = StringBuffer()
        private val h = Handler(HandlerThread("fake-iphone").apply { start() }.looper)
        /** Loudness of what arrives, in dB, every 100 ms of the call. */
        val levels = Collections.synchronizedList(ArrayList<Int>())
        private val tone = File(ctx.cacheDir, "fake-says.wav")
        private lateinit var core: Core
        private var running = true

        init {
            wav(tone, 12)
            h.post {
                val f = Factory.instance()
                core = f.createCore(null, null, ctx)
                core.isAutoIterateEnabled = false
                core.isNativeRingingEnabled = false
                core.config.setInt("audio", "android_disable_audio_focus_requests", 1)
                core.config.setInt("audio", "android_pause_calls_when_audio_focus_lost", 0)
                core.transports = core.transports.apply { udpPort = 0; tlsPort = 0; tcpPort = port }
                core.useFiles = true
                core.playFile = tone.path
                core.ring = null
                core.addListener(object : CoreListenerStub() {
                    override fun onCallStateChanged(c: Core, call: Call, s: Call.State, message: String) {
                        log.append("$s ")
                        if (s == Call.State.IncomingReceived) {
                            log.append("(from \"${call.remoteAddress.displayName}\") ")
                            h.postDelayed({ call.accept() }, 500)
                        }
                        if (s == Call.State.StreamsRunning) log.append("(${call.currentParams.usedAudioPayloadType?.mimeType}) ")
                    }
                })
                core.start()
                object : Runnable { override fun run() { if (running) { core.iterate(); h.postDelayed(this, 20) } } }.run()
                object : Runnable { override fun run() {
                    core.currentCall?.takeIf { it.state == Call.State.StreamsRunning }?.let { levels += Math.max(it.playVolume, -120f).toInt() }
                    if (running) h.postDelayed(this, 100)
                } }.run()
            }
            Thread.sleep(2500)
        }

        fun press(key: Char) { h.post { core.currentCall?.sendDtmf(key) } }

        fun stop() {
            h.post { running = false; core.stop() }
            Thread.sleep(1500)
            h.looper.quit(); tone.delete()
        }

        private fun wav(f: File, seconds: Int) {
            val n = RATE * seconds
            val b = java.nio.ByteBuffer.allocate(44 + n * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            b.put("RIFF".toByteArray()).putInt(36 + n * 2).put("WAVEfmt ".toByteArray()).putInt(16).putShort(1).putShort(1)
                .putInt(RATE).putInt(RATE * 2).putShort(2).putShort(16).put("data".toByteArray()).putInt(n * 2)
            for (i in 0 until n) b.putShort((5000 * Math.sin(2 * Math.PI * 700 * i / RATE)).toInt().toShort())
            f.writeBytes(b.array())
        }
    }
}
