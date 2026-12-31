package app.smsmail

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.os.Build
import android.util.Log
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Where an [AudioPipe] gets sound from: this phone's recorder, or the root helper (RootPipe). */
interface PcmSource {
    fun start()
    /** Waits for sound; the number of bytes read, or 0 or less if there was none. */
    fun read(buf: ByteArray, offset: Int, size: Int): Int
    fun stop()
}

/** Where an [AudioPipe] plays sound. */
interface PcmSink {
    fun start()
    /** Waits until there is room, which is what keeps an [AudioPipe] in time. */
    fun write(buf: ByteArray, offset: Int, size: Int)
    fun stop()
}

private class RecordSource(private val r: AudioRecord) : PcmSource {
    override fun start() = r.startRecording()
    override fun read(buf: ByteArray, offset: Int, size: Int) = r.read(buf, offset, size)
    override fun stop() {
        try { r.stop() } catch (_: Exception) { }
        try { r.release() } catch (_: Exception) { }
    }
}

private class TrackSink(private val t: AudioTrack) : PcmSink {
    override fun start() = t.play()
    override fun write(buf: ByteArray, offset: Int, size: Int) { t.write(buf, offset, size) }
    override fun stop() {
        try { t.stop() } catch (_: Exception) { }
        try { t.release() } catch (_: Exception) { }
    }
}

/**
 * Two-way voice: reads 20 ms PCM frames from [source] and hands them to
 * [onFrame]; plays frames given to [play] on [sink].
 *
 * Format everywhere: 16 kHz, mono, 16-bit little-endian PCM (640 bytes per
 * frame, 256 kbit/s: nothing for a local network, and no codec library).
 *
 * Playback goes through a small jitter buffer: Wi-Fi delivers audio in
 * bursts, so it waits for ~100 ms of audio before playing, fills in frames
 * that went missing ([lost]) or didn't arrive in time, grows its cushion when
 * it runs dry and shrinks it again when the network calms down. [boost] levels
 * quiet calls up (automatic gain with a soft limiter).
 */
