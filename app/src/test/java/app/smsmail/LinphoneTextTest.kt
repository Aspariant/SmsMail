package app.smsmail

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LinphoneTextTest {
    @Test fun addresses() {
        val home = LinphoneText.DOMAIN
        assertEquals("sara" to home, LinphoneText.address(" sara "))
        assertEquals("sara" to home, LinphoneText.address("sip:sara@sip.linphone.org;transport=tls"))
        assertEquals("sara" to "sip.example.com:5061", LinphoneText.address("sara@SIP.example.com:5061"))
        assertEquals("+15550100" to home, LinphoneText.address("+15550100"))
        for (bad in listOf("", "@", "sara@", "@example.com", "sa ra", "sara@exa mple", "sa\nra@example.com", "a\"b", "<sara>"))
            assertNull(bad, LinphoneText.address(bad))
    }

    @Test fun oneChatPerNumber() {
        val k = LinphoneText.chatKey("+966 55 123 4567")
        assertEquals(k, LinphoneText.chatKey("0551234567"))
        assertEquals(k, LinphoneText.chatKey("00966551234567"))
        assertNotEquals(k, LinphoneText.chatKey("0551234568"))
        assertEquals("1234", LinphoneText.chatKey("1234"))
        assertEquals(LinphoneText.chatKey("MyBank"), LinphoneText.chatKey("mybank "))
        assertNotEquals(LinphoneText.chatKey("Bank1234"), LinphoneText.chatKey("1234"))
        assertTrue(LinphoneText.chatKey("Unknown").startsWith("@"))
    }

    @Test fun phoneNumbers() {
        assertEquals("+966551234567", LinphoneText.phoneNumber("+966 (55) 123-4567"))
        assertEquals("*100#", LinphoneText.phoneNumber("*100#"))
        assertEquals("+966551234567", LinphoneText.phoneNumber("\u202a+966551234567\u202c"))
        for (bad in listOf("", "Sara", "12", "055 Sara", "055+123")) assertNull(bad, LinphoneText.phoneNumber(bad))
    }

    @Test fun commands() {
        assertTrue(LinphoneText.isCallCommand(" Call "))
        assertFalse(LinphoneText.isCallCommand("call me"))
        assertFalse(LinphoneText.isCallCommand("call."))
        assertEquals("0123 456", (LinphoneText.command("CALL 0123 456") as LinphoneText.Command.Call).who)
        assertEquals("Sara", (LinphoneText.command("call Sara") as LinphoneText.Command.Call).who)
        assertEquals("Callum", (LinphoneText.command("Callum") as LinphoneText.Command.Open).who)
        for (t in listOf("", "help", "call", "Hi", "a\nb")) assertTrue(t, LinphoneText.command(t) is LinphoneText.Command.Help)
    }

    @Test fun callerNameCantBreakOut() {
        assertEquals("\"Sara\"", LinphoneText.quoted("Sara"))
        val q = LinphoneText.quoted("a\" <sip:evil@example.com>\r\nX: y\\")
        assertEquals(2, q.count { it == '"' })
        assertTrue(q.none { it in "<>\\\r\n" })
    }
}
