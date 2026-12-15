package app.smsmail

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/** The paired-phone link, over a real loopback socket on a normal JVM. */
class PairLinkTest {

    @Test
    fun codeFormatAndNormalize() {
        val code = PairCrypto.newCode()
        assertEquals(16, code.length)
        val shown = PairCrypto.format(code)
        assertEquals(19, shown.length)
        assertEquals(code, PairCrypto.normalize(shown.lowercase()))
        assertEquals(code, PairCrypto.normalize(" " + shown.replace("-", " ") + " "))
        assertNull(PairCrypto.normalize(code.dropLast(1)))
        assertNull(PairCrypto.normalize("0000-1111-OOOO-IIII")) // letters the alphabet leaves out
    }

    private class Pair2(val receiver: SecureChannel, val sender: SecureChannel)

    private fun connect(rxSecret: ByteArray, txSecret: ByteArray): Pair2 {
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val pool = Executors.newSingleThreadExecutor()
        try {
            val senderSide: Future<SecureChannel> = pool.submit<SecureChannel> {
                val s = server.accept()
                s.soTimeout = 5000
                SecureChannel.asSender(s, txSecret)
            }
            val sock = Socket(InetAddress.getLoopbackAddress(), server.localPort).apply { soTimeout = 5000 }
            val rx = try {
                SecureChannel.asReceiver(sock, rxSecret)
            } catch (e: IOException) {
                try { senderSide.get(5, TimeUnit.SECONDS).close() } catch (_: Exception) { }
                throw e
            }
            return Pair2(rx, senderSide.get(5, TimeUnit.SECONDS))
        } finally {
            pool.shutdownNow()
            server.close()
        }
    }

    @Test
    fun handshakeAndFramesBothWays() {
        val secret = PairCrypto.secretFromCode(PairCrypto.newCode())
        val p = connect(secret, secret)
        p.receiver.send(SecureChannel.TYPE_JSON, """{"t":"threads"}""".toByteArray())
        val (t1, d1) = p.sender.receive()
        assertEquals(SecureChannel.TYPE_JSON, t1)
        assertEquals("""{"t":"threads"}""", String(d1))

        val audio = ByteArray(AudioPipe.FRAME_BYTES) { it.toByte() }
        repeat(100) { p.sender.send(SecureChannel.TYPE_AUDIO, audio) }
        repeat(100) {
            val (t, d) = p.receiver.receive()
            assertEquals(SecureChannel.TYPE_AUDIO, t)
            assertArrayEquals(audio, d)
        }
        p.receiver.close(); p.sender.close()
    }

    @Test
    fun wrongCodeIsRejected() {
        val a = PairCrypto.secretFromCode(PairCrypto.newCode())
        val b = PairCrypto.secretFromCode(PairCrypto.newCode())
        var failed = false
        try {
            connect(a, b)
        } catch (e: Exception) {
            failed = true
        }
        assertTrue(failed)
    }

    @Test
    fun tamperedFrameBreaksTheLink() {
        val secret = PairCrypto.secretFromCode(PairCrypto.newCode())
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val pool = Executors.newSingleThreadExecutor()
        val relay = pool.submit<SecureChannel> {
            val s = server.accept()
            s.soTimeout = 5000
            SecureChannel.asSender(s, secret)
        }
        val sock = Socket(InetAddress.getLoopbackAddress(), server.localPort).apply { soTimeout = 5000 }
        val rx = SecureChannel.asReceiver(sock, secret)
        val tx = relay.get(5, TimeUnit.SECONDS)
        rx.send(SecureChannel.TYPE_JSON, "hello".toByteArray())
        // Receiving the real frame works…
        assertEquals("hello", String(tx.receive().second))
        // …while a forged frame (written without the key) is refused.
        val raw = sock.getOutputStream()
        val dos = java.io.DataOutputStream(raw)
        dos.writeInt(30); dos.write(ByteArray(30)); dos.flush()
        var refused = false
        try { tx.receive() } catch (_: IOException) { refused = true }
        assertTrue(refused)
        rx.close(); tx.close(); server.close(); pool.shutdownNow()
    }
}
