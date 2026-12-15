package app.smsmail

import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket

/**
 * Answers "who is smsmail-xxxx.local?" on the local network (multicast DNS,
 * the same thing printers and Macs use, RFC 6762).
 *
 * iPhones look up ".local" names this way by themselves, so the Shortcut URL
 * and the phone page can use http(s)://smsmail-xxxx.local instead of an IP
 * address. When this phone's address changes (new DHCP lease, MAC address
 * rotation, a hotspot restart with a new subnet), the name simply points to
 * the new address: nothing on the iPhone has to change.
 *
 * Only the A (IPv4) record for this one name is answered.
 */
class MdnsResponder(hostLabel: String) {
    val hostName = "$hostLabel.local"

    @Volatile private var socket: MulticastSocket? = null
    @Volatile var running = false
        private set
    private val sendLock = Any()

    companion object {
        private const val PORT = 5353
        private const val TTL = 20 // seconds: short, so an iPhone that missed an update asks again soon
        private val GROUP: InetAddress by lazy { InetAddress.getByName("224.0.0.251") }
        private const val TAG = "SmsMailMdns"
    }

    /** Opens the socket on every current interface and announces the name. Call again after network changes. */
    @Synchronized
    fun restart() {
        stopSocket()
        val addrs = Net.lanAddresses()
        if (addrs.isEmpty()) { running = false; return }
        val s = try {
            MulticastSocket(null).apply {
                reuseAddress = true
                bind(InetSocketAddress(PORT))
                timeToLive = 255
            }
        } catch (e: Exception) {
            Log.w(TAG, "cannot listen on 5353: $e")
            running = false
            return
        }
        var joined = 0
        for (nif in addrs.map { it.nif }.distinctBy { it.name }) {
            try {
                s.joinGroup(InetSocketAddress(GROUP, PORT), nif); joined++
            } catch (e: Exception) {
                Log.w(TAG, "join ${nif.name}: $e")
            }
        }
        if (joined == 0) { s.close(); running = false; return }
        socket = s
        running = true
        Thread({ receiveLoop(s) }, "smsmail-mdns").apply { isDaemon = true }.start()
        // Unsolicited announcements (twice, as RFC 6762 asks) so iPhones replace any old address at once.
        Thread({
            try {
                announce(s); Thread.sleep(1000); announce(s)
            } catch (_: Exception) { }
        }, "smsmail-mdns-announce").apply { isDaemon = true }.start()
    }

    @Synchronized
    fun stop() {
        stopSocket()
        running = false
    }

    private fun stopSocket() {
        socket?.close()
        socket = null
    }

    private fun announce(s: MulticastSocket) {
        for (a in Net.lanAddresses()) {
            val pkt = MdnsPacket.response(0, hostName, a.addr.address, TTL, cacheFlush = true, echo = null, type = MdnsPacket.TYPE_A)
            sendMulticast(s, a, pkt)
        }
    }

    private fun receiveLoop(s: MulticastSocket) {
        val buf = ByteArray(9000)
        while (!s.isClosed) {
            val p = DatagramPacket(buf, buf.size)
            try {
                s.receive(p)
            } catch (_: IOException) {
                if (s.isClosed) break else continue
            }
            try {
                handle(s, p)
            } catch (e: Exception) {
                Log.w(TAG, "bad packet: $e")
            }
        }
    }

    private fun handle(s: MulticastSocket, p: DatagramPacket) {
        val q = MdnsPacket.parseQuery(p.data, p.length) ?: return
        val src = p.address ?: return
        val legacy = p.port != PORT // a plain DNS resolver asking the multicast address (RFC 6762 §6.7)
        for (question in q.questions) {
            if (!question.name.equals(hostName, ignoreCase = true)) continue
            if (question.type !in setOf(MdnsPacket.TYPE_A, MdnsPacket.TYPE_AAAA, MdnsPacket.TYPE_ANY)) continue
            val local = Net.lanAddresses().let { all -> all.firstOrNull { Net.sameSubnet(it, src) } ?: all.firstOrNull() } ?: return
            val pkt = MdnsPacket.response(
                id = if (legacy) q.id else 0,
                host = hostName,
                ipv4 = local.addr.address,
                ttl = if (legacy) 10 else TTL,
                cacheFlush = !legacy,
                echo = if (legacy) question else null,
                type = question.type,
            )
            if (legacy || question.unicastResponse) {
                synchronized(sendLock) { s.send(DatagramPacket(pkt, pkt.size, src, p.port)) }
            }
            if (!legacy) sendMulticast(s, local, pkt)
        }
    }

    private fun sendMulticast(s: MulticastSocket, via: Net.LanAddr, pkt: ByteArray) {
        try {
            synchronized(sendLock) {
                s.networkInterface = via.nif
                s.send(DatagramPacket(pkt, pkt.size, GROUP, PORT))
            }
        } catch (e: Exception) {
            Log.w(TAG, "send on ${via.nif.name}: $e")
        }
    }
}

