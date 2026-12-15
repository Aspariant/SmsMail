package app.smsmail

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.WindowManager
import android.widget.CheckBox
import android.widget.TextView
import org.json.JSONObject

/**
 * Call audio test through the ESP32 call bridge, without making a call.
 *
 * On the phone you carry:
 *  - "Wi-Fi echo": the bridge sends your audio straight back. Tests Wi-Fi only.
 *  - "Full call path": run the SIM phone's side too. The SIM phone opens call
 *    audio to the bridge over Bluetooth and plays a soft chord into it; this
 *    phone sends a different one (or your voice) back. Each side counts what arrives
 *    and the gaps in it, with Bluetooth as busy as in a real call.
 * On the SIM phone: its side of the full test.
 *
 * Results are on screen and in the log: adb logcat -s SmsMailAudio
 * Start from adb: am start -n app.smsmail/.AudioTestActivity --es mode echo|call|sco
 */
class AudioTestActivity : Activity() {

    companion object {
        const val EXTRA_MODE = "mode"
        private const val MIC_REQUEST = 41
        private val CHORD_RX = doubleArrayOf(440.0, 554.37, 659.25)  // A major: the phone you carry sends this
        private val CHORD_SIM = doubleArrayOf(349.23, 440.0, 523.25) // F major: the SIM phone sends this
        private const val TONE_LEVEL = 3000 // RMS at the top of the swell, about a speaking voice

        /** The screen whose test is running: one test at a time, or the bridge gets two audio streams. */
        private var current: AudioTestActivity? = null
    }

    private val main = Handler(Looper.getMainLooper())
    private lateinit var ui: Kit
    private lateinit var store: Store
    private lateinit var out: TextView
    private lateinit var cbTone: CheckBox
    private var mode: String? = null
    private var started = 0L
    private var lastLog = 0L

    // The phone you carry
    private var pipe: AudioPipe? = null
    private val meterIn = GapMeter()
    @Volatile private var bridgeStats: JSONObject? = null
    private var bridgeBase: JSONObject? = null
    private var udpBase = IntArray(6)

    // The SIM phone
    private var sco: ScoSide? = null

    private val tick = object : Runnable {
        override fun run() {
            if (mode == null) return
            if (store.isReceiver()) BridgeHub.send(JSONObject().put("t", "stats"))
            show()
            main.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        ui = Kit.install(this)
        super.onCreate(savedInstanceState)
        title = "Call audio test"
        store = Store(this)
        if (Build.VERSION.SDK_INT >= 27) { setShowWhenLocked(true); setTurnScreenOn(true) }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
            WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)

        val bar = ui.TopBar("Call audio test", back = true)
        val page = ui.scrollPage(bar, largeTitle = "Call audio test")
        val col = page.column
        val buttons = ui.col()
        if (store.isReceiver()) {
            col.addView(ui.note("Tests call audio through the call bridge without a call. " +
                "Wi-Fi echo: the bridge sends your audio straight back (Bluetooth stays idle). " +
                "Full call path: also start the test on the SIM phone (SmsMail → Settings → Test call audio); " +
                "audio then goes through Bluetooth as in a real call."), ui.lp(l = 4, r = 4, b = 16))
            val g = ui.group()
            val (row, cb) = ui.switchRow("Send a soft test sound", "Instead of my voice", Icons.WAVES, true) {}
            cbTone = cb
            g.addView(row, ui.lp())
            col.addView(g, ui.lp(b = 16))
            buttons.addView(ui.button("Wi-Fi echo test", Kit.B.FILLED, Icons.WIFI) { start("echo") }, ui.lp())
            buttons.addView(ui.button("Full call path test", Kit.B.TONAL, Icons.CALL) { start("call") }, ui.lp(t = 4))
        } else {
            col.addView(ui.note("The SIM phone's side of the call audio test. Start the full call path " +
                "test on the phone you carry first, then here: this phone opens call audio to the bridge over " +
                "Bluetooth, plays a tone into it and listens for the other phone's."), ui.lp(l = 4, r = 4, b = 16))
            cbTone = CheckBox(this)
            buttons.addView(ui.button("Start", Kit.B.FILLED, Icons.PLAY) { start("sco") }, ui.lp())
        }
        buttons.addView(ui.button("Stop", Kit.B.OUTLINED, Icons.STOP) { stop(); show() }, ui.lp(t = 4))
        col.addView(buttons, ui.lp())
        col.addView(ui.header("Results"))
        val results = ui.group()
        val box = results.block(ui.col())
        out = ui.text("Nothing measured yet.", Kit.T.BODY_S, ui.p.onSurface).apply {
            typeface = android.graphics.Typeface.MONOSPACE
            setTextIsSelectable(true)
        }
        box.addView(out, ui.lp())
        col.addView(results, ui.lp())
        ui.setContent(page.view)
        ui.enter(col)

        // From adb, for testing; other apps can open this screen but not start a test.
        val debuggable = applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0
        if (debuggable) intent?.getStringExtra(EXTRA_MODE)?.let { m -> main.post { start(m) } }
    }

