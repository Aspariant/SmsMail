package app.smsmail

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** RootPipe's side of what callpipe.c speaks, against a stand-in for that program. */
class RootPipeTest {
    private class FakeProgram : Process() {
        val stdin = ByteArrayOutputStream()
        val stdout = PipedOutputStream()
        private val out = PipedInputStream(stdout, 1 shl 16)
        @Volatile var stdinClosed = false

        fun packet(taken: Int, value: Int) {
            stdout.write(byteArrayOf(taken.toByte(), (taken shr 8).toByte(), 0, 0) + ByteArray(AudioPipe.FRAME_BYTES) { value.toByte() })
            stdout.flush()
        }

        override fun getOutputStream(): OutputStream = object : OutputStream() {
            override fun write(b: Int) = stdin.write(b)
            override fun write(b: ByteArray, off: Int, len: Int) = stdin.write(b, off, len)
            override fun close() { stdinClosed = true }
        }
        override fun getInputStream(): InputStream = out
        override fun getErrorStream(): InputStream = ByteArray(0).inputStream()
        override fun waitFor() = 0
        override fun exitValue() = 0
        override fun destroy() {}
    }

    private val frame = AudioPipe.FRAME_BYTES

    @Test fun readsFramesWithoutTheirCounters() {
        val p = FakeProgram()
        val s = RootPipe.Session(p)
        p.packet(0, 1); p.packet(300, 2)
        val buf = ByteArray(frame)
        assertEquals(100, s.read(buf, 0, 100)) // asked for in pieces
        assertEquals(frame - 100, s.read(buf, 100, frame - 100))
        assertArrayEquals(ByteArray(frame) { 1 }, buf)
        assertEquals(frame, s.read(buf, 0, frame))
        assertArrayEquals(ByteArray(frame) { 2 }, buf)
    }

    @Test fun writesOnlyAsFastAsTheProgramTakes() {
        val p = FakeProgram()
        val s = RootPipe.Session(p)
        val start = System.nanoTime()
        fun ms() = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
        repeat(6) { s.write(ByteArray(frame), 0, frame) }
        assertTrue("the first frames go straight through: ${ms()} ms", ms() < 150)
        thread { Thread.sleep(100); p.packet(4, 0); s.read(ByteArray(frame), 0, frame) }
        s.write(ByteArray(frame), 0, frame)
        assertTrue("the next waits for room: ${ms()} ms", ms() in 90..280)
        assertEquals(7 * frame, p.stdin.size())
    }

    @Test fun endsWhenTheProgramDoes() {
        val p = FakeProgram()
        val s = RootPipe.Session(p)
        p.stdout.write(byteArrayOf(1, 2, 3)); p.stdout.close() // cut off in the middle of a packet
        assertEquals(0, s.read(ByteArray(frame), 0, frame))
        s.write(ByteArray(frame), 0, frame)
        assertEquals(0, p.stdin.size())
        s.stop(); s.stop()
        assertTrue(p.stdinClosed)
    }
}
