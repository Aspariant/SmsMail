package app.smsmail

import android.content.Context
import android.os.Build
import android.util.Log
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Call audio on rooted phones with a Broadcom "capri" chip (Galaxy S II Plus,
 * Grand and relatives), where Android's recorder can't hear a call at all.
 *
 * A small program (src/main/cpp/callpipe.c), run as root for the length of a
 * call, opens the audio driver's own call streams. Unlike the other root routes
 * this needs only root access: no system app, no module and no restart. The
 * same access answers calls, which Android 5 to 7 lets only system apps do.
 */
object RootPipe {
    private const val TAG = CallBridge.TAG
    private const val PREFS = "root_pipe"
    private const val HEADER = "CALLPIPE"
    /** Frames handed to the program that it hasn't used yet. It takes four at a time. */
    private const val WINDOW = 6

    /** This phone has the chip, and this app the program for it. */
    fun supported(ctx: Context): Boolean =
        Build.VERSION.SDK_INT >= 23 && RootAudio.platform().startsWith("capri") && program(ctx).exists()

    fun isOn(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("on", false) && supported(ctx)

    /** Asks for root. Blocks while the root app asks the user; returns null or what went wrong. */
    fun turnOn(ctx: Context): String? {
        val out = su("id", 60) ?: return "This phone isn't rooted, or the root app didn't answer"
        if (!out.contains("uid=0")) return "Root was refused. Allow SmsMail in your root app (Magisk → Superuser) and try again"
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("on", true).apply()
        return null
    }

    fun turnOff(ctx: Context) =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("on", false).apply()

    /** Presses the green button, which answers a ringing call even when the phone is locked. */
    fun answer(): String? = when (val out = su("input keyevent 5 && echo PRESSED", 10)) {
        null -> "The SIM phone's root app didn't let SmsMail answer"
        else -> if (out.contains("PRESSED")) null else "Could not answer with root: ${out.trim().take(100)}"
    }

    private fun program(ctx: Context) = File(ctx.applicationInfo.nativeLibraryDir, "libcallpipe.so")

    /** Runs [command] as root; its output, or null if root isn't there or took too long. */
    private fun su(command: String, seconds: Long): String? {
        val p = try {
            ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
        } catch (_: IOException) {
            return null
        }
        val out = StringBuffer()
        val done = CountDownLatch(1)
        Thread {
            try { p.inputStream.bufferedReader().forEachLine { out.append(it).append('\n') } } catch (_: IOException) { }
            done.countDown()
        }.apply { isDaemon = true; start() }
        val finished = done.await(seconds, TimeUnit.SECONDS)
        p.destroy()
        return if (finished) out.toString() else null
    }

    /** Starts the program for the call that is up now; null if it can't carry it. */
    fun open(ctx: Context): Session? {
        val p = try {
            ProcessBuilder("su", "-c", program(ctx).path).start()
        } catch (e: IOException) {
            Log.w(TAG, "call helper: $e")
            return null
        }
        Thread {
            try { p.errorStream.bufferedReader().forEachLine { Log.i(TAG, "call helper: $it") } } catch (_: IOException) { }
        }.apply { isDaemon = true; start() }

        val ready = CountDownLatch(1)
        var ok = false
        Thread {
            val b = ByteArray(HEADER.length)
            ok = try { readFully(p.inputStream, b) && String(b, Charsets.US_ASCII) == HEADER } catch (_: IOException) { false }
            ready.countDown()
        }.apply { isDaemon = true; start() }
        ready.await(6, TimeUnit.SECONDS)
        val session = Session(p)
        if (ok) return session
        Log.w(TAG, "call helper didn't start")
        session.stop()
        return null
    }

    private fun readFully(s: InputStream, b: ByteArray): Boolean {
        var got = 0
        while (got < b.size) {
            val n = s.read(b, got, b.size - got)
            if (n < 0) return false
            got += n
        }
        return true
    }

    /** Both directions of one call. The program puts the phone's audio back when this is stopped or SmsMail dies. */
    class Session(private val process: Process) : PcmSource, PcmSink {
        private val packet = ByteArray(4 + AudioPipe.FRAME_BYTES)
        private var left = 0
        private val room = Object()
        private var written = 0
        private var taken = 0
        @Volatile private var over = false

        override fun start() {}

        override fun read(buf: ByteArray, offset: Int, size: Int): Int {
            if (over) return 0
            if (left == 0) {
                val ok = try { readFully(process.inputStream, packet) } catch (_: IOException) { false }
                if (!ok) { end(); return 0 }
                left = AudioPipe.FRAME_BYTES
                synchronized(room) {
                    taken = (0..3).fold(0) { v, i -> v or ((packet[i].toInt() and 0xff) shl (8 * i)) }
                    room.notifyAll()
                }
            }
            val n = minOf(left, size)
            System.arraycopy(packet, packet.size - left, buf, offset, n)
            left -= n
            return n
        }

        override fun write(buf: ByteArray, offset: Int, size: Int) {
            synchronized(room) {
                val until = System.currentTimeMillis() + 300
                while (!over && written - taken >= WINDOW) {
                    val wait = until - System.currentTimeMillis()
                    if (wait <= 0) break
                    room.wait(wait)
                }
                written++
            }
            if (over) { Thread.sleep(20); return }
            try {
                process.outputStream.write(buf, offset, size)
                process.outputStream.flush()
            } catch (_: IOException) { end() }
        }

        private fun end() {
            over = true
            synchronized(room) { room.notifyAll() }
        }

        /** Called for both directions; the second time does nothing. */
        @Synchronized
        override fun stop() {
            end()
            // The program notices, restores the driver's settings and leaves by itself.
            try { process.outputStream.close() } catch (_: IOException) { }
            Thread {
                try { Thread.sleep(3000) } catch (_: InterruptedException) { }
                process.destroy()
            }.apply { isDaemon = true; start() }
        }
    }
}
