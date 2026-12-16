package app.smsmail

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.net.Inet4Address
import java.net.InetAddress
import java.net.Socket
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory

/**
 * The hand-built certificates, checked by the JVM's own X.509 and TLS code
 * (which enforces Name Constraints, key usage and host names, like iOS).
 */
class LocalCaTest {
    private val host = "smsmail-test.local"
    private val now = System.currentTimeMillis()

    private fun parse(der: ByteArray) =
        CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(der)) as X509Certificate

    private class Issued(val ca: X509Certificate, val leaf: X509Certificate, val server: SSLContext)

    private fun issue(dns: String = host, ips: List<String> = listOf("192.168.1.23")): Issued {
        val caKp = CertMaker.newKeyPair()
        val ca = parse(CertMaker.caCert(caKp, "SmsMail local CA (test)", now))
        val leafKp = CertMaker.newKeyPair()
        val leafDer = CertMaker.leafCert(caKp.private, caKp.public, ca.subjectX500Principal.encoded, leafKp.public,
            listOf(dns), ips.map { InetAddress.getByName(it) as Inet4Address }, now)
        val leaf = parse(leafDer)
        // Set -Dsmsmail.certDir=/some/dir to check the files with openssl.
        System.getProperty("smsmail.certDir")?.let { d ->
            File(d).mkdirs()
            File(d, "ca.pem").writeText(CertMaker.pem(ca.encoded))
            File(d, "leaf.pem").writeText(CertMaker.pem(leafDer))
        }
        return Issued(ca, leaf, CertMaker.serverContext(leafKp.private, leaf, ca))
    }

    @Test
    fun certificatesHaveWhatIosNeeds() {
        val i = issue()
        i.ca.verify(i.ca.publicKey)
        i.leaf.verify(i.ca.publicKey)
        i.leaf.checkValidity()
        assertEquals(i.ca.subjectX500Principal, i.leaf.issuerX500Principal)
        assertEquals(0, i.ca.basicConstraints)
        assertEquals(-1, i.leaf.basicConstraints)
        assertTrue(i.leaf.extendedKeyUsage.contains("1.3.6.1.5.5.7.3.1"))
        assertTrue(i.ca.keyUsage[5]) // keyCertSign
        assertTrue(i.leaf.keyUsage[0] && i.leaf.keyUsage[2])
        val days = (i.leaf.notAfter.time - i.leaf.notBefore.time) / (24 * 3600 * 1000)
        assertTrue("iOS allows at most 825 days, got $days", days <= 825)
        val sans = i.leaf.subjectAlternativeNames.map { it[0] as Int to it[1] as String }
        assertTrue(sans.contains(2 to host))
        assertTrue(sans.contains(7 to "192.168.1.23"))
        assertTrue(i.ca.criticalExtensionOIDs.contains("2.5.29.30")) // Name Constraints
    }

    @Test
    fun tlsHandshakeWithHostNameCheck() {
        val i = issue()
        assertEquals("hello", handshake(i, host))
    }

    /**
     * Java does not apply a root's Name Constraints, so this asks OpenSSL (like
     * iOS, it does). Skipped where OpenSSL isn't installed.
     */
    @Test
    fun opensslAcceptsLocalAndRejectsRealWebsiteNames() {
        org.junit.Assume.assumeTrue(opensslWorks())
        val good = issue()
        assertTrue(opensslVerify(good, host).first)
        val bad = issue(dns = "www.example.com", ips = emptyList())
        val (ok, out) = opensslVerify(bad, "www.example.com")
        assertTrue("a certificate outside .local was accepted: $out", !ok && out.contains("subtree violation"))
        val badIp = issue(dns = host, ips = listOf("8.8.8.8"))
        assertTrue(!opensslVerify(badIp, host).first)
    }

    private fun opensslWorks() = try {
        ProcessBuilder("openssl", "version").start().waitFor() == 0
    } catch (_: Exception) { false }

    private fun opensslVerify(i: Issued, name: String): Pair<Boolean, String> {
        val dir = java.nio.file.Files.createTempDirectory("smsmail-ca").toFile()
        try {
            File(dir, "ca.pem").writeText(CertMaker.pem(i.ca.encoded))
            File(dir, "leaf.pem").writeText(CertMaker.pem(i.leaf.encoded))
            val p = ProcessBuilder("openssl", "verify", "-CAfile", File(dir, "ca.pem").path, "-purpose", "sslserver",
                "-verify_hostname", name, File(dir, "leaf.pem").path).redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().readText()
            return (p.waitFor() == 0) to out
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun privateRanges() {
        fun p(s: String) = CertMaker.isPrivate(InetAddress.getByName(s) as Inet4Address)
        assertTrue(p("192.168.43.1") && p("10.1.2.3") && p("172.20.0.5") && p("169.254.9.9"))
        assertTrue(!p("8.8.8.8") && !p("172.32.0.1") && !p("100.64.0.1"))
    }

    @Test
    fun derBasics() {
        assertEquals("06 03 55 1D 11", hex(Der.oid("2.5.29.17")))
        assertEquals("06 09 2A 86 48 86 F7 0D 01 01 0B", hex(Der.oid("1.2.840.113549.1.1.11")))
        val long = Der.octets(ByteArray(300))
        assertEquals("04 82 01 2C", hex(long.copyOf(4)))
        assertEquals(0x17, Der.time(1_800_000_000_000L)[0].toInt()) // 2027: UTCTime
        assertEquals(0x18, Der.time(2_600_000_000_000L)[0].toInt()) // 2052: GeneralizedTime
    }

    private fun hex(b: ByteArray) = b.joinToString(" ") { "%02X".format(it) }

    /** Runs a TLS server with the leaf and a client that trusts only the CA. Returns what the server sent. */
    private fun handshake(i: Issued, name: String): String {
        val server = i.server.serverSocketFactory.createServerSocket(0, 1, InetAddress.getLoopbackAddress()) as SSLServerSocket
        val pool = Executors.newSingleThreadExecutor()
        try {
            val accepted = pool.submit {
                (server.accept() as SSLSocket).use { s ->
                    s.soTimeout = 5000
                    s.outputStream.write("hello".toByteArray()); s.outputStream.flush()
                    try { s.inputStream.read() } catch (_: Exception) { }
                }
            }
            val trust = KeyStore.getInstance("PKCS12").apply { load(null, null); setCertificateEntry("ca", i.ca) }
            val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(trust) }
            val client = SSLContext.getInstance("TLS").apply { init(null, tmf.trustManagers, null) }
            val raw = Socket(InetAddress.getLoopbackAddress(), server.localPort)
            val s = client.socketFactory.createSocket(raw, name, server.localPort, true) as SSLSocket
            s.soTimeout = 5000
            s.sslParameters = s.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
            val got = s.use {
                it.startHandshake()
                val buf = ByteArray(5)
                var n = 0
                while (n < 5) { val r = it.inputStream.read(buf, n, 5 - n); if (r < 0) break; n += r }
                String(buf, 0, n)
            }
            accepted.get(5, TimeUnit.SECONDS)
            return got
        } finally {
            pool.shutdownNow()
            server.close()
        }
    }
}
