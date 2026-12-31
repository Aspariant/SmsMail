package app.smsmail

import android.annotation.SuppressLint
import android.annotation.TargetApi
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Build
import android.util.Log

/**
 * "system" call audio on a rooted SIM phone: reads the caller straight from the
 * call and plays the other phone's voice straight into it, without speaker or
 * microphone. Needs SmsMail as a privileged system app (RootSetup), except on
 * Broadcom phones, where root access is enough (RootPipe).
 *
 * Hearing the caller works the same almost everywhere (VOICE_DOWNLINK). Speaking
 * into the call depends on the phone's audio driver, so there is one [Route]
 * per way of doing it, tried in order.
 *
 * The MediaTek and Samsung routes, and the Android 8 recorder workaround in
 * AudioPipe, are based on gsm2sip (https://github.com/pulpoff/gsm2sip),
 * MIT License, Copyright (c) 2026 pulpoff.
 */
object RootAudio {
    enum class Route(val title: String) {
        /** Broadcom "capri": the driver's call streams, through a small root program (RootPipe). */
        BROADCOM("Broadcom"),
        /** Android 13+: the call audio interception API. */
        ANDROID("Android call audio"),
        /** MediaTek driver: voice played during a call goes to the modem's background-sound player. */
        MEDIATEK("MediaTek"),
        /** Android 6+: an audio output that leads into the call. */
        TELEPHONY("telephony output"),
        /** Samsung's own switch for forwarding a call's audio. Known to work on one Galaxy A10 firmware. */
        SAMSUNG("Samsung call forwarding, experimental"),
        /** The caller can be heard, but there's no known way to speak into the call. */
        LISTEN_ONLY("listen only"),
    }

    private const val TAG = CallBridge.TAG
    private const val PREFS = "root_audio"
    private const val SAMSUNG_KEY = "g_call_forwarding_enable"

    /** Chips whose driver is known to take the MediaTek switches. */
    private val MEDIATEK_KNOWN = listOf("mt6735", "mt6737", "mt6753", "mt6765")

    // The driver starts with our voice muted towards the caller and playing on the
    // earpiece. Turn that around, and take this phone's own mic and earpiece out.
    private val MEDIATEK_ON = listOf(
        "Set_BGS_UL_Mute=0", "Set_BGS_DL_Mute=1", "Set_SpeechCall_UL_Mute=1", "Set_SpeechCall_DL_Mute=1")
    private val MEDIATEK_OFF = listOf(
        "Set_BGS_UL_Mute=1", "Set_BGS_DL_Mute=0", "Set_SpeechCall_UL_Mute=0", "Set_SpeechCall_DL_Mute=0")

    /** The route carrying a call right now. */
    @Volatile var current: Route? = null
        private set
    private var keeper: Thread? = null

    /** The routes to try on a phone like this, best first. */
    fun routesFor(
        platform: String, interceptable: Boolean, telephonyOut: Boolean, samsungReply: String, rootPipe: Boolean = false,
    ): List<Route> {
        val chip = platform.lowercase()
        val known = MEDIATEK_KNOWN.any { chip.startsWith(it) }
        val mediatek = known || Regex("^mt\\d{4}").containsMatchIn(chip)
        val out = ArrayList<Route>()
        if (rootPipe) out += Route.BROADCOM
        if (known) out += Route.MEDIATEK
        if (interceptable) out += Route.ANDROID
        if (mediatek && !known) out += Route.MEDIATEK
        if (telephonyOut) out += Route.TELEPHONY
        if (samsungReply == "$SAMSUNG_KEY=false" || samsungReply == "$SAMSUNG_KEY=true") out += Route.SAMSUNG
        out += Route.LISTEN_ONLY
        return out
    }

    private fun routes(ctx: Context, am: AudioManager): List<Route> = routesFor(
        platform(),
        Build.VERSION.SDK_INT >= 33 && Intercept33.supported(am),
        // Android refuses this output to apps that may not change the phone state.
        Build.VERSION.SDK_INT >= 23 && Telephony23.output(am) != null &&
            Compat.hasPermission(ctx, "android.permission.MODIFY_PHONE_STATE"),
        try { am.getParameters(SAMSUNG_KEY) ?: "" } catch (_: Exception) { "" },
        RootPipe.isOn(ctx),
    )

    /** The route this phone would use, for the status screens. */
    fun expected(ctx: Context): Route =
        routes(ctx, ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager).first()

