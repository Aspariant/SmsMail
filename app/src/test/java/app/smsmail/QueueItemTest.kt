package app.smsmail

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class QueueItemTest {
    @Test
    fun callFromSavedContactShowsNameAndNumber() {
        val item = Queue.Item("CALL", "+966500000000", 0L, "Ahmed Ali")
        assertEquals("Incoming call from Ahmed Ali (+966500000000)", item.title())
        assertEquals("Ahmed Ali", item.callerName)
    }

    @Test
    fun callFromUnknownNumberKeepsOldTitle() {
        val item = Queue.Item("CALL", "+966500000000", 0L, "")
        assertEquals("Incoming call: +966500000000", item.title())
        assertNull(item.callerName)
    }

    @Test
    fun smsTextIsNeverTreatedAsAName() {
        val item = Queue.Item("SMS", "+966500000000", 0L, "Your code is 1234")
        assertEquals("SMS from +966500000000", item.title())
        assertNull(item.callerName)
    }
}