/** Reading mDNS questions and writing the one answer SmsMail gives. Plain JVM, unit-tested. */
object MdnsPacket {
    const val TYPE_A = 1
    const val TYPE_AAAA = 28
    const val TYPE_NSEC = 47
    const val TYPE_ANY = 255

    class Question(val name: String, val type: Int, val unicastResponse: Boolean)
    class Query(val id: Int, val questions: List<Question>)

    /** The questions in a query, or null for responses and broken packets. */
    fun parseQuery(b: ByteArray, len: Int): Query? {
        if (len < 12) return null
        fun u16(i: Int) = ((b[i].toInt() and 0xFF) shl 8) or (b[i + 1].toInt() and 0xFF)
        val flags = u16(2)
        if (flags and 0x8000 != 0) return null // a response, not a question
        if (flags and 0x7800 != 0) return null // only standard queries
        val qd = u16(4)
        if (qd > 32) return null
        var pos = 12
        val out = ArrayList<Question>()
        repeat(qd) {
            val (name, next) = readName(b, len, pos) ?: return null
            if (next + 4 > len) return null
            val type = u16(next)
            val cls = u16(next + 2)
            pos = next + 4
            if ((cls and 0x7FFF) == 1 || (cls and 0x7FFF) == 255) out += Question(name, type, cls and 0x8000 != 0)
        }
        return Query(u16(0), out)
    }

    /** A name at [start], following compression pointers. Returns the name and where the field ends. */
    private fun readName(b: ByteArray, len: Int, start: Int): Pair<String, Int>? {
        val labels = ArrayList<String>()
        var pos = start
        var end = -1
        var jumps = 0
        while (true) {
            if (pos >= len) return null
            val l = b[pos].toInt() and 0xFF
            when {
                l == 0 -> { if (end < 0) end = pos + 1; break }
                l and 0xC0 == 0xC0 -> {
                    if (pos + 1 >= len || ++jumps > 16) return null
                    if (end < 0) end = pos + 2
                    pos = ((l and 0x3F) shl 8) or (b[pos + 1].toInt() and 0xFF)
                }
                l and 0xC0 != 0 -> return null
                else -> {
                    if (pos + 1 + l > len) return null
                    labels += String(b, pos + 1, l, Charsets.UTF_8)
                    pos += 1 + l
                }
            }
        }
        return labels.joinToString(".") to end
    }

    fun encodeName(name: String): ByteArray {
        val out = ByteArrayOutputStream()
        for (label in name.trimEnd('.').split('.')) {
            val bytes = label.toByteArray(Charsets.UTF_8)
            out.write(bytes.size); out.write(bytes)
        }
        out.write(0)
        return out.toByteArray()
    }

    /**
     * The answer for [host]. For A and ANY questions: the IPv4 address, plus an
     * NSEC record saying there is no IPv6 address (so the iPhone doesn't wait
     * for one). For AAAA questions: only that NSEC record.
     */
    fun response(id: Int, host: String, ipv4: ByteArray, ttl: Int, cacheFlush: Boolean, echo: Question?, type: Int): ByteArray {
        val name = encodeName(host)
        val cls = 1 or (if (cacheFlush) 0x8000 else 0)
        val a = record(name, TYPE_A, cls, ttl, ipv4)
        val nsec = record(name, TYPE_NSEC, cls, ttl, name + byteArrayOf(0, 1, 0x40)) // window 0: only type A exists
        val (answers, additional) = when (type) {
            TYPE_AAAA -> listOf(nsec) to emptyList()
            TYPE_ANY -> listOf(a, nsec) to emptyList()
            else -> listOf(a) to listOf(nsec)
        }
        val out = ByteArrayOutputStream()
        fun u16(v: Int) { out.write((v shr 8) and 0xFF); out.write(v and 0xFF) }
        u16(id); u16(0x8400) // response, authoritative
        u16(if (echo != null) 1 else 0); u16(answers.size); u16(0); u16(additional.size)
        if (echo != null) { out.write(encodeName(echo.name)); u16(echo.type); u16(1) }
        answers.forEach { out.write(it) }
        additional.forEach { out.write(it) }
        return out.toByteArray()
    }

    private fun record(name: ByteArray, type: Int, cls: Int, ttl: Int, rdata: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        fun u16(v: Int) { out.write((v shr 8) and 0xFF); out.write(v and 0xFF) }
        out.write(name); u16(type); u16(cls)
        u16(ttl ushr 16); u16(ttl and 0xFFFF)
        u16(rdata.size); out.write(rdata)
        return out.toByteArray()
    }

    /** For tests: a query as an iPhone sends it. */
    fun query(id: Int, name: String, type: Int, unicast: Boolean): ByteArray {
        val out = ByteArrayOutputStream()
        fun u16(v: Int) { out.write((v shr 8) and 0xFF); out.write(v and 0xFF) }
        u16(id); u16(0); u16(1); u16(0); u16(0); u16(0)
        out.write(encodeName(name)); u16(type); u16(1 or (if (unicast) 0x8000 else 0))
        return out.toByteArray()
    }

}
