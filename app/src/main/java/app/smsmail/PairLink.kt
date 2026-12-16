package app.smsmail

import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * The pairing code and the keys derived from it.
 *
 * The SIM phone (sender) shows a 16-character code; the phone you carry
 * (receiver) types it in once. Both turn it into the same 32-byte secret,
 * which never travels over the network: each connection proves knowledge of
 * it with HMAC challenges and derives fresh AES-256 keys from it.
 * 16 characters from a 31-letter alphabet is about 79 bits.
 */
object PairCrypto {
    const val CODE_LEN = 16
    const val TCP_PORT = 8766
    const val UDP_PORT = 8767
    /** The ESP32 call bridge (bridge-firmware/): same pairing code, its own ports. */
    const val BRIDGE_TCP_PORT = 8768
    const val BRIDGE_UDP_PORT = 8769
    private const val ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZ23456789"

    fun newCode(): String = (1..CODE_LEN).map { ALPHABET[Rand.index(ALPHABET.length)] }.joinToString("")

    /** Accepts any spacing, dashes or case. Null if it isn't a valid code. */
    fun normalize(input: String): String? {
        val s = input.uppercase().filter { it.isLetterOrDigit() }
        return s.takeIf { it.length == CODE_LEN && it.all { c -> c in ALPHABET } }
    }

    /** "ABCD-EFGH-JKMN-PQRS" */
    fun format(code: String): String = code.chunked(4).joinToString("-")

    fun secretFromCode(code: String): ByteArray =
        hmac("smsmail-pair-v1".toByteArray(), code.toByteArray(Charsets.US_ASCII))

    fun hmac(key: ByteArray, vararg parts: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        parts.forEach { mac.update(it) }
        return mac.doFinal()
    }

    fun same(a: ByteArray, b: ByteArray): Boolean = MessageDigest.isEqual(a, b)
}

/**
 * Encrypted, authenticated framing over one TCP socket.
 *
 * Handshake (both sides know the 32-byte pairing secret K):
 *   receiver -> sender : "SMP1" + nonceR(32)
 *   sender   -> receiver: nonceS(32) + HMAC(K, "S", nonceR, nonceS)
 *   receiver -> sender : HMAC(K, "R", nonceR, nonceS)
 * Each direction then gets its own key HMAC(K, "r2s"|"s2r", nonceR, nonceS).
 * Frames: 4-byte length, then AES-256-GCM(type byte + payload) with a
 * per-direction counter as the nonce, so frames can't be replayed, dropped
 * or reordered without the connection failing.
 */
class SecureChannel private constructor(
    private val sock: Socket,
    sendKey: ByteArray,
    recvKey: ByteArray,
    /** Call bridge only: keys for call audio over UDP (BridgeAudio). */
    val audioSendKey: ByteArray? = null,
    val audioRecvKey: ByteArray? = null
) {
    private val out = DataOutputStream(BufferedOutputStream(sock.getOutputStream(), 16 * 1024))
    private val inp = DataInputStream(BufferedInputStream(sock.getInputStream(), 16 * 1024))
    private val sendK = SecretKeySpec(sendKey, "AES")
    private val recvK = SecretKeySpec(recvKey, "AES")
    private var sendCtr = 0L
    private var recvCtr = 0L

    val remoteHost: String? get() = sock.inetAddress?.hostAddress

    @Throws(IOException::class)
    fun send(type: Int, payload: ByteArray, off: Int = 0, len: Int = payload.size) {
        val plain = ByteArray(len + 1)
        plain[0] = type.toByte()
        System.arraycopy(payload, off, plain, 1, len)
        synchronized(this) {
            val sealed = try {
                Crypto.gcmEncrypt(sendK, nonce(sendCtr++), plain)
            } catch (e: Exception) {
                throw IOException("encrypt failed", e)
            }
            out.writeInt(sealed.size)
            out.write(sealed)
            out.flush()
        }
    }

    /** Blocks for the next frame: (type, payload). Throws when the link breaks or is tampered with. */
    @Throws(IOException::class)
    fun receive(): Pair<Int, ByteArray> {
        val n = inp.readInt()
        if (n < 17 || n > MAX_FRAME) throw IOException("bad frame length")
        val sealed = ByteArray(n)
        inp.readFully(sealed)
        val plain = try {
            Crypto.gcmDecrypt(recvK, nonce(recvCtr++), sealed)
        } catch (e: Exception) {
            throw IOException("frame rejected", e)
        }
        return (plain[0].toInt() and 0xFF) to plain.copyOfRange(1, plain.size)
    }

    fun close() {
        try { sock.close() } catch (_: IOException) { }
    }

    val isClosed: Boolean get() = sock.isClosed

    val localAddress: String? get() = sock.localAddress?.hostAddress

    companion object {
        const val TYPE_JSON = 1
        const val TYPE_AUDIO = 2
        private const val MAX_FRAME = 8 * 1024 * 1024
        private val MAGIC = "SMP1".toByteArray(Charsets.US_ASCII)
        /** The call bridge answers to this instead, so a receiver can't mix the two up. */
        val BRIDGE_MAGIC = "SMB1".toByteArray(Charsets.US_ASCII)

        fun nonce(counter: Long): ByteArray {
            val n = ByteArray(12)
            for (i in 0 until 8) n[11 - i] = (counter ushr (8 * i)).toByte()
            return n
        }

        private fun keys(secret: ByteArray, nr: ByteArray, ns: ByteArray) =
            PairCrypto.hmac(secret, "r2s".toByteArray(), nr, ns) to PairCrypto.hmac(secret, "s2r".toByteArray(), nr, ns)

        /** Receiver side: connects to the SIM phone, or to the call bridge with [BRIDGE_MAGIC]. */
        @Throws(IOException::class)
        fun asReceiver(sock: Socket, secret: ByteArray, magic: ByteArray = MAGIC): SecureChannel {
            val o = DataOutputStream(sock.getOutputStream())
            val i = DataInputStream(sock.getInputStream())
            val nr = Rand.bytes(32)
            o.write(magic); o.write(nr); o.flush()
            val ns = ByteArray(32).also { i.readFully(it) }
            val macS = ByteArray(32).also { i.readFully(it) }
            if (!PairCrypto.same(macS, PairCrypto.hmac(secret, "S".toByteArray(), nr, ns))) {
                throw IOException("SIM phone has a different pairing code")
            }
            o.write(PairCrypto.hmac(secret, "R".toByteArray(), nr, ns)); o.flush()
            val (r2s, s2r) = keys(secret, nr, ns)
            if (magic.contentEquals(BRIDGE_MAGIC)) {
                val ar2s = PairCrypto.hmac(secret, "ar2s".toByteArray(), nr, ns)
                val as2r = PairCrypto.hmac(secret, "as2r".toByteArray(), nr, ns)
                return SecureChannel(sock, r2s, s2r, ar2s, as2r)
            }
            return SecureChannel(sock, r2s, s2r)
        }

        /** Sender side: checks a connection the receiver opened. */
        @Throws(IOException::class)
        fun asSender(sock: Socket, secret: ByteArray): SecureChannel {
            val o = DataOutputStream(sock.getOutputStream())
            val i = DataInputStream(sock.getInputStream())
            val magic = ByteArray(4).also { i.readFully(it) }
            if (!magic.contentEquals(MAGIC)) throw IOException("not an SmsMail receiver")
            val nr = ByteArray(32).also { i.readFully(it) }
            val ns = Rand.bytes(32)
            o.write(ns); o.write(PairCrypto.hmac(secret, "S".toByteArray(), nr, ns)); o.flush()
            val macR = ByteArray(32).also { i.readFully(it) }
            if (!PairCrypto.same(macR, PairCrypto.hmac(secret, "R".toByteArray(), nr, ns))) {
                throw IOException("receiver has a different pairing code")
            }
            val (r2s, s2r) = keys(secret, nr, ns)
            return SecureChannel(sock, s2r, r2s)
        }
    }
}