    override fun onStop() {
        // A test left running in the background would keep the bridge busy and
        // stack up under the next one.
        if (!isChangingConfigurations) { stop(); show() }
        super.onStop()
    }

    override fun onDestroy() {
        stop()
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == MIC_REQUEST && Compat.hasPermission(this, Manifest.permission.RECORD_AUDIO)) {
            pendingMode?.let { start(it) }
        }
        pendingMode = null
    }

    private var pendingMode: String? = null

    private fun start(m: String) {
        stop()
        current?.let { if (it !== this) { it.stop(); it.show() } }
        if (!Compat.hasPermission(this, Manifest.permission.RECORD_AUDIO)) {
            pendingMode = m
            if (Build.VERSION.SDK_INT >= 23) requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), MIC_REQUEST)
            return
        }
        val err = if (m == "sco") startSimSide() else startReceiverSide(m)
        if (err != null) { out.text = err; log(err); return }
        mode = m
        current = this
        started = System.currentTimeMillis()
        log("test started: $m")
        main.post(tick)
    }

    private fun stop() {
        val m = mode ?: return
        mode = null
        if (current === this) current = null
        main.removeCallbacks(tick)
        if (m == "sco") {
            sco?.stop(); sco = null
        } else {
            BridgeHub.send(JSONObject().put("t", "test").put("mode", "off"))
            BridgeHub.testSink = null
            BridgeHub.statsListener = null
            pipe?.stop(); pipe = null
            (getSystemService(Context.AUDIO_SERVICE) as AudioManager).mode = AudioManager.MODE_NORMAL
        }
        log("test stopped: " + summary().replace('\n', ' '))
    }

    // ---- the phone you carry ----

    private fun startReceiverSide(m: String): String? {
        if (!BridgeHub.isConnected) return "The call bridge isn't connected. Check Settings → Call bridge."
        if (CallManager.state != CallManager.State.IDLE && CallManager.state != CallManager.State.ENDED) {
            return "There's a call going on: try again after it."
        }
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        am.mode = AudioManager.MODE_IN_COMMUNICATION
        val rec = AudioPipe.newRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
            ?: AudioPipe.newRecord(MediaRecorder.AudioSource.MIC)
        val track = AudioPipe.newVoiceTrack()
        if (rec == null || track == null) {
            rec?.release(); track?.release()
            am.mode = AudioManager.MODE_NORMAL
            return "This phone's microphone is busy"
        }
        val p = AudioPipe(rec, track, { BridgeHub.sendAudio(it) }, boost = true)
        p.tone = if (cbTone.isChecked) AudioPipe.Companion.Tone(CHORD_RX, TONE_LEVEL) else null
        pipe = p
        meterIn.reset()
        bridgeStats = null; bridgeBase = null
        val a = BridgeHub.audio
        udpBase = if (a != null) intArrayOf(a.sent, a.received, a.lost, a.late, a.rttCount, a.sendFailed) else IntArray(6)
        a?.let { it.resetRtt() }
        BridgeHub.statsListener = { s -> if (bridgeBase == null) bridgeBase = s; bridgeStats = s }
        BridgeHub.testSink = { _, pcm, lost ->
            if (lost > 0) { p.lost(lost * 2); meterIn.missing(lost * 2) }
            var off = 0
            while (off + AudioPipe.FRAME_BYTES <= pcm.size) {
                val f = pcm.copyOfRange(off, off + AudioPipe.FRAME_BYTES)
                meterIn.frame(AudioPipe.rms(f))
                p.play(f)
                off += AudioPipe.FRAME_BYTES
            }
        }
        p.start()
        BridgeHub.send(JSONObject().put("t", "test").put("mode", m))
        BridgeHub.keepAlive()
        return null
    }

    // ---- the SIM phone ----

    private fun startSimSide(): String? {
        if (Build.VERSION.SDK_INT < 31) return "This part of the test needs Android 12 or newer."
        val s = ScoSide(this)
        val err = s.start()
        if (err != null) return err
        sco = s
        return null
    }

    // ---- results ----

    private fun show() {
        out.text = summary()
        val now = System.currentTimeMillis()
        if (mode != null && now - lastLog >= 2000) {
            lastLog = now
            log(summary().replace("\n", " | "))
        }
    }

    private fun summary(): String {
        val secs = if (started > 0) (System.currentTimeMillis() - started) / 1000 else 0
        val sb = StringBuilder()
        val m = mode
        if (!store.isReceiver()) {
            val s = sco
            sb.append(if (m != null) "Running, ${secs}s\n" else "Stopped\n")
            if (s != null) sb.append(s.describe())
            return sb.toString()
        }
        sb.append(when (m) {
            "echo" -> "Wi-Fi echo test, ${secs}s (Bluetooth idle)\n"
            "call" -> "Full call path test, ${secs}s\n"
            else -> "Stopped\n"
        })
        val bs = bridgeStats
        val base = bridgeBase
        if (bs != null) {
            val rssi = bs.optInt("rssi")
            sb.append("Bridge Wi-Fi signal: ").append(if (rssi == 0) "not connected" else "$rssi dBm, ${signalWord(rssi)}").append('\n')
        }
        val a = BridgeHub.audio
        if (a == null) {
            sb.append("Call audio: over the TCP link (this bridge has no UDP audio)\n")
        } else {
            if (!a.working) sb.append("UDP: the bridge isn't answering, audio falls back to TCP\n")
            val sent = a.sent - udpBase[0]
            val failed = a.sendFailed - udpBase[5]
            if (bs != null && base != null) {
                val got = bs.optInt("rx") - base.optInt("rx")
                val lost = bs.optInt("lost") - base.optInt("lost")
                sb.append("To the bridge: sent $sent, it got $got, lost $lost (${pct(lost, got + lost)})")
                if (failed > 0) sb.append(", $failed not sent")
                sb.append('\n')
            } else {
                sb.append("To the bridge: sent $sent\n")
            }
            val got = a.received - udpBase[1]
            val lost = a.lost - udpBase[2]
            sb.append("From the bridge: got $got, lost $lost (${pct(lost, got + lost)}), jitter ${"%.0f".format(a.jitterMs)} ms\n")
            if (m == "echo" || a.rttCount > 0) {
                val n = a.rttCount
                if (n > 0) sb.append("Round trip: ${a.rttSum / n} ms average, ${a.rttMax} ms worst\n")
            }
        }
        val p = pipe
        if (p != null) {
            val total = p.totalPlayed + p.totalConcealed
            sb.append("Played: ${p.totalPlayed} frames, filled in ${p.totalConcealed} (${pct(p.totalConcealed, total)}), " +
                "ran dry ${p.totalUnderruns}×, cushion ${p.target * 20} ms\n")
        }
        if (meterIn.frames > 0) {
            sb.append("Arriving: ${meterIn.describe()}")
            if (m == "call") sb.append(" (the SIM phone's sound leaves at up to $TONE_LEVEL)")
            sb.append('\n')
        }
        if (bs != null) {
            sb.append("Bridge: Bluetooth call audio ").append(
                if (bs.optBoolean("sco")) (if (bs.optBoolean("wideband")) "on, wideband" else "on, narrowband") else "off"
            )
            if (bs.optBoolean("sco") && bs.has("gapms")) {
                // "starved": Wi-Fi left the bridge short, usually covered by the Bluetooth
                // queue; "gapms": what the SIM phone actually heard missing.
                val starved = bs.optInt("starved") - (base?.optInt("starved") ?: 0)
                sb.append(", gaps to the SIM phone ${bs.optInt("gapms")} ms in total (ran short $starved×")
                if (bs.has("queue")) sb.append(", Bluetooth queue ${bs.optInt("queue")} ms")
                sb.append(")")
            }
            sb.append(", ${bs.optInt("heap") / 1024} KB free")
            if (bs.has("heapmin")) sb.append(" (lowest ${bs.optInt("heapmin") / 1024} KB)")
            if (bs.has("up")) {
                val up = bs.optInt("up")
                sb.append(", running ${if (up < 120) "$up s" else "${up / 60} min"} since its last start (${bs.optString("reset")})")
            }
            sb.append('\n')
        }
        return sb.toString()
    }

    private fun log(s: String) = Log.i(CallBridge.TAG, "audio test: $s")

    /**
     * The SIM phone's side: call audio to the bridge (as for a car kit, but
     * without a call), a soft chord into it, and a gap count of what comes back.
     */
    @SuppressLint("MissingPermission")
    private class ScoSide(private val ctx: Context) {
        private val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        @Volatile private var running = false
        private val meter = GapMeter()
        private var device: AudioDeviceInfo? = null
        private var rec: android.media.AudioRecord? = null
        private var track: android.media.AudioTrack? = null

        @android.annotation.TargetApi(31)
        fun start(): String? {
            val dev = am.availableCommunicationDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
                ?: return "The call bridge isn't connected to this phone over Bluetooth."
            am.mode = AudioManager.MODE_IN_COMMUNICATION
            if (!am.setCommunicationDevice(dev)) {
                am.mode = AudioManager.MODE_NORMAL
                return "Android wouldn't send call audio to the bridge."
            }
            device = dev
            val r = AudioPipe.newRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
            val t = AudioPipe.newVoiceTrack()
            if (r == null || t == null) {
                r?.release(); t?.release()
                stop()
                return "This phone's microphone is busy"
            }
            rec = r; track = t
            running = true
            Thread({
                val tone = AudioPipe.Companion.Tone(CHORD_SIM, TONE_LEVEL)
                try {
                    t.play()
                    while (running) { val f = tone.next(); t.write(f, 0, f.size) }
                } catch (_: Exception) { }
            }, "smsmail-test-play").start()
            Thread({
                val buf = ByteArray(AudioPipe.FRAME_BYTES)
                try {
                    r.startRecording()
                    while (running) {
                        var got = 0
                        while (got < buf.size && running) {
                            val n = r.read(buf, got, buf.size - got)
                            if (n <= 0) { Thread.sleep(5); continue }
                            got += n
                        }
                        if (running) meter.frame(AudioPipe.rms(buf))
                    }
                } catch (_: Exception) { }
            }, "smsmail-test-rec").start()
            return null
        }

        fun stop() {
            running = false
            try { rec?.stop() } catch (_: Exception) { }
            try { rec?.release() } catch (_: Exception) { }
            try { track?.stop() } catch (_: Exception) { }
            try { track?.release() } catch (_: Exception) { }
            rec = null; track = null
            if (Build.VERSION.SDK_INT >= 31) am.clearCommunicationDevice()
            am.mode = AudioManager.MODE_NORMAL
        }

        fun describe(): String {
            val open = Build.VERSION.SDK_INT >= 31 && am.communicationDevice?.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
            return "Bluetooth call audio to the bridge: ${if (open) "open" else "not open"}\n" +
                "Sending a soft chord at about $TONE_LEVEL\n" +
                "Arriving from the other phone: ${meter.describe()} (its sound leaves at up to $TONE_LEVEL)\n"
        }
    }
}

