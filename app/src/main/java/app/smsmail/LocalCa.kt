package app.smsmail

import android.content.Context
import java.io.ByteArrayInputStream
import java.io.File
import java.math.BigInteger
import java.net.Inet4Address
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

/**
 * The phone page for iPhone calls needs HTTPS: Safari only gives a web page
 * the microphone over a secure connection. There is no public certificate for
 * a phone on a home network, so SmsMail makes its own small certificate
 * authority (CA). The iPhone installs and trusts it once; after that Safari
 * treats https://smsmail-xxxx.local:8443 like any secure site.
 *
 * The CA is limited by Name Constraints to ".local" names and private network
 * addresses, so even if its key leaked it could not impersonate real websites.
 * Its private key never leaves this phone and is stored encrypted at rest.
 */
object LocalCa {
    private const val CA_CERT = "ca.der"
    private const val CA_KEY = "ca.key.enc"
    private const val LEAF_CERT = "leaf.der"
    private const val LEAF_KEY = "leaf.key.enc"
    /** Re-issue the server certificate this long before it expires. */
    private const val RENEW_BEFORE_MS = 60L * 24 * 3600 * 1000

    private fun dir(ctx: Context) = File(ctx.filesDir, "tls").apply { mkdirs() }

    /** The CA certificate (DER) for the iPhone to install, creating the CA on first use. Slow the first time. */
    @Synchronized
    fun caCert(ctx: Context): ByteArray {
        val f = File(dir(ctx), CA_CERT)
        if (f.exists() && File(dir(ctx), CA_KEY).exists()) return f.readBytes()
        val kp = CertMaker.newKeyPair()
        val der = CertMaker.caCert(kp, "SmsMail local CA (${Store(ctx).lanHost()})", System.currentTimeMillis())
        writeKey(ctx, CA_KEY, kp.private)
        atomicWrite(File(dir(ctx), CA_CERT), der)
        // A new CA invalidates the old server certificate.
        File(dir(ctx), LEAF_CERT).delete()
        return der
    }

    /** SHA-256 fingerprint of the CA, as iOS shows it under the profile's "More Details". */
    fun caFingerprint(ctx: Context): String =
        MessageDigest.getInstance("SHA-256").digest(caCert(ctx)).joinToString(" ") { "%02X".format(it) }

    /**
     * TLS context for the phone page server, with a server certificate that
     * covers [hostName] and [ips]. Issues a new one when the names changed or
     * it is close to expiring. Slow the first time (key generation).
     */
    @Synchronized
    fun sslContext(ctx: Context, hostName: String, ips: List<Inet4Address>): SSLContext {
        val caDer = caCert(ctx)
        val ca = parse(caDer)
        val caKey = readKey(ctx, CA_KEY)
        val leafKeyPair = readKeyPair(ctx, LEAF_KEY) ?: CertMaker.newKeyPair().also { writeKey(ctx, LEAF_KEY, it.private) }
        val wanted = ips.filter { CertMaker.isPrivate(it) }
        val leafFile = File(dir(ctx), LEAF_CERT)
        var leaf = if (leafFile.exists()) try { parse(leafFile.readBytes()) } catch (_: Exception) { null } else null
        if (leaf == null || !covers(leaf, hostName, wanted) || expiresSoon(leaf) ||
            !leaf.publicKey.encoded.contentEquals(leafKeyPair.public.encoded) || !signedBy(leaf, ca)
        ) {
            val der = CertMaker.leafCert(caKey, ca.publicKey, ca.subjectX500Principal.encoded,
                leafKeyPair.public, listOf(hostName), wanted, System.currentTimeMillis())
            atomicWrite(leafFile, der)
            leaf = parse(der)
        }
        return CertMaker.serverContext(leafKeyPair.private, leaf, ca)
    }

    private fun covers(leaf: X509Certificate, host: String, ips: List<Inet4Address>): Boolean {
        val names = leaf.subjectAlternativeNames?.mapNotNull { it.getOrNull(1) as? String }.orEmpty()
        return names.any { it.equals(host, ignoreCase = true) } && ips.all { it.hostAddress in names }
    }

