package app.smsmail

import org.conscrypt.Conscrypt
import java.security.Provider
import java.security.Security

/**
 * Modern TLS for Android 4.x, for Bark notifications only.
 *
 * Android 4.x can do TLS 1.2 but has none of the AES-GCM cipher suites, and
 * no ALPN (which HTTP/2 needs). Apple's push service and Bark's relay accept
 * nothing else, so the built-in TLS fails with SSLHandshakeException.
 * Conscrypt is Google's TLS library, the same one built into Android 5 and
 * later. Version 2.5.2 is the last one that runs on Android 4.x. It brings
 * TLS 1.3, AES-GCM and ALPN.
 *
 * Email and SmsMail's local servers keep the system's TLS.
 */
object ModernTls {
    /**
     * OkHttp 3.12 only uses ALPN on Android 4.x when a security provider of
     * this name is installed (Google Play services' name for its own copy of
     * Conscrypt). So Conscrypt is registered under it, last in the list, so
     * that nothing else in the app changes TLS provider.
     */
    private const val NAME = "GMSCore_OpenSSL"

    @Volatile private var provider: Provider? = null
    @Volatile private var failure: String? = null

    /** Conscrypt, or null if it can't load here (then [failure] says why). */
    @Synchronized
    fun provider(): Provider? {
        provider?.let { return it }
        if (failure != null) return null
        return try {
            check(Conscrypt.isAvailable()) { "native library missing" }
            val p = Conscrypt.newProviderBuilder().setName(NAME).build()
            if (Security.getProvider(NAME) == null) Security.addProvider(p)
            provider = p
            p
        } catch (t: Throwable) { // UnsatisfiedLinkError on a CPU it has no library for
            failure = "${t.javaClass.simpleName}: ${t.message}"
            null
        }
    }

    fun failure(): String? = failure
}