/** Gaps in a steady test tone: 20 ms frames well below the tone's usual level, or missing. */
class GapMeter {
    @Volatile var frames = 0; private set
    @Volatile private var gaps = 0
    @Volatile private var dropouts = 0
    @Volatile private var level = 0.0
    private var inGap = false

    fun reset() { frames = 0; gaps = 0; dropouts = 0; level = 0.0; inGap = false }

    @Synchronized fun frame(rms: Int) {
        if (level == 0.0) {
            if (rms > 300) level = rms.toDouble() else return // not started yet
        }
        frames++
        val gap = rms < level * 0.3
        if (gap) { gaps++; if (!inGap) dropouts++ } else level = level * 0.95 + rms * 0.05
        inGap = gap
    }

    @Synchronized fun missing(n: Int) {
        if (level == 0.0) return
        frames += n; gaps += n
        if (!inGap) dropouts++
        inGap = true
    }

    fun describe(): String =
        if (frames == 0) "nothing yet"
        else "level ${level.toInt()}, gaps ${pct(gaps, frames)} of the time ($dropouts dropouts)"
}

private fun pct(part: Int, whole: Int): String =
    if (whole <= 0) "0%" else "%.1f%%".format(100.0 * part / whole)

private fun signalWord(rssi: Int): String = when {
    rssi >= -67 -> "good"
    rssi >= -75 -> "fair"
    rssi >= -82 -> "weak"
    else -> "very weak: move the bridge closer to the router"
}
