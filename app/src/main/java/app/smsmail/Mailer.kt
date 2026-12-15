package app.smsmail

import android.content.Context
import java.security.KeyStore
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Date
import java.util.Properties
import javax.mail.Message
import javax.mail.Session
import javax.mail.internet.InternetAddress
import javax.mail.internet.MimeMessage
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * Sends one plain-text email through the configured SMTP server (iCloud or Gmail).
 * Security settings here must not be loosened:
 *  - STARTTLS is REQUIRED (the send fails rather than going out unencrypted)
 *  - the server certificate chain AND hostname are verified
 *  - TLS 1.2 or newer only
 *
 * Older Android versions (4.x) lack some root certificates the mail servers
 * now chain to, so a few well-known public roots ship in res/raw/extra_roots.pem.
 * They are only consulted after the system rejects a chain, and the chain is
 * still fully validated against them.
 */
object Mailer {
    private const val DEFAULT_PORT = 587

    /** Names in the certificate chain Android rejected, for diagnosis only. */
    @Volatile
    var lastChain: String? = null

    /**
     * Trusts what the system trusts; if the system rejects a chain, tries again
     * against the bundled roots only. It never accepts a chain both reject: it
     * notes the certificate names, then rethrows.
     */
    private class RecordingTrustManager(
        private val system: X509TrustManager,
        private val bundled: X509TrustManager?
    ) : X509TrustManager {
        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) =
            system.checkClientTrusted(chain, authType)

        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
            try {
                system.checkServerTrusted(chain, authType)
            } catch (e: CertificateException) {
                try {
                    bundled?.checkServerTrusted(chain, authType) ?: throw e
                } catch (_: CertificateException) {
                    lastChain = chain.joinToString(" | ") {
                        "${cn(it.subjectX500Principal.name)} (issuer ${cn(it.issuerX500Principal.name)})"
                    }
                    throw e
                }
            }
        }

        override fun getAcceptedIssuers(): Array<X509Certificate> =
            system.acceptedIssuers + (bundled?.acceptedIssuers ?: emptyArray())

        private fun cn(name: String): String =
            Regex("CN=([^,]+)").find(name)?.groupValues?.get(1) ?: name.take(40)
    }

    private fun trustManager(ks: KeyStore?): X509TrustManager {
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        tmf.init(ks)
        return tmf.trustManagers.filterIsInstance<X509TrustManager>().first()
    }

    private fun bundledTrustManager(ctx: Context): X509TrustManager? = try {
        val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null) }
        ctx.resources.openRawResource(R.raw.extra_roots).use { input ->
            CertificateFactory.getInstance("X.509").generateCertificates(input)
                .forEachIndexed { i, cert -> ks.setCertificateEntry("extra$i", cert) }
        }
        trustManager(ks)
    } catch (e: Exception) {
        null
    }

    /** The system's roots, then the bundled ones. Also used for Apple's push service (BarkPush). */
    fun trust(ctx: Context): X509TrustManager = RecordingTrustManager(trustManager(null), bundledTrustManager(ctx))

    private fun socketFactory(ctx: Context): javax.net.ssl.SSLSocketFactory {
        val sslCtx = SSLContext.getInstance("TLS")
        sslCtx.init(null, arrayOf<TrustManager>(trust(ctx)), null)
        return sslCtx.socketFactory
    }

    /**
     * TLS versions to allow: 1.2 and 1.3, as far as this Android version has them.
     * Android 4.1–4.4 supports TLS 1.2 but leaves it switched off by default,
     * and naming a version it doesn't know (1.3) would make the connection fail.
     */
    private fun tlsProtocols(sf: javax.net.ssl.SSLSocketFactory): String {
        val supported = (sf.createSocket() as SSLSocket).let { s ->
            try { s.supportedProtocols.toSet() } finally { s.close() }
        }
        val wanted = listOf("TLSv1.2", "TLSv1.3").filter { it in supported }
        check(wanted.isNotEmpty()) { "This Android version has no TLS 1.2" }
        return wanted.joinToString(" ")
    }

    fun send(ctx: Context, cfg: Config, subject: String, body: String) {
        val host = cfg.smtpHost()
        val port = cfg.smtpPort()

        lastChain = null
        val sf = socketFactory(ctx)
        val props = Properties().apply {
            put("mail.smtp.host", host)
            put("mail.smtp.port", port.toString())
            put("mail.smtp.auth", "true")
            put("mail.smtp.starttls.enable", "true")
            put("mail.smtp.starttls.required", "true")
            put("mail.smtp.ssl.checkserveridentity", "true")
            put("mail.smtp.ssl.protocols", tlsProtocols(sf))
            put("mail.smtp.ssl.socketFactory", sf)
            put("mail.smtp.connectiontimeout", "20000")
            put("mail.smtp.timeout", "30000")
            put("mail.smtp.writetimeout", "30000")
        }
        val session = Session.getInstance(props)
        val msg = MimeMessage(session).apply {
            setFrom(InternetAddress(cfg.sender))
            setRecipients(Message.RecipientType.TO, InternetAddress.parse(cfg.recipient, true))
            // Strip control characters so a hostile sender name can't inject headers.
            setSubject(subject.replace(Regex("\\p{Cntrl}"), " "), "UTF-8")
            setText(body, "UTF-8")
            sentDate = Date()
        }
        val transport = session.getTransport("smtp")
        try {
            transport.connect(host, port, cfg.sender, cfg.password)
            transport.sendMessage(msg, msg.allRecipients)
        } finally {
            try { transport.close() } catch (e: Exception) { }
        }
    }
}