/**
 * A live connection between the two phones. Reads on its own thread; writes go
 * through a queue on another thread, so callers (including the UI thread) never
 * touch the network. Audio frames are dropped rather than queued up when the
 * network is slow, so a call never falls behind.
 */
class PairLink(private val ch: SecureChannel, private val listener: Listener) {

    interface Listener {
        fun onJson(link: PairLink, msg: JSONObject)
        fun onAudio(link: PairLink, pcm: ByteArray)
        fun onClosed(link: PairLink)
    }

    private class Frame(val type: Int, val data: ByteArray)

    private val outQ = LinkedBlockingDeque<Frame>()
    @Volatile var closed = false
        private set
    @Volatile var lastReceived = System.currentTimeMillis()
        private set

    val remoteHost: String? get() = ch.remoteHost
    val localAddress: String? get() = ch.localAddress

    fun start() {
        Thread({ readLoop() }, "smsmail-link-read").apply { isDaemon = true }.start()
        Thread({ writeLoop() }, "smsmail-link-write").apply { isDaemon = true }.start()
    }

    fun send(msg: JSONObject): Boolean {
        if (closed) return false
        outQ.offer(Frame(SecureChannel.TYPE_JSON, msg.toString().toByteArray(Charsets.UTF_8)))
        return true
    }

    /** Any other frame type, queued in order (the bridge's firmware updates). */
    fun sendFrame(type: Int, data: ByteArray): Boolean {
        if (closed) return false
        outQ.offer(Frame(type, data))
        return true
    }

    fun sendAudio(pcm: ByteArray) {
        if (closed) return
        // More than ~200 ms of audio waiting means the network is behind: drop.
        if (outQ.count { it.type == SecureChannel.TYPE_AUDIO } > 10) return
        outQ.offer(Frame(SecureChannel.TYPE_AUDIO, pcm))
    }

    fun close() {
        if (closed) return
        closed = true
        ch.close()
        outQ.offer(Frame(-1, ByteArray(0))) // wakes the writer
    }

    private fun readLoop() {
        try {
            while (!closed) {
                val (type, data) = ch.receive()
                lastReceived = System.currentTimeMillis()
                when (type) {
                    SecureChannel.TYPE_JSON -> {
                        val msg = try { JSONObject(String(data, Charsets.UTF_8)) } catch (_: Exception) { null }
                        if (msg != null) listener.onJson(this, msg)
                    }
                    SecureChannel.TYPE_AUDIO -> listener.onAudio(this, data)
                }
            }
        } catch (_: Exception) {
            // Link broken, closed, or tampered with.
        } finally {
            close()
            listener.onClosed(this)
        }
    }

    private fun writeLoop() {
        try {
            while (!closed) {
                val f = outQ.poll(30, TimeUnit.SECONDS) ?: continue
                if (f.type < 0) break
                ch.send(f.type, f.data)
            }
        } catch (_: Exception) {
            close()
        }
    }
}