    private fun expiresSoon(c: X509Certificate) = c.notAfter.time - System.currentTimeMillis() < RENEW_BEFORE_MS

    private fun signedBy(c: X509Certificate, ca: X509Certificate) = try { c.verify(ca.publicKey); true } catch (_: Exception) { false }

    private fun parse(der: ByteArray) =
        CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(der)) as X509Certificate

    private fun writeKey(ctx: Context, name: String, key: PrivateKey) =
        atomicWrite(File(dir(ctx), name), Crypto.encrypt(KeyStoreKey.get(ctx), key.encoded))

    private fun readKey(ctx: Context, name: String): PrivateKey {
        val plain = Crypto.decrypt(KeyStoreKey.get(ctx), File(dir(ctx), name).readBytes())
        return KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(plain))
    }

    /** The leaf key with its public half, rebuilt from the private key (RSA CRT keys carry the exponent). */
    private fun readKeyPair(ctx: Context, name: String): KeyPair? = try {
        if (!File(dir(ctx), name).exists()) null else {
            val priv = readKey(ctx, name) as java.security.interfaces.RSAPrivateCrtKey
            val pub = KeyFactory.getInstance("RSA")
                .generatePublic(java.security.spec.RSAPublicKeySpec(priv.modulus, priv.publicExponent))
            KeyPair(pub, priv)
        }
    } catch (_: Exception) {
        null
    }

    private fun atomicWrite(f: File, bytes: ByteArray) {
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.writeBytes(bytes)
        check(tmp.renameTo(f)) { "could not write ${f.name}" }
    }
}

/**
 * Builds X.509 certificates by hand (Android has no public API for it).
 * Plain JVM code, so it is unit-tested and checked with OpenSSL.
 *
 * What iOS requires of a server certificate (iOS 13+): RSA 2048+, SHA-256,
 * the host names in Subject Alternative Name, Extended Key Usage serverAuth,
 * and at most 825 days of validity.
 */
object CertMaker {
    private const val DAY = 24L * 3600 * 1000
    private const val LEAF_DAYS = 800L
    private const val CA_DAYS = 20L * 365

    private const val OID_SHA256_RSA = "1.2.840.113549.1.1.11"
    private const val OID_CN = "2.5.4.3"
    private const val OID_O = "2.5.4.10"
    private const val OID_BASIC = "2.5.29.19"
    private const val OID_KEY_USAGE = "2.5.29.15"
    private const val OID_EXT_KEY_USAGE = "2.5.29.37"
    private const val OID_SAN = "2.5.29.17"
    private const val OID_SKI = "2.5.29.14"
    private const val OID_AKI = "2.5.29.35"
    private const val OID_NAME_CONSTRAINTS = "2.5.29.30"
    private const val OID_SERVER_AUTH = "1.3.6.1.5.5.7.3.1"

    /** Private IPv4 ranges the CA may issue for: address + mask. */
    private val PRIVATE_RANGES = listOf(
        byteArrayOf(10, 0, 0, 0) to byteArrayOf(-1, 0, 0, 0),
        byteArrayOf(172.toByte(), 16, 0, 0) to byteArrayOf(-1, 0xF0.toByte(), 0, 0),
        byteArrayOf(192.toByte(), 168.toByte(), 0, 0) to byteArrayOf(-1, -1, 0, 0),
        byteArrayOf(169.toByte(), 254.toByte(), 0, 0) to byteArrayOf(-1, -1, 0, 0),
    )

    fun newKeyPair(): KeyPair {
        seedOldAndroidRandom()
        return KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
    }

    /**
     * Android 4.1–4.3 can start OpenSSL's random generator badly seeded (the
     * 2013 "PRNG fixes" issue), and RSA key generation uses it. Mix in bytes
     * from /dev/urandom first, as Google's published fix does. Newer Android
     * (and the JVM in unit tests) needs nothing.
     */
    private fun seedOldAndroidRandom() {
        if (android.os.Build.VERSION.SDK_INT !in 16..18) return
        try {
            val c = Class.forName("org.apache.harmony.xnet.provider.jsse.NativeCrypto")
            c.getMethod("RAND_seed", ByteArray::class.java).invoke(null, Rand.bytes(1024))
            c.getMethod("RAND_load_file", String::class.java, Long::class.javaPrimitiveType)
                .invoke(null, "/dev/urandom", 1024L)
        } catch (_: Throwable) { }
    }

