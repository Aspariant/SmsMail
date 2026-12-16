package app.smsmail

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class MdnsTest {
    private val host = "smsmail-k7p2.local"
    private val ip = byteArrayOf(192.toByte(), 168.toByte(), 1, 23)

    @Test
    fun parsesAQuestion() {
        val q = MdnsPacket.query(0, host, MdnsPacket.TYPE_A, unicast = true)
        val parsed = MdnsPacket.parseQuery(q, q.size)!!
        assertEquals(1, parsed.questions.size)
        assertEquals(host, parsed.questions[0].name)
        assertEquals(MdnsPacket.TYPE_A, parsed.questions[0].type)
        assertTrue(parsed.questions[0].unicastResponse)
    }

    @Test
    fun followsCompressionPointers() {
        // Two questions; the second's name points into the first ("local").
        val first = MdnsPacket.encodeName("a.local")
        val pkt = byteArrayOf(0, 0, 0, 0, 0, 2, 0, 0, 0, 0, 0, 0) + first + byteArrayOf(0, 1, 0, 1) +
            byteArrayOf(12, 's'.code.toByte(), 'm'.code.toByte(), 's'.code.toByte(), 'm'.code.toByte(), 'a'.code.toByte(),
                'i'.code.toByte(), 'l'.code.toByte(), '-'.code.toByte(), 'k'.code.toByte(), '7'.code.toByte(),
                'p'.code.toByte(), '2'.code.toByte(), 0xC0.toByte(), 14) + byteArrayOf(0, 1, 0, 1)
        val parsed = MdnsPacket.parseQuery(pkt, pkt.size)!!
        assertEquals(listOf("a.local", host), parsed.questions.map { it.name })
    }

    @Test
    fun ignoresResponsesAndJunk() {
        val r = MdnsPacket.response(0, host, ip, 20, true, null, MdnsPacket.TYPE_A)
        assertNull(MdnsPacket.parseQuery(r, r.size))
        assertNull(MdnsPacket.parseQuery(ByteArray(5), 5))
        val loop = byteArrayOf(0, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0xC0.toByte(), 12, 0, 1, 0, 1)
        assertNull(MdnsPacket.parseQuery(loop, loop.size)) // pointer to itself
    }

    @Test
    fun answerCarriesTheAddress() {
        val r = MdnsPacket.response(0, host, ip, 20, true, null, MdnsPacket.TYPE_A)
        // Header: id 0, flags 8400, 0 questions, 1 answer, 0 authority, 1 additional (NSEC).
        assertArrayEquals(byteArrayOf(0, 0, 0x84.toByte(), 0, 0, 0, 0, 1, 0, 0, 0, 1), r.copyOf(12))
        val name = MdnsPacket.encodeName(host)
        val rr = r.copyOfRange(12, 12 + name.size + 14)
        assertArrayEquals(name, rr.copyOf(name.size))
        assertArrayEquals(byteArrayOf(0, 1, 0x80.toByte(), 1, 0, 0, 0, 20, 0, 4) + ip, rr.copyOfRange(name.size, rr.size))
        // Set -Dsmsmail.mdnsDir=/dir to decode the packets with another DNS library.
        System.getProperty("smsmail.mdnsDir")?.let { d ->
            File(d).mkdirs()
            File(d, "a.bin").writeBytes(r)
            File(d, "aaaa.bin").writeBytes(MdnsPacket.response(0, host, ip, 20, true, null, MdnsPacket.TYPE_AAAA))
            val q = MdnsPacket.parseQuery(MdnsPacket.query(77, host, MdnsPacket.TYPE_A, false), 100)!!.questions[0]
            File(d, "legacy.bin").writeBytes(MdnsPacket.response(77, host, ip, 10, false, q, MdnsPacket.TYPE_A))
        }
    }

    /** Live check on a real network: -Dsmsmail.liveMdns=1, then resolve smsmail-test.local from another shell. */
    @Test
    fun liveResponder() {
        val seconds = System.getProperty("smsmail.liveMdns")?.toIntOrNull() ?: return
        val r = MdnsResponder("smsmail-test")
        r.restart()
        assertTrue("responder did not start", r.running)
        Thread.sleep(seconds * 1000L)
        r.stop()
    }
}
