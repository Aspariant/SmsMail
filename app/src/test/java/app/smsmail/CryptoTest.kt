package app.smsmail

import org.junit.Assert.assertEquals
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.GeneralSecurityException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/** Runs on a normal JVM: the Keystore is swapped for an ordinary AES key. */
class CryptoTest {
    private fun newKey(): SecretKey =
        KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    @Test
    fun roundTrip() {
        val key = newKey()
        val text = "Your code is 123456 \u00e9\u4e2d\n(line two)"
        assertEquals(text, Crypto.decryptString(key, Crypto.encryptString(key, text)))
    }

    @Test
    fun ivIsFreshEachTime() {
        val key = newKey()
        val a = Crypto.encryptString(key, "same")
        val b = Crypto.encryptString(key, "same")
        assertFalse(a == b)
    }

    @Test(expected = GeneralSecurityException::class)
    fun wrongKeyFails() {
        val blob = Crypto.encrypt(newKey(), "secret".toByteArray())
        Crypto.decrypt(newKey(), blob)
    }

    @Test(expected = GeneralSecurityException::class)
    fun tamperedDataFails() {
        val key = newKey()
        val blob = Crypto.encrypt(key, "secret".toByteArray())
        blob[blob.size - 1] = (blob[blob.size - 1].toInt() xor 1).toByte()
        Crypto.decrypt(key, blob)
    }

    /** Data saved by older versions used java.util.Base64; it must still decrypt, and vice versa. */
    @Test
    fun base64CompatibleWithOldFormat() {
        val key = newKey()
        for (len in 0..40) {
            val text = "x".repeat(len) + "\u00e9"
            val blob = Crypto.encrypt(key, text.toByteArray(Charsets.UTF_8))
            val oldStyle = java.util.Base64.getEncoder().encodeToString(blob)
            assertEquals(text, Crypto.decryptString(key, oldStyle))
            val newStyle = Crypto.encryptString(key, text)
            assertEquals(text, String(Crypto.decrypt(key, java.util.Base64.getDecoder().decode(newStyle)), Charsets.UTF_8))
        }
    }

    @Test
    fun ivIsTwelveBytes() {
        val blob = Crypto.encrypt(newKey(), ByteArray(5))
        assertEquals(12 + 5 + 16, blob.size)
    }

    @Test
    fun randomIndexStaysInRangeAndCoversAll() {
        val seen = BooleanArray(31)
        repeat(5000) {
            val i = Rand.index(31)
            assertTrue(i in 0 until 31)
            seen[i] = true
        }
        assertTrue(seen.all { it })
        assertFalse(Rand.bytes(32).contentEquals(Rand.bytes(32)))
        assertArrayEquals(ByteArray(0), Rand.bytes(0))
    }
}