    fun isPrivate(ip: Inet4Address): Boolean {
        val a = ip.address
        return PRIVATE_RANGES.any { (net, mask) -> (0..3).all { (a[it].toInt() and mask[it].toInt()) == net[it].toInt() } }
    }

    fun caCert(kp: KeyPair, commonName: String, now: Long): ByteArray {
        val name = name(commonName)
        val keyId = keyId(kp.public)
        val subtrees = ArrayList<ByteArray>()
        subtrees += Der.seq(Der.implicit(2, "local".toByteArray(Charsets.US_ASCII)))
        PRIVATE_RANGES.forEach { (net, mask) -> subtrees += Der.seq(Der.implicit(7, net + mask)) }
        val extensions = listOf(
            ext(OID_BASIC, true, Der.seq(Der.bool(true), Der.int(0))),
            ext(OID_KEY_USAGE, true, Der.bits(byteArrayOf(0x06), 1)), // keyCertSign, cRLSign
            ext(OID_SKI, false, Der.octets(keyId)),
            ext(OID_NAME_CONSTRAINTS, true, Der.seq(Der.tlv(0xA0, Der.concat(subtrees)))),
        )
        return sign(kp.private, tbs(name, name, now - DAY, now + CA_DAYS * DAY, kp.public, extensions))
    }

    fun leafCert(
        caKey: PrivateKey, caPublic: PublicKey, caName: ByteArray, leafPublic: PublicKey,
        dnsNames: List<String>, ips: List<Inet4Address>, now: Long
    ): ByteArray {
        val san = dnsNames.map { Der.implicit(2, it.toByteArray(Charsets.US_ASCII)) } +
            ips.map { Der.implicit(7, it.address) }
        val extensions = listOf(
            ext(OID_BASIC, true, Der.seq()),
            ext(OID_KEY_USAGE, true, Der.bits(byteArrayOf(0xA0.toByte()), 5)), // digitalSignature, keyEncipherment
            ext(OID_EXT_KEY_USAGE, false, Der.seq(Der.oid(OID_SERVER_AUTH))),
            ext(OID_SAN, false, Der.seq(*san.toTypedArray())),
            ext(OID_SKI, false, Der.octets(keyId(leafPublic))),
            ext(OID_AKI, false, Der.seq(Der.implicit(0, keyId(caPublic)))),
        )
        val subject = name(dnsNames.firstOrNull() ?: "SmsMail")
        return sign(caKey, tbs(caName, subject, now - DAY, now + LEAF_DAYS * DAY, leafPublic, extensions))
    }

    fun serverContext(key: PrivateKey, leaf: X509Certificate, ca: X509Certificate): SSLContext {
        val pw = "smsmail".toCharArray() // in-memory only
        val ks = KeyStore.getInstance("PKCS12").apply { load(null, null) }
        ks.setKeyEntry("tls", key, pw, arrayOf(leaf, ca))
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(ks, pw) }
        return SSLContext.getInstance("TLS").apply { init(kmf.keyManagers, null, null) }
    }

    fun pem(der: ByteArray): String {
        @OptIn(kotlin.io.encoding.ExperimentalEncodingApi::class)
        val b64 = kotlin.io.encoding.Base64.Default.encode(der)
        return "-----BEGIN CERTIFICATE-----\n" + b64.chunked(64).joinToString("\n") + "\n-----END CERTIFICATE-----\n"
    }

    private fun name(cn: String) = Der.seq(
        Der.set(Der.seq(Der.oid(OID_O), Der.utf8("SmsMail"))),
        Der.set(Der.seq(Der.oid(OID_CN), Der.utf8(cn))),
    )

    private fun keyId(pub: PublicKey) = MessageDigest.getInstance("SHA-1").digest(pub.encoded)

    private fun ext(oid: String, critical: Boolean, value: ByteArray) =
        if (critical) Der.seq(Der.oid(oid), Der.bool(true), Der.octets(value))
        else Der.seq(Der.oid(oid), Der.octets(value))

    private val sigAlg = Der.seq(Der.oid(OID_SHA256_RSA), Der.nul())

    private fun tbs(issuer: ByteArray, subject: ByteArray, from: Long, to: Long, pub: PublicKey, exts: List<ByteArray>) =
        Der.seq(
            Der.explicit(0, Der.int(2)), // version 3
            Der.int(BigInteger(1, Rand.bytes(16))),
            sigAlg,
            issuer,
            Der.seq(Der.time(from), Der.time(to)),
            subject,
            pub.encoded, // SubjectPublicKeyInfo
            Der.explicit(3, Der.seq(*exts.toTypedArray())),
        )

    private fun sign(key: PrivateKey, tbs: ByteArray): ByteArray {
        val sig = Signature.getInstance("SHA256withRSA").apply { initSign(key); update(tbs) }.sign()
        return Der.seq(tbs, sigAlg, Der.bits(sig))
    }
}