    val isMediaTek: Boolean get() = Regex("^mt\\d{4}").containsMatchIn(platform().lowercase())

    /** Starts carrying the call; null if no route opens (or speaker mode would do better). */
    fun open(ctx: Context, onFrame: (ByteArray) -> Unit): AudioPipe? {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        waitForCall(am)
        val routes = routes(ctx, am)
        Log.i(TAG, "root audio: chip=${platform()} mode=${am.mode} routes=$routes ${devices(am)}")
        for (route in routes) {
            // Speaker mode carries both voices; listening only carries one.
            if (route == Route.LISTEN_ONLY && BridgeAccessibility.isEnabled(ctx)) return null
            val pipe = try {
                openRoute(ctx, am, route, onFrame)
            } catch (e: Throwable) {
                Log.w(TAG, "route $route failed: $e"); null
            }
            if (pipe != null) {
                Log.i(TAG, "route $route open")
                current = route
                pipe.start()
                return pipe
            }
            restore(ctx)
        }
        return null
    }

    /** After the pipe has stopped: gives the call back to this phone's own microphone and earpiece. */
    fun close(ctx: Context) {
        if (current != null) restore(ctx)
    }

    /**
     * If SmsMail was killed in the middle of a relayed call, the driver may still
     * have this phone's microphone muted, which would spoil its next calls too.
     */
    fun recover(ctx: Context) {
        if (current == null) restore(ctx)
    }

    private fun openRoute(ctx: Context, am: AudioManager, route: Route, onFrame: (ByteArray) -> Unit): AudioPipe? =
        when (route) {
            Route.BROADCOM -> RootPipe.open(ctx)?.let { AudioPipe(it, it, onFrame) }
            Route.ANDROID -> Intercept33.open(am, onFrame)
            Route.MEDIATEK -> {
                // The driver scales the injected voice by the call volume.
                change(ctx, am, MEDIATEK_ON, MEDIATEK_OFF, AudioManager.STREAM_VOICE_CALL)
                pipe(AudioPipe.newRecord(MediaRecorder.AudioSource.VOICE_DOWNLINK), AudioPipe.newVoiceTrack(), onFrame)
                    ?.also { keepApplied(am, MEDIATEK_ON) }
            }
            Route.TELEPHONY -> {
                val rec = AudioPipe.newRecord(MediaRecorder.AudioSource.VOICE_DOWNLINK)
                val track = AudioPipe.newVoiceTrack()
                if (rec != null && track != null && !Telephony23.connect(am, rec, track)) {
                    rec.release(); track.release(); null
                } else pipe(rec, track, onFrame)
            }
            Route.SAMSUNG -> {
                // The driver scales the injected voice by the media volume.
                change(ctx, am, listOf("$SAMSUNG_KEY=true"), listOf("$SAMSUNG_KEY=false"), AudioManager.STREAM_MUSIC)
                if (am.getParameters(SAMSUNG_KEY) != "$SAMSUNG_KEY=true") null
                else {
                    // Recording while the driver switches over can crash Samsung's audio service.
                    Thread.sleep(300)
                    pipe(AudioPipe.newRecord(MediaRecorder.AudioSource.VOICE_DOWNLINK), AudioPipe.newMediaTrack(), onFrame)
                }
            }
            Route.LISTEN_ONLY ->
                pipe(AudioPipe.newRecord(MediaRecorder.AudioSource.VOICE_DOWNLINK), AudioPipe.newVoiceTrack(), onFrame)
        }

    private fun pipe(rec: AudioRecord?, track: AudioTrack?, onFrame: (ByteArray) -> Unit): AudioPipe? {
        if (rec != null && track != null) return AudioPipe(rec, track, onFrame)
        Log.w(TAG, "recorder=${rec != null} player=${track != null}")
        rec?.release(); track?.release()
        return null
    }

    /** The driver only takes its call settings once the call's audio is up. */
    private fun waitForCall(am: AudioManager) {
        val deadline = System.currentTimeMillis() + 1500
        while (am.mode != AudioManager.MODE_IN_CALL && System.currentTimeMillis() < deadline) Thread.sleep(50)
    }