class AudioPipe(
    private val source: PcmSource,
    private val sink: PcmSink,
    private val onFrame: (ByteArray) -> Unit,
    private val boost: Boolean = false
) {
    constructor(record: AudioRecord, track: AudioTrack, onFrame: (ByteArray) -> Unit, boost: Boolean = false) :
        this(RecordSource(record), TrackSink(track), onFrame, boost)

    companion object {
        const val RATE = 16000
        const val FRAME_BYTES = RATE / 50 * 2 // 20 ms
        private val LOST = ByteArray(0)       // queue marker: a frame that went missing
        private val SILENCE = ByteArray(FRAME_BYTES)
        private const val START_TARGET = 5    // frames queued before playing (100 ms)
        private const val MIN_TARGET = 3
        private const val MAX_TARGET = 15
        private const val SLACK = 8           // above target + this, old frames are dropped
        private const val TARGET_RMS = 3500f  // gain aims speech at about -19 dBFS
        private const val MAX_GAIN = 4f       // +12 dB at most

        /**
         * The audio test's sound, 20 ms at a time: a soft chord of [notes] (Hz) that
         * swells gently, easier on the ear than a beep but steady enough that any gap
         * in it shows. [level] is its loudness (RMS) at the top of the swell.
         */
        class Tone(private val notes: DoubleArray, level: Int) {
            private val amp = level / Math.sqrt(notes.size / 2.0) // n equal sines: RMS = amp * sqrt(n / 2)
            private var n = 0L
            fun next(): ByteArray {
                val f = ByteArray(FRAME_BYTES)
                for (i in 0 until FRAME_BYTES / 2) {
                    val t = n++.toDouble() / RATE
                    var s = 0.0
                    for (hz in notes) s += Math.sin(2 * Math.PI * hz * t)
                    val swell = 0.85 - 0.15 * Math.cos(2 * Math.PI * t / 5.0) // 0.7..1, every 5 s
                    val fadeIn = if (t < 0.2) t / 0.2 else 1.0
                    val v = (s * amp * swell * fadeIn).toInt().coerceIn(-32768, 32767)
                    f[2 * i] = v.toByte(); f[2 * i + 1] = (v shr 8).toByte()
                }
                return f
            }
        }

        /** Loudness of a frame, 0..32767 (quiet room ~50-200, speech ~1000+). */
        fun rms(f: ByteArray): Int {
            if (f.size < 2) return 0
            var sum = 0.0
            var i = 0
            while (i + 1 < f.size) {
                val v = ((f[i + 1].toInt() shl 8) or (f[i].toInt() and 0xff)).toShort().toDouble()
                sum += v * v; i += 2
            }
            return Math.sqrt(sum / (f.size / 2)).toInt()
        }

        /** AudioRecord for [source], or null if this phone refuses it. */
        @SuppressLint("MissingPermission")
        fun newRecord(source: Int): AudioRecord? = try {
            val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val size = maxOf(min, FRAME_BYTES * 8)
            val r = try {
                AudioRecord(source, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, size)
            } catch (e: IllegalArgumentException) {
                if (Build.VERSION.SDK_INT in 26..27) Record26.create(source, size) else throw e
            }
            if (r.state == AudioRecord.STATE_INITIALIZED) r else { r.release(); null }
        } catch (_: Exception) {
            null
        }

        /**
         * Android 8 refuses the call sources (VOICE_DOWNLINK...) in the public
         * constructor even to system apps; the hidden one takes them.
         */
        @android.annotation.TargetApi(26)
        private object Record26 {
            @SuppressLint("SoonBlockedPrivateApi", "PrivateApi", "DiscouragedPrivateApi")
            fun create(source: Int, size: Int): AudioRecord {
                val attrs = AudioAttributes.Builder().build()
                AudioAttributes::class.java.getDeclaredField("mSource").apply { isAccessible = true; setInt(attrs, source) }
                val fmt = AudioFormat.Builder().setSampleRate(RATE).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO).build()
                val int = Int::class.javaPrimitiveType
                return AudioRecord::class.java
                    .getDeclaredConstructor(AudioAttributes::class.java, AudioFormat::class.java, int, int)
                    .apply { isAccessible = true }.newInstance(attrs, fmt, size, 0)
            }
        }

        /** AudioTrack for voice (earpiece/speaker as the phone routes calls). */
        fun newVoiceTrack(): AudioTrack? = newTrack(media = false)

        /** AudioTrack that counts as media, for the root route that needs it (RootAudio). */
        fun newMediaTrack(): AudioTrack? = newTrack(media = true)

        private fun newTrack(media: Boolean): AudioTrack? = try {
            val min = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val size = maxOf(min, FRAME_BYTES * 4)
            val t = if (Build.VERSION.SDK_INT >= 23) {
                AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(if (media) AudioAttributes.USAGE_MEDIA else AudioAttributes.USAGE_VOICE_COMMUNICATION)
                            .setContentType(if (media) AudioAttributes.CONTENT_TYPE_MUSIC else AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setSampleRate(RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .build()
                    )
                    .setBufferSizeInBytes(size)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
            } else {
                @Suppress("DEPRECATION")
                AudioTrack(if (media) AudioManager.STREAM_MUSIC else AudioManager.STREAM_VOICE_CALL, RATE, AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, size, AudioTrack.MODE_STREAM)
            }
            if (t.state == AudioTrack.STATE_INITIALIZED) t else { t.release(); null }
        } catch (_: Exception) {
            null
        }

        /** Two-tone DTMF for a keypad key, sent in the voice stream (works through any phone network). */
        fun dtmf(key: Char): List<ByteArray> {
            val low = when (key) { '1', '2', '3' -> 697.0; '4', '5', '6' -> 770.0; '7', '8', '9' -> 852.0; else -> 941.0 }
            val high = when (key) { '1', '4', '7', '*' -> 1209.0; '3', '6', '9', '#' -> 1477.0; else -> 1336.0 }
            val toneFrames = 8   // 160 ms of tone
            val gapFrames = 3    // 60 ms of silence
            val frames = ArrayList<ByteArray>()
            val samples = FRAME_BYTES / 2
            var n = 0
            repeat(toneFrames) {
                val f = ByteArray(FRAME_BYTES)
                for (i in 0 until samples) {
                    val t = n++.toDouble() / RATE
                    val v = (Math.sin(2 * Math.PI * low * t) + Math.sin(2 * Math.PI * high * t)) * 0.35 * Short.MAX_VALUE
                    val s = v.toInt()
                    f[2 * i] = s.toByte(); f[2 * i + 1] = (s shr 8).toByte()
                }
                frames += f
            }
            repeat(gapFrames) { frames += ByteArray(FRAME_BYTES) }
            return frames
        }
    }

    @Volatile var muted = false
    /** Test: send this tone instead of the microphone. */
    @Volatile var tone: Tone? = null
    @Volatile private var running = false
    private val playQ = LinkedBlockingQueue<ByteArray>()
    /** Frames that replace the microphone for a moment (keypad tones). */
    private val injectQ = LinkedBlockingQueue<ByteArray>()
    private var recThread: Thread? = null
    // Levels for the log (adb logcat -s SmsMailAudio): shows whether voice really flows each way.
    @Volatile private var recFrames = 0
    @Volatile private var recPeak = 0
    @Volatile private var playFrames = 0
    @Volatile private var playPeak = 0
    @Volatile private var dropped = 0
    @Volatile private var concealedNow = 0
    private var lastLog = 0L
    private var playThread: Thread? = null
    private var gain = 1f

    // Totals for the audio test.
    @Volatile var totalPlayed = 0; private set      // frames that came over the network
    @Volatile var totalConcealed = 0; private set   // frames filled in (lost or late)
    @Volatile var totalUnderruns = 0; private set   // times the buffer ran dry
    @Volatile var totalDropped = 0; private set     // frames dropped to cut delay
    @Volatile var levelIn = 0; private set          // recent loudness of what arrives, before gain
    @Volatile var target = START_TARGET; private set

    fun start() {
        if (running) return
        running = true
        recThread = Thread({ recordLoop() }, "smsmail-audio-rec").apply { start() }
        playThread = Thread({ playLoop() }, "smsmail-audio-play").apply { start() }
    }

    fun play(pcm: ByteArray) {
        if (running) playQ.offer(pcm)
    }

    /** [frames] went missing on the way: keep their place so timing holds. */
    fun lost(frames: Int) {
        if (running) repeat(minOf(frames, 10)) { playQ.offer(LOST) }
    }

    fun sendKey(key: Char) {
        injectQ.addAll(dtmf(key))
    }

    fun stop() {
        running = false
        recThread?.interrupt()
        playThread?.interrupt()
        try { recThread?.join(500) } catch (_: InterruptedException) { }
        try { playThread?.join(500) } catch (_: InterruptedException) { }
        source.stop()
        sink.stop()
    }

    private fun recordLoop() {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
        try {
            source.start()
            while (running) {
                val buf = ByteArray(FRAME_BYTES)
                var got = 0
                while (got < FRAME_BYTES && running) {
                    val r = source.read(buf, got, FRAME_BYTES - got)
                    if (r <= 0) { Thread.sleep(5); continue }
                    got += r
                }
                if (!running) break
                val key = injectQ.poll()
                val frame = key ?: tone?.next() ?: if (muted) ByteArray(FRAME_BYTES) else buf
                recFrames++
                recPeak = maxOf(recPeak, rms(frame))
                logLevels()
                onFrame(frame)
            }
        } catch (_: InterruptedException) {
        } catch (_: Exception) {
        }
    }

    private fun logLevels() {
        val now = System.currentTimeMillis()
        if (now - lastLog < 2000) return
        lastLog = now
        Log.i(CallBridge.TAG, "mic frames=$recFrames level=$recPeak | played frames=$playFrames level=$playPeak " +
            "filled-in=$concealedNow dropped=$dropped buffer=${playQ.size}/$target gain=${"%.1f".format(gain)}")
        recFrames = 0; recPeak = 0; playFrames = 0; playPeak = 0; dropped = 0; concealedNow = 0
    }

    private fun playLoop() {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
        try {
            sink.start()
            var buffering = true
            var last: ByteArray? = null
            var gapRun = 0
            var calmSince = System.currentTimeMillis()
            while (running) {
                if (buffering) {
                    if (playQ.size >= target) buffering = false
                    else { sink.write(SILENCE, 0, FRAME_BYTES); continue } // blocks ~20 ms: keeps time
                }
                val f = playQ.poll()
                if (f == null) {
                    // Ran dry: fill in, wait for a bigger cushion, keep it bigger for a while.
                    totalUnderruns++
                    buffering = true
                    target = minOf(target + 2, MAX_TARGET)
                    calmSince = System.currentTimeMillis()
                    writeFilled(last, gapRun++)
                    continue
                }
                // Too much waiting (a burst, or clock drift): drop the oldest to keep the delay low.
                while (playQ.size > target + SLACK) { playQ.poll(); dropped++; totalDropped++ }
                if (f === LOST) { writeFilled(last, gapRun++); continue }
                gapRun = 0
                last = f
                val r = rms(f)
                levelIn = (levelIn * 7 + r) / 8
                val out = if (boost) level(f, r) else f
                sink.write(out, 0, out.size)
                playFrames++; totalPlayed++
                playPeak = maxOf(playPeak, rms(out))
                val now = System.currentTimeMillis()
                if (now - calmSince > 15_000 && target > MIN_TARGET) { target--; calmSince = now }
            }
        } catch (_: InterruptedException) {
        } catch (_: Exception) {
        }
    }

    /** A missing frame: the last one, fading (smoother than a click of silence), then silence. */
    private fun writeFilled(last: ByteArray?, n: Int) {
        concealedNow++; totalConcealed++
        val f = if (last != null && n < 2) scaled(last, if (n == 0) 0.6f else 0.3f) else SILENCE
        sink.write(f, 0, FRAME_BYTES)
    }

    private fun scaled(f: ByteArray, g: Float): ByteArray {
        val out = ByteArray(f.size)
        var i = 0
        while (i + 1 < f.size) {
            val v = (((f[i + 1].toInt() shl 8) or (f[i].toInt() and 0xff)).toShort() * g).toInt()
            out[i] = v.toByte(); out[i + 1] = (v shr 8).toByte(); i += 2
        }
        return out
    }

    /** Automatic gain: quick to turn down, slow to turn up; soft limit near full scale. */
    private fun level(f: ByteArray, r: Int): ByteArray {
        if (r > 200) {
            val want = (TARGET_RMS / r).coerceIn(1f, MAX_GAIN)
            gain = if (want < gain) want else gain + (want - gain) * 0.05f
        }
        if (gain <= 1.01f) return f
        val out = ByteArray(f.size)
        var i = 0
        while (i + 1 < f.size) {
            var v = ((f[i + 1].toInt() shl 8) or (f[i].toInt() and 0xff)).toShort() * gain
            val a = Math.abs(v)
            if (a > 24000f) v = Math.signum(v) * minOf(24000f + (a - 24000f) * 0.25f, 32767f)
            val s = v.toInt()
            out[i] = s.toByte(); out[i + 1] = (s shr 8).toByte(); i += 2
        }
        return out
    }
}
