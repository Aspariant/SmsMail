package app.smsmail

import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit

/** WebSocket framing (RFC 6455), server side. Plain JVM, unit-tested. */
object WsProto {
    const val TEXT = 1
    const val BINARY = 2
    const val CLOSE = 8
    const val PING = 9
    const val PONG = 10
    private const val GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

    class Frame(val fin: Boolean, val opcode: Int, val payload: ByteArray)

    @OptIn(kotlin.io.encoding.ExperimentalEncodingApi::class)
    fun acceptKey(clientKey: String): String = kotlin.io.encoding.Base64.Default.encode(
        MessageDigest.getInstance("SHA-1").digest((clientKey.trim() + GUID).toByteArray(Charsets.US_ASCII))
    )

    fun handshakeResponse(clientKey: String) =
        "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
            "Sec-WebSocket-Accept: ${acceptKey(clientKey)}\r\n\r\n"

    /** Reads one frame from a client (clients must mask). Throws on bad or oversized frames. */
    fun read(input: DataInputStream, maxLen: Int): Frame {
        val b0 = input.readUnsignedByte()
        val b1 = input.readUnsignedByte()
        val masked = b1 and 0x80 != 0
        var len = (b1 and 0x7F).toLong()
        if (len == 126L) len = input.readUnsignedShort().toLong()
        else if (len == 127L) len = input.readLong()
        if (!masked) throw IOException("client frame not masked")
        if (len < 0 || len > maxLen) throw IOException("frame too large")
        val mask = ByteArray(4).also { input.readFully(it) }
        val data = ByteArray(len.toInt()).also { input.readFully(it) }
        for (i in data.indices) data[i] = (data[i].toInt() xor mask[i and 3].toInt()).toByte()
        return Frame(b0 and 0x80 != 0, b0 and 0x0F, data)
    }

    /** One unmasked frame from the server. */
    fun encode(opcode: Int, payload: ByteArray, mask: ByteArray? = null): ByteArray {
        val out = ByteArrayOutputStream(payload.size + 14)
        out.write(0x80 or opcode)
        val m = if (mask != null) 0x80 else 0
        val n = payload.size
        when {
            n < 126 -> out.write(m or n)
            n < 65536 -> { out.write(m or 126); out.write(n shr 8); out.write(n and 0xFF) }
            else -> { out.write(m or 127); for (s in 56 downTo 0 step 8) out.write(((n.toLong() shr s) and 0xFF).toInt()) }
        }
        if (mask == null) {
            out.write(payload)
        } else {
            out.write(mask)
            out.write(ByteArray(n) { (payload[it].toInt() xor mask[it and 3].toInt()).toByte() })
        }
        return out.toByteArray()
    }
}

/**
 * One open WebSocket. The thread that calls [run] reads; a second thread
 * writes, so senders (the audio thread included) never block on the network.
 * Audio is dropped rather than queued when the network falls behind.
 */
class WsConnection(private val sock: Socket, input: InputStream, private val listener: Listener) {

    interface Listener {
        fun onText(c: WsConnection, text: String)
        fun onBinary(c: WsConnection, data: ByteArray)
        fun onClosed(c: WsConnection)
    }

    private val inp = DataInputStream(input)
    private val out = BufferedOutputStream(sock.getOutputStream(), 16 * 1024)
    private val outQ = LinkedBlockingDeque<ByteArray>()
    private val END = ByteArray(0)
    private val audioQueued = java.util.concurrent.atomic.AtomicInteger()
    @Volatile var closed = false
        private set
    val remoteHost: String? get() = sock.inetAddress?.hostAddress

    companion object {
        private const val MAX_MESSAGE = 256 * 1024
        private const val MAX_AUDIO_QUEUED = 10 // ~200 ms
    }

    /** Reads until the connection ends. Blocks the calling thread. */
    fun run() {
        Thread({ writeLoop() }, "smsmail-ws-write").apply { isDaemon = true }.start()
        try {
            val partial = ByteArrayOutputStream()
            var partialType = 0
            while (!closed) {
                val f = WsProto.read(inp, MAX_MESSAGE)
                when (f.opcode) {
                    WsProto.CLOSE -> { queue(WsProto.encode(WsProto.CLOSE, ByteArray(0))); break }
                    WsProto.PING -> queue(WsProto.encode(WsProto.PONG, f.payload))
                    WsProto.PONG -> Unit
                    WsProto.TEXT, WsProto.BINARY, 0 -> {
                        if (f.opcode != 0) { partial.reset(); partialType = f.opcode }
                        if (partialType == 0) throw IOException("continuation without start")
                        partial.write(f.payload)
                        if (partial.size() > MAX_MESSAGE) throw IOException("message too large")
                        if (f.fin) {
                            val data = partial.toByteArray()
                            partial.reset()
                            if (partialType == WsProto.TEXT) listener.onText(this, String(data, Charsets.UTF_8))
                            else listener.onBinary(this, data)
                            partialType = 0
                        }
                    }
                    else -> throw IOException("unknown opcode")
                }
            }
        } catch (_: Exception) {
            // Closed, timed out (no heartbeat) or broken.
        } finally {
            close()
            listener.onClosed(this)
        }
    }

    fun sendText(text: String): Boolean {
        if (closed) return false
        queue(WsProto.encode(WsProto.TEXT, text.toByteArray(Charsets.UTF_8)))
        return true
    }

    fun sendBinary(data: ByteArray) {
        if (closed || audioQueued.get() >= MAX_AUDIO_QUEUED) return
        audioQueued.incrementAndGet()
        queue(WsProto.encode(WsProto.BINARY, data))
    }

    fun close() {
        if (closed) return
        closed = true
        outQ.offer(END)
        try { sock.close() } catch (_: IOException) { }
    }

    private fun queue(frame: ByteArray) { outQ.offer(frame) }

    private fun writeLoop() {
        try {
            while (true) {
                val f = outQ.poll(30, TimeUnit.SECONDS) ?: continue
                if (f === END) break
                if (f.size > 1 && (f[0].toInt() and 0x0F) == WsProto.BINARY) audioQueued.decrementAndGet()
                out.write(f)
                if (outQ.isEmpty()) out.flush()
            }
        } catch (_: Exception) {
            close()
        }
    }
}