    /** Applies driver settings and turns [stream] up, after noting on disk how to undo both. */
    @SuppressLint("ApplySharedPref") // must be on disk before the change is made
    @Synchronized
    private fun change(ctx: Context, am: AudioManager, on: List<String>, off: List<String>, stream: Int) {
        val volume = am.getStreamVolume(stream)
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("undo", off.joinToString("\n")).putInt("stream", stream).putInt("volume", volume).commit()
        on.forEach { am.setParameters(it) }
        try { am.setStreamVolume(stream, am.getStreamMaxVolume(stream), 0) } catch (_: Exception) { }
    }

    /** The driver drops these settings when it sets the call's audio up again, so keep repeating them. */
    private fun keepApplied(am: AudioManager, params: List<String>) {
        keeper = Thread({
            try {
                var wait = 500L
                while (true) {
                    Thread.sleep(wait)
                    params.forEach { am.setParameters(it) }
                    wait = minOf(wait * 2, 4000L)
                }
            } catch (_: InterruptedException) { }
        }, "smsmail-root-audio").apply { isDaemon = true; start() }
    }

    @Synchronized
    private fun restore(ctx: Context) {
        // Stopped first, or it could mute the microphone again right after we unmute it.
        keeper?.let { it.interrupt(); try { it.join(1000) } catch (_: InterruptedException) { } }
        keeper = null
        current = null
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val undo = prefs.getString("undo", null) ?: return
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        try {
            undo.split("\n").forEach { am.setParameters(it) }
            am.setStreamVolume(prefs.getInt("stream", AudioManager.STREAM_VOICE_CALL), prefs.getInt("volume", 1), 0)
        } catch (e: Exception) {
            Log.w(TAG, "could not restore call audio: $e")
        }
        prefs.edit().clear().apply()
    }

    @SuppressLint("PrivateApi")
    fun platform(): String = try {
        Class.forName("android.os.SystemProperties").getMethod("get", String::class.java)
            .invoke(null, "ro.board.platform") as String
    } catch (_: Exception) { "" }.ifEmpty { Build.HARDWARE ?: "" }

    /** Audio device types this phone offers, for the log (18 = telephony). */
    private fun devices(am: AudioManager): String = if (Build.VERSION.SDK_INT >= 23) Telephony23.list(am) else ""

    @TargetApi(23)
    private object Telephony23 {
        private fun find(am: AudioManager, flag: Int) = try {
            am.getDevices(flag).firstOrNull { it.type == AudioDeviceInfo.TYPE_TELEPHONY }
        } catch (_: Exception) { null }

        fun output(am: AudioManager): AudioDeviceInfo? = find(am, AudioManager.GET_DEVICES_OUTPUTS)

        fun connect(am: AudioManager, rec: AudioRecord, track: AudioTrack): Boolean {
            find(am, AudioManager.GET_DEVICES_INPUTS)?.let { rec.preferredDevice = it }
            return track.setPreferredDevice(output(am))
        }

        fun list(am: AudioManager): String = try {
            "outputs=${am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { it.type }} " +
                "inputs=${am.getDevices(AudioManager.GET_DEVICES_INPUTS).map { it.type }}"
        } catch (_: Exception) { "" }
    }

    /**
     * AudioManager.getCallDownlinkExtractionAudioRecord / getCallUplinkInjectionAudioTrack
     * (Android 13, @SystemApi, permission CALL_AUDIO_INTERCEPTION). Called by
     * reflection; only works on phones whose audio hardware supports it.
     */
    @TargetApi(33)
    private object Intercept33 {
        fun supported(am: AudioManager): Boolean = try {
            am.javaClass.getMethod("isPstnCallAudioInterceptable").invoke(am) as Boolean
        } catch (_: Throwable) { false }

        fun open(am: AudioManager, onFrame: (ByteArray) -> Unit): AudioPipe? {
            fun format(channels: Int) = AudioFormat.Builder().setSampleRate(AudioPipe.RATE)
                .setChannelMask(channels).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build()
            val rec = am.javaClass.getMethod("getCallDownlinkExtractionAudioRecord", AudioFormat::class.java)
                .invoke(am, format(AudioFormat.CHANNEL_IN_MONO)) as AudioRecord
            val track = try {
                am.javaClass.getMethod("getCallUplinkInjectionAudioTrack", AudioFormat::class.java)
                    .invoke(am, format(AudioFormat.CHANNEL_OUT_MONO)) as AudioTrack
            } catch (e: Throwable) {
                rec.release()
                throw e
            }
            return AudioPipe(rec, track, onFrame)
        }
    }
}
