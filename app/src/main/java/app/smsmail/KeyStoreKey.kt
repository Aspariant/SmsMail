package app.smsmail

import android.annotation.TargetApi
import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

/**
 * The one AES-256 key that encrypts this app's data at rest.
 *
 * Android 6+ (API 23): the key lives inside the Android Keystore and is
 * non-exportable: other apps (and a file-level copy of this app's data) cannot
 * read it. Code running inside this app can still ask the Keystore to use it.
 *
 * Android 4.1–5.1: the Keystore cannot hold AES keys, so the key is a random
 * file in the app's private storage instead. Other apps still cannot read it,
 * but a root user or a full copy of the app's data could.
 *
 * Once the file key exists it is always used, even after an OS upgrade to 6+,
 * so data written before the upgrade stays readable.
 */
object KeyStoreKey {
    private const val ALIAS = "smsmail_aes_key"
    private const val PROVIDER = "AndroidKeyStore"
    private const val FILE_NAME = "data_key.bin"
    private const val KEY_BYTES = 32

    @Volatile private var cached: SecretKey? = null

    @Synchronized
    fun get(ctx: Context): SecretKey {
        cached?.let { return it }
        val file = File(ctx.applicationContext.noBackupDir(), FILE_NAME)
        val key = when {
            file.exists() -> readFileKey(file)
            Build.VERSION.SDK_INT >= 23 -> Keystore23.getOrCreate()
            else -> createFileKey(file)
        }
        cached = key
        return key
    }

    private fun readFileKey(file: File): SecretKey {
        val bytes = file.readBytes()
        check(bytes.size == KEY_BYTES) { "key file damaged" }
        return SecretKeySpec(bytes, "AES")
    }

    private fun createFileKey(file: File): SecretKey {
        val bytes = Rand.bytes(KEY_BYTES)
        val tmp = File(file.parentFile, "$FILE_NAME.tmp")
        tmp.writeBytes(bytes)
        check(tmp.renameTo(file)) { "could not store key" }
        return SecretKeySpec(bytes, "AES")
    }

    /** filesDir/no_backup exists as an API only from Android 5; the same folder works everywhere. */
    private fun Context.noBackupDir(): File = File(filesDir.parentFile, "no_backup").apply { mkdirs() }

    /** Kept in its own class so Android 4.x never has to load the API 23 Keystore classes. */
    @TargetApi(23)
    private object Keystore23 {
        fun getOrCreate(): SecretKey {
            val ks = KeyStore.getInstance(PROVIDER).apply { load(null) }
            (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }

            val spec = KeyGenParameterSpec.Builder(
                ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
            val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER)
            gen.init(spec)
            return gen.generateKey()
        }
    }
}