/** The few DER (ASN.1) encodings a certificate needs. */
object Der {
    fun tlv(tag: Int, content: ByteArray): ByteArray {
        val n = content.size
        val len = when {
            n < 0x80 -> byteArrayOf(n.toByte())
            n < 0x100 -> byteArrayOf(0x81.toByte(), n.toByte())
            n < 0x10000 -> byteArrayOf(0x82.toByte(), (n shr 8).toByte(), n.toByte())
            else -> byteArrayOf(0x83.toByte(), (n shr 16).toByte(), (n shr 8).toByte(), n.toByte())
        }
        return byteArrayOf(tag.toByte()) + len + content
    }

    fun concat(parts: List<ByteArray>): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        parts.forEach { out.write(it) }
        return out.toByteArray()
    }

    fun seq(vararg parts: ByteArray) = tlv(0x30, concat(parts.toList()))
    fun set(vararg parts: ByteArray) = tlv(0x31, concat(parts.toList()))
    fun int(v: Long) = tlv(0x02, BigInteger.valueOf(v).toByteArray())
    fun int(v: BigInteger) = tlv(0x02, v.toByteArray())
    fun bool(v: Boolean) = tlv(0x01, byteArrayOf(if (v) 0xFF.toByte() else 0))
    fun nul() = byteArrayOf(0x05, 0x00)
    fun octets(b: ByteArray) = tlv(0x04, b)
    fun bits(b: ByteArray, unusedBits: Int = 0) = tlv(0x03, byteArrayOf(unusedBits.toByte()) + b)
    fun utf8(s: String) = tlv(0x0C, s.toByteArray(Charsets.UTF_8))
    /** [n] EXPLICIT: wraps an encoded value. */
    fun explicit(n: Int, content: ByteArray) = tlv(0xA0 or n, content)
    /** [n] IMPLICIT primitive: replaces the tag of a string-like value. */
    fun implicit(n: Int, content: ByteArray) = tlv(0x80 or n, content)

    fun oid(dotted: String): ByteArray {
        val arcs = dotted.split('.').map { it.toLong() }
        val out = java.io.ByteArrayOutputStream()
        out.write((arcs[0] * 40 + arcs[1]).toInt())
        for (arc in arcs.drop(2)) {
            var v = arc
            val stack = ArrayList<Int>()
            stack += (v and 0x7F).toInt()
            v = v shr 7
            while (v > 0) { stack += ((v and 0x7F) or 0x80).toInt(); v = v shr 7 }
            stack.reversed().forEach { out.write(it) }
        }
        return tlv(0x06, out.toByteArray())
    }

    /** UTCTime before 2050, GeneralizedTime after, as RFC 5280 requires. */
    fun time(millis: Long): ByteArray {
        val utc = TimeZone.getTimeZone("UTC")
        val year = java.util.Calendar.getInstance(utc).apply { timeInMillis = millis }.get(java.util.Calendar.YEAR)
        val (tag, pattern) = if (year < 2050) 0x17 to "yyMMddHHmmss'Z'" else 0x18 to "yyyyMMddHHmmss'Z'"
        val f = SimpleDateFormat(pattern, Locale.US).apply { timeZone = utc }
        return tlv(tag, f.format(Date(millis)).toByteArray(Charsets.US_ASCII))
    }
}
