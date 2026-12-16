package app.smsmail

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class WebSocketTest {

    @Test
    fun acceptKeyMatchesRfc6455Example() {
        assertEquals("s3pPLMBiTxaQ9kYGzzhZRbK+xOo=", WsProto.acceptKey("dGhlIHNhbXBsZSBub25jZQ=="))
    }

    @Test
    fun maskedFramesRoundTripAtEveryLengthEncoding() {
        val mask = byteArrayOf(0x37, 0xFA.toByte(), 0x21, 0x3D)
        for (n in listOf(0, 5, 125, 126, 640, 65535, 65536, 70000)) {
            val payload = ByteArray(n) { (it * 31).toByte() }
            val wire = WsProto.encode(WsProto.BINARY, payload, mask)
            val f = WsProto.read(DataInputStream(ByteArrayInputStream(wire)), 1 shl 20)
            assertTrue(f.fin)
            assertEquals(WsProto.BINARY, f.opcode)
            assertArrayEquals("length $n", payload, f.payload)
        }
    }

    @Test
    fun rfcMaskedHelloExample() {
        // RFC 6455 section 5.7: a masked "Hello".
        val wire = byteArrayOf(0x81.toByte(), 0x85.toByte(), 0x37, 0xfa.toByte(), 0x21, 0x3d,
            0x7f, 0x9f.toByte(), 0x4d, 0x51, 0x58)
        val f = WsProto.read(DataInputStream(ByteArrayInputStream(wire)), 1024)
        assertEquals("Hello", String(f.payload))
        // And the server's unmasked "Hello" is exactly as in the RFC.
        assertArrayEquals(byteArrayOf(0x81.toByte(), 0x05, 0x48, 0x65, 0x6c, 0x6c, 0x6f),
            WsProto.encode(WsProto.TEXT, "Hello".toByteArray()))
    }

    @Test
    fun rejectsUnmaskedAndOversizedClientFrames() {
        expectIo { WsProto.read(DataInputStream(ByteArrayInputStream(WsProto.encode(WsProto.TEXT, "x".toByteArray()))), 100) }
        val big = WsProto.encode(WsProto.BINARY, ByteArray(200), byteArrayOf(1, 2, 3, 4))
        expectIo { WsProto.read(DataInputStream(ByteArrayInputStream(big)), 100) }
    }

    /** A real socket: text, fragmented binary, ping/pong, server sends, then close. */
    @Test
    fun connectionOverASocket() {
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val texts = LinkedBlockingQueue<String>()
        val binaries = LinkedBlockingQueue<ByteArray>()
        val closed = CountDownLatch(1)
        var conn: WsConnection? = null
        val ready = CountDownLatch(1)
        Thread {
            val s = server.accept()
            val c = WsConnection(s, s.getInputStream(), object : WsConnection.Listener {
                override fun onText(c: WsConnection, text: String) { texts += text }
                override fun onBinary(c: WsConnection, data: ByteArray) { binaries += data }
                override fun onClosed(c: WsConnection) = closed.countDown()
            })
            conn = c
            ready.countDown()
            c.run()
        }.start()

        val client = Socket(InetAddress.getLoopbackAddress(), server.localPort)
        client.soTimeout = 5000
        val out = client.getOutputStream()
        val inp = DataInputStream(client.getInputStream())
        val mask = byteArrayOf(9, 8, 7, 6)
        assertTrue(ready.await(5, TimeUnit.SECONDS))

        out.write(WsProto.encode(WsProto.TEXT, """{"t":"ping"}""".toByteArray(), mask))
        assertEquals("""{"t":"ping"}""", texts.poll(5, TimeUnit.SECONDS))

        // A binary message in two fragments: first frame FIN=0, then a continuation.
        val first = WsProto.encode(WsProto.BINARY, byteArrayOf(1, 2, 3), mask).also { it[0] = 0x02 }
        val rest = WsProto.encode(0, byteArrayOf(4, 5), mask)
        out.write(first); out.write(rest)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5), binaries.poll(5, TimeUnit.SECONDS))

        out.write(WsProto.encode(WsProto.PING, "hi".toByteArray(), mask))
        val pong = readServerFrame(inp)
        assertEquals(WsProto.PONG, pong.second)
        assertEquals("hi", String(pong.third))

        conn!!.sendText("""{"t":"status"}""")
        val text = readServerFrame(inp)
        assertEquals(WsProto.TEXT, text.second)
        assertEquals("""{"t":"status"}""", String(text.third))

        val pcm = ByteArray(640) { it.toByte() }
        conn!!.sendBinary(pcm)
        val audio = readServerFrame(inp)
        assertEquals(WsProto.BINARY, audio.second)
        assertArrayEquals(pcm, audio.third)

        out.write(WsProto.encode(WsProto.CLOSE, ByteArray(0), mask))
        assertTrue("onClosed not called", closed.await(5, TimeUnit.SECONDS))
        assertTrue(conn!!.closed)
        client.close()
        server.close()
    }

    /** (fin, opcode, payload) of one unmasked server frame. */
    private fun readServerFrame(inp: DataInputStream): Triple<Boolean, Int, ByteArray> {
        val b0 = inp.readUnsignedByte()
        val b1 = inp.readUnsignedByte()
        assertEquals("server frames must not be masked", 0, b1 and 0x80)
        var len = (b1 and 0x7F).toLong()
        if (len == 126L) len = inp.readUnsignedShort().toLong() else if (len == 127L) len = inp.readLong()
        val data = ByteArray(len.toInt()).also { inp.readFully(it) }
        return Triple(b0 and 0x80 != 0, b0 and 0x0F, data)
    }

    private fun expectIo(block: () -> Unit) {
        try { block(); fail("expected IOException") } catch (_: IOException) { }
    }
}
