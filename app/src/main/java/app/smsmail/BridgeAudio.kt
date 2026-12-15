package app.smsmail

import android.os.SystemClock
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import javax.crypto.spec.SecretKeySpec

/**
 * Call audio to and from the ESP32 call bridge over UDP (bridge-firmware/main/link.c).
 *
 * The bridge's radio is shared with Bluetooth, so during a call its Wi-Fi drops
 * packets. Over the TCP link each loss stalled the audio for a second or more;
 * here a lost packet is only 40 ms of sound, filled in by the player.
 *
 * Packet: 'A' + seq(4, BE) + AES-256-GCM(kind + stamp(4, BE) + pcm), nonce =
 * seq as the per-direction counter, keys from the link's handshake. A seq not
 * above the last one is dropped. kind 1 = audio (40 ms of 16 kHz PCM), 2 =
 * hello (tells the bridge where to send; it answers), 3 = echo (test).
 */
class BridgeAudio(
    host: String,
    sendKey: ByteArray,
    recvKey: ByteArray,
    private val listener: Listener
) {
    interface Listener {
        /** [lost]: packets missing just before this one. */
        fun onPacket(kind: Int, pcm: ByteArray, lost: Int)
    }

    companion object {
        const val KIND_AUDIO = 1
        const val KIND_HELLO = 2
        const val KIND_ECHO = 3
        const val PCM_BYTES = 1280 // 40 ms
        private const val HDR = 5

        fun clock(): Int = SystemClock.elapsedRealtime().toInt()
    }

    private val sock = DatagramSocket().apply {
        soTimeout = 500
        connect(InetSocketAddress(host, PairCrypto.BRIDGE_UDP_PORT))
    }
    private val sendK = SecretKeySpec(sendKey, "AES")
    private val recvK = SecretKeySpec(recvKey, "AES")
    private var sendSeq = 0L
    private var lastSeq = -1L
    private var prevTransit = Long.MIN_VALUE
    @Volatile private var closed = false

    /** The bridge has answered: UDP works both ways. */
    @Volatile var working = false; private set

    // Counters for the audio test and the log.
    @Volatile var sent = 0; private set
    @Volatile var sendFailed = 0; private set
    @Volatile var received = 0; private set
    @Volatile var lost = 0; private set
    @Volatile var late = 0; private set
    /** Arrival jitter of the bridge's audio packets, ms (RFC 3550 style). */
    @Volatile var jitterMs = 0.0; private set
    @Volatile var rttCount = 0; private set
    @Volatile var rttSum = 0L; private set
    @Volatile var rttMax = 0; private set

    fun resetRtt() { rttCount = 0; rttSum = 0; rttMax = 0 }

    fun start() {
        Thread({ readLoop() }, "smsmail-bridge-udp").apply { isDaemon = true; start() }
        hello()
    }

    fun hello() = send(KIND_HELLO, ByteArray(0))

    fun send(kind: Int, pcm: ByteArray) {
        if (closed) return
        val plain = ByteArray(5 + pcm.size)
        plain[0] = kind.toByte()
        val stamp = clock()
        for (i in 0 until 4) plain[1 + i] = (stamp ushr (24 - 8 * i)).toByte()
        System.arraycopy(pcm, 0, plain, 5, pcm.size)
        try {
            val pkt: ByteArray
            synchronized(this) {
                val seq = ++sendSeq
                val sealed = Crypto.gcmEncrypt(sendK, SecureChannel.nonce(seq), plain)
                pkt = ByteArray(HDR + sealed.size)
                pkt[0] = 'A'.code.toByte()
                for (i in 0 until 4) pkt[1 + i] = (seq ushr (24 - 8 * i)).toByte()
                System.arraycopy(sealed, 0, pkt, HDR, sealed.size)
            }
            sock.send(DatagramPacket(pkt, pkt.size))
            sent++
        } catch (_: Exception) {
            sendFailed++
        }
    }

    fun close() {
        closed = true
        sock.close()
    }

    private fun readLoop() {
        val buf = ByteArray(2048)
        val p = DatagramPacket(buf, buf.size)
        while (!closed) {
            try {
                p.setLength(buf.size)
                sock.receive(p)
            } catch (_: SocketTimeoutException) {
                // The first hello can beat the bridge to the end of the handshake: repeat until it answers.
                if (!working) hello()
                continue
            } catch (_: IOException) {
                if (closed) return
                SystemClock.sleep(200)
                continue
            }
            val n = p.length
            if (n < HDR + 5 + 16 || buf[0] != 'A'.code.toByte()) continue
            var seq = 0L
            for (i in 1..4) seq = (seq shl 8) or (buf[i].toLong() and 0xFF)
            val plain = try {
                Crypto.gcmDecrypt(recvK, SecureChannel.nonce(seq), buf.copyOfRange(HDR, n))
            } catch (_: Exception) {
                continue
            }
            if (lastSeq >= 0 && seq <= lastSeq) { late++; continue }
            val gap = if (lastSeq >= 0) (seq - lastSeq - 1).toInt() else 0
            lastSeq = seq
            lost += gap
            received++
            working = true
            val kind = plain[0].toInt()
            var stamp = 0
            for (i in 1..4) stamp = (stamp shl 8) or (plain[i].toInt() and 0xFF)
            val now = clock()
            when (kind) {
                KIND_AUDIO -> {
                    // Transit time on two different clocks: only its changes mean anything.
                    val transit = (now.toLong() and 0xFFFFFFFFL) - (stamp.toLong() and 0xFFFFFFFFL)
                    if (prevTransit != Long.MIN_VALUE && gap == 0) {
                        val d = Math.abs(transit - prevTransit).toDouble()
                        if (d < 5000) jitterMs += (d - jitterMs) / 16
                    }
                    prevTransit = transit
                }
                KIND_ECHO -> {
                    val rtt = now - stamp
                    if (rtt in 0..10_000) {
                        rttCount++; rttSum += rtt
                        if (rtt > rttMax) rttMax = rtt
                    }
                }
            }
            if (kind == KIND_HELLO) continue
            listener.onPacket(kind, plain.copyOfRange(5, plain.size), gap)
        }
    }
}
