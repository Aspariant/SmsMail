package app.smsmail

import android.annotation.TargetApi
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.security.SecureRandom
import java.security.spec.AlgorithmParameterSpec
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * AES-256-GCM helpers. Used ONLY for data at rest on the phone (the queue and
 * the saved credentials). Emails themselves are plain text, by design.
 *
 * Pure javax.crypto, so it can be unit-tested on a normal JVM with any AES key.
 * Output layout: 12-byte IV, then ciphertext + 16-byte GCM tag.
 */
object Crypto {
    private const val IV_LEN = 12
    private const val TAG_BITS = 128
    private const val TRANSFORM = "AES/GCM/NoPadding"

    fun encrypt(key: SecretKey, plain: ByteArray): ByteArray {
        val c = Cipher.getInstance(TRANSFORM)
        if (key.encoded == null) {
            // Android Keystore key: it refuses caller-supplied IVs and makes a
            // fresh random one itself.
            c.init(Cipher.ENCRYPT_MODE, key)
            return c.iv + c.doFinal(plain)
        }
        // Ordinary key (Android 4.1–5.1, unit tests): supply the IV ourselves so
        // its length is always IV_LEN, whatever the provider's default is.
        val iv = Rand.bytes(IV_LEN)
        c.init(Cipher.ENCRYPT_MODE, key, gcmSpec(iv, 0, IV_LEN))
        return iv + c.doFinal(plain)
    }

    fun decrypt(key: SecretKey, blob: ByteArray): ByteArray {
        require(blob.size > IV_LEN) { "ciphertext too short" }
        val c = Cipher.getInstance(TRANSFORM)
        c.init(Cipher.DECRYPT_MODE, key, gcmSpec(blob, 0, IV_LEN))
        // Throws if the data was modified or the key is wrong.
        return c.doFinal(blob, IV_LEN, blob.size - IV_LEN)
    }

    /**
     * AES-GCM with a caller-chosen 12-byte nonce, for the paired-phone link
     * (SecureChannel). The caller must never reuse a nonce with the same key:
     * the link uses fresh keys per connection and a counter as the nonce.
     */
    fun gcmEncrypt(key: SecretKey, nonce: ByteArray, plain: ByteArray): ByteArray {
        val c = Cipher.getInstance(TRANSFORM)
        c.init(Cipher.ENCRYPT_MODE, key, gcmSpec(nonce, 0, nonce.size))
        return c.doFinal(plain)
    }

    fun gcmDecrypt(key: SecretKey, nonce: ByteArray, sealed: ByteArray): ByteArray {
        val c = Cipher.getInstance(TRANSFORM)
        c.init(Cipher.DECRYPT_MODE, key, gcmSpec(nonce, 0, nonce.size))
        return c.doFinal(sealed)
    }

    @OptIn(ExperimentalEncodingApi::class)
    fun encryptString(key: SecretKey, s: String): String =
        Base64.Default.encode(encrypt(key, s.toByteArray(Charsets.UTF_8)))

    @OptIn(ExperimentalEncodingApi::class)
    fun decryptString(key: SecretKey, s: String): String =
        String(decrypt(key, Base64.Default.decode(s)), Charsets.UTF_8)

    /**
     * GCMParameterSpec arrived in Android 4.4 (API 19). Before that, Android's
     * BouncyCastle GCM takes the IV as an IvParameterSpec and always uses a
     * 128-bit tag, which matches TAG_BITS, so both write the same bytes.
     */
    private fun gcmSpec(iv: ByteArray, off: Int, len: Int): AlgorithmParameterSpec =
        if (HAS_GCM_SPEC) Gcm19.spec(TAG_BITS, iv, off, len) else IvParameterSpec(iv, off, len)

    private val HAS_GCM_SPEC = try {
        Class.forName("javax.crypto.spec.GCMParameterSpec")
        true
    } catch (_: ClassNotFoundException) {
        false
    }

    /** Separate class so Android 4.1–4.3 never loads GCMParameterSpec. Only used when HAS_GCM_SPEC. */
    @TargetApi(19)
    private object Gcm19 {
        fun spec(tagBits: Int, iv: ByteArray, off: Int, len: Int): AlgorithmParameterSpec =
            GCMParameterSpec(tagBits, iv, off, len)
    }
}

/**
 * Random bytes for keys and IVs. Reads the kernel's /dev/urandom directly:
 * SecureRandom on Android 4.1–4.3 can be badly seeded (the 2013 "PRNG fixes"
 * issue), and a repeated GCM IV would break the encryption. SecureRandom is
 * only the fallback where /dev/urandom is missing.
 */
object Rand {
    private val fallback by lazy { SecureRandom() }

    fun bytes(n: Int): ByteArray {
        val out = ByteArray(n)
        try {
            FileInputStream(File("/dev/urandom")).use { input ->
                var read = 0
                while (read < n) {
                    val r = input.read(out, read, n - read)
                    if (r < 0) throw IOException("urandom EOF")
                    read += r
                }
            }
        } catch (_: IOException) {
            fallback.nextBytes(out)
        }
        return out
    }

    /** Uniform random index in [0, bound), bound <= 256. */
    fun index(bound: Int): Int {
        require(bound in 1..256)
        val limit = 256 - 256 % bound // reject the top values to avoid modulo bias
        while (true) {
            for (b in bytes(16)) {
                val v = b.toInt() and 0xFF
                if (v < limit) return v % bound
            }
        }
    }
}
