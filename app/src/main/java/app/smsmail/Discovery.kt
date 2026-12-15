package app.smsmail

import android.content.Context
import android.net.wifi.WifiManager
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException

/**
 * How the receiver finds the SIM phone after the network changes.
 *
 * The receiver tries, in order:
 *  1. every SIM phone that answers a UDP broadcast on this network,
 *  2. the Wi-Fi gateway (when the receiver is on the SIM phone's hotspot, the
 *     SIM phone IS the gateway),
 *  3. the last address that worked.
 * A broadcast answer must carry an HMAC of the receiver's random challenge, so
 * only the paired SIM phone is believed. The TCP handshake checks again anyway.
 */
object Discovery {
    private val ASK = "SMP1?".toByteArray(Charsets.US_ASCII)
    private val ANSWER = "SMP1!".toByteArray(Charsets.US_ASCII)
    private val BRIDGE_ASK = "SMB1?".toByteArray(Charsets.US_ASCII)
    private val BRIDGE_ANSWER = "SMB1!".toByteArray(Charsets.US_ASCII)

    // ---- SIM phone side ----

    /** Answers discovery broadcasts until the socket is closed. Runs on its own thread. */
    class Responder(private val secret: ByteArray) {
        @Volatile private var socket: DatagramSocket? = null

        fun start() {
            val s = try {
                DatagramSocket(null).apply {
                    reuseAddress = true
                    broadcast = true
                    bind(InetSocketAddress(PairCrypto.UDP_PORT))
                }
            } catch (_: Exception) {
                return // discovery is a convenience; gateway and last-address still work
            }
            socket = s
            Thread({
                val buf = ByteArray(64)
                while (!s.isClosed) {
                    try {
                        val p = DatagramPacket(buf, buf.size)
                        s.receive(p)
                        if (p.length != ASK.size + 16) continue
                        if (!buf.copyOfRange(0, ASK.size).contentEquals(ASK)) continue
                        val challenge = buf.copyOfRange(ASK.size, ASK.size + 16)
                        val proof = PairCrypto.hmac(secret, "beacon".toByteArray(), challenge).copyOf(16)
                        val reply = ANSWER + byteArrayOf(
                            (PairCrypto.TCP_PORT shr 8).toByte(), PairCrypto.TCP_PORT.toByte()
                        ) + proof
                        s.send(DatagramPacket(reply, reply.size, p.address, p.port))
                    } catch (_: IOException) {
                        if (s.isClosed) break
                    }
                }
            }, "smsmail-discovery").apply { isDaemon = true }.start()
        }

        fun stop() {
            socket?.close()
            socket = null
        }
    }

    // ---- receiver side ----

    /** Addresses to try, best first. Blocks for up to [waitMs]. */
    fun candidates(ctx: Context, secret: ByteArray, lastHost: String?, waitMs: Int = 1500): List<String> {
        val out = LinkedHashSet<String>()
        out += broadcastSearch(secret, waitMs, ASK, ANSWER, PairCrypto.UDP_PORT)
        gateway(ctx)?.let { out += it }
        lastHost?.let { out += it }
        return out.toList()
    }

    /** The call bridge's addresses to try: whatever answers a broadcast, then the last one that worked. */
    fun bridgeCandidates(secret: ByteArray, lastHost: String?, waitMs: Int = 1500): List<String> {
        val out = LinkedHashSet<String>()
        out += broadcastSearch(secret, waitMs, BRIDGE_ASK, BRIDGE_ANSWER, PairCrypto.BRIDGE_UDP_PORT)
        lastHost?.let { out += it }
        return out.toList()
    }

    @Suppress("DEPRECATION")
    private fun gateway(ctx: Context): String? = try {
        val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val g = wm.dhcpInfo?.gateway ?: 0
        if (g == 0) null
        else "${g and 0xFF}.${(g shr 8) and 0xFF}.${(g shr 16) and 0xFF}.${(g shr 24) and 0xFF}"
    } catch (_: Exception) {
        null
    }

    private fun broadcastSearch(secret: ByteArray, waitMs: Int, ask0: ByteArray, answer: ByteArray, port: Int): List<String> {
        val found = ArrayList<String>()
        val s = try {
            DatagramSocket().apply { broadcast = true; soTimeout = 250 }
        } catch (_: Exception) {
            return found
        }
        try {
            val challenge = Rand.bytes(16)
            val ask = ask0 + challenge
            val expected = PairCrypto.hmac(secret, "beacon".toByteArray(), challenge).copyOf(16)
            for (target in broadcastAddresses()) {
                try {
                    s.send(DatagramPacket(ask, ask.size, target, port))
                } catch (_: IOException) { }
            }
            val deadline = System.currentTimeMillis() + waitMs
            val buf = ByteArray(64)
            while (System.currentTimeMillis() < deadline) {
                try {
                    val p = DatagramPacket(buf, buf.size)
                    s.receive(p)
                    if (p.length != answer.size + 2 + 16) continue
                    if (!buf.copyOfRange(0, answer.size).contentEquals(answer)) continue
                    val proof = buf.copyOfRange(answer.size + 2, answer.size + 18)
                    if (!PairCrypto.same(proof, expected)) continue
                    p.address?.hostAddress?.let { if (it !in found) found += it }
                    break // one SIM phone (or bridge) is all there is
                } catch (_: SocketTimeoutException) {
                } catch (_: IOException) {
                    break
                }
            }
        } finally {
            s.close()
        }
        return found
    }

    private fun broadcastAddresses(): List<InetAddress> {
        val list = ArrayList<InetAddress>()
        try {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                .filter { it.isUp && !it.isLoopback }
                .forEach { nif ->
                    nif.interfaceAddresses.orEmpty().forEach { ia ->
                        if (ia.address is Inet4Address) ia.broadcast?.let { list += it }
                    }
                }
        } catch (_: Exception) { }
        try { list += InetAddress.getByName("255.255.255.255") } catch (_: Exception) { }
        return list.distinct()
    }
}
