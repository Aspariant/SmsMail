package app.smsmail

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

@OptIn(ExperimentalEncodingApi::class)
class BarkTest {

    private fun ecKeys() = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()

    @Test
    fun derSignatureBecomesRawRS() {
        val kp = ecKeys()
        // Many signatures, so r or s with a leading zero byte (shorter DER integer) and
        // with a sign-padding byte (longer DER integer) both come up.
        repeat(200) { i ->
            val data = "message $i".toByteArray()
            val der = Signature.getInstance("SHA256withECDSA").run { initSign(kp.private); update(data); sign() }
            val raw = Bark.derToJose(der)
            assertEquals(64, raw.size)
            val ok = Signature.getInstance("SHA256withECDSAinP1363Format").run {
                initVerify(kp.public); update(data); verify(raw)
            }
            assertTrue("signature $i", ok)
        }
    }

    @Test
    fun jwtHasApnsShapeAndVerifies() {
        val kp = ecKeys()
        val token = Bark.jwt(1_700_000_000L, kp.private, keyId = "KEY123", teamId = "TEAM42")
        val parts = token.split('.')
        assertEquals(3, parts.size)
        val header = JSONObject(String(Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT_OPTIONAL).decode(parts[0])))
        val claims = JSONObject(String(Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT_OPTIONAL).decode(parts[1])))
        assertEquals("ES256", header.getString("alg"))
        assertEquals("KEY123", header.getString("kid"))
        assertEquals("TEAM42", claims.getString("iss"))
        assertEquals(1_700_000_000L, claims.getLong("iat"))
        assertFalse(token.contains('=') || token.contains('+') || token.contains('/'))
        val sig = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT_OPTIONAL).decode(parts[2])
        val ok = Signature.getInstance("SHA256withECDSAinP1363Format").run {
            initVerify(kp.public); update("${parts[0]}.${parts[1]}".toByteArray()); verify(sig)
        }
        assertTrue(ok)
    }

    @Test
    fun embeddedBarkKeyLoads() {
        // Signs with the key published by bark-server; fails if the constant is damaged.
        val token = Bark.jwt(1_700_000_000L)
        assertEquals(3, token.split('.').size)
    }

    @Test
    fun sealMatchesBarksAesGcmFormat() {
        val key = Bark.newKey()
        assertEquals(32, key.length)
        val fields = JSONObject().put("title", "أحمد").put("body", "Hello").put("call", "1")
        val sealed = Bark.seal(key, fields)
        assertEquals(12, sealed.iv.length)
        // Bark (CryptoSwift GCM, .combined): the key's and IV's characters as bytes,
        // base64 of ciphertext followed by the 16-byte tag.
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key.toByteArray(), "AES"), GCMParameterSpec(128, sealed.iv.toByteArray()))
        val plain = JSONObject(String(c.doFinal(Base64.Default.decode(sealed.ciphertext)), Charsets.UTF_8))
        assertEquals("أحمد", plain.getString("title"))
        assertEquals("1", plain.getString("call"))
        assertEquals(fields.toString(), Bark.open(key, sealed).toString())
        // A fresh IV every time.
        assertFalse(sealed.iv == Bark.seal(key, fields).iv)
    }

    @Test
    fun longTextsAreShortenedToFitApple() {
        val key = Bark.newKey()
        val long = "نص طويل جدا ".repeat(600) // ~7 KB of UTF-8
        val payload = Bark.sealToFit(key, JSONObject().put("title", "Bank").put("body", long), "abc")
        assertTrue(payload.toString().toByteArray().size <= 4096)
        val body = Bark.open(key, Bark.Sealed(payload.getString("ciphertext"), payload.getString("iv"))).getString("body")
        assertTrue(body.endsWith("(shortened)"))
        assertTrue(body.length > 500)

        val short = Bark.sealToFit(key, JSONObject().put("body", "hi"), null)
        assertEquals("hi", Bark.open(key, Bark.Sealed(short.getString("ciphertext"), short.getString("iv"))).getString("body"))
        assertEquals(1, short.getJSONObject("aps").getInt("mutable-content"))
    }

    @Test
    fun deletePayloadIsSilent() {
        val p = Bark.deletePayload("ring1")
        assertEquals(1, p.getJSONObject("aps").getInt("content-available"))
        assertFalse(p.getJSONObject("aps").has("alert"))
        assertEquals("1", p.getString("delete"))
        assertEquals("ring1", p.getString("id"))
    }

    @Test
    fun findsVerificationCodes() {
        assertEquals("482913", Bark.findCode("Your verification code is 482913. Don't share it."))
        assertEquals("482913", Bark.findCode("G-482913 is your Google verification code."))
        assertEquals("123456", Bark.findCode("Your login code: 123-456"))
        assertEquals("4829", Bark.findCode("رمز التحقق: ٤٨٢٩"))
        assertEquals("739104", Bark.findCode("كود التفعيل 739104"))
        assertNull(Bark.findCode("You paid 1,500.00 SAR on 12/05/2024 at 14:30"))
        assertNull(Bark.findCode("Meeting moved to 2024"))
        assertNull(Bark.findCode("Your code expires on 12/05/2024"))
    }

    @Test
    fun appleAnswersAreClassified() {
        assertTrue(Bark.Result(200, null).ok)
        assertTrue(Bark.Result(410, "Unregistered").badDevice)
        assertTrue(Bark.Result(400, "BadDeviceToken").badDevice)
        assertFalse(Bark.Result(400, "BadCollapseId").badDevice)
        assertTrue(Bark.Result(403, "InvalidProviderToken").badKey)
        assertFalse(Bark.Result(403, "ExpiredProviderToken").badKey)
        assertTrue(Bark.Result(403, "ExpiredProviderToken").transient)
        assertTrue(Bark.Result(0, "SocketTimeoutException").transient)
        assertTrue(Bark.Result(503, null).transient)
    }

    /**
     * Live check against Apple: -Dsmsmail.liveApns=1. Sends to a made-up device
     * token, so nothing is delivered; Apple answering "BadDeviceToken" (not 403)
     * proves HTTP/2 works and accepts the signed token.
     */
    @Test
    fun liveApnsAcceptsOurToken() {
        System.getProperty("smsmail.liveApns") ?: return
        val http = Bark.client(null)
        val fake = "0".repeat(64)
        val r = Bark.sendApns(http, fake, false, Bark.alertPayload(Bark.seal(Bark.newKey(), JSONObject().put("body", "x")), null),
            Bark.PushType.ALERT, null, System.currentTimeMillis() / 1000 + 60)
        println("APNs answered: $r")
        assertEquals(400, r.status)
        assertEquals("BadDeviceToken", r.reason)
    }
}

/** The requests SmsMail sends, checked against a local HTTP/2 server standing in for Apple. */
class BarkWireTest {
    private val cert = okhttp3.tls.HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
    private val server = okhttp3.mockwebserver.MockWebServer().apply {
        useHttps(okhttp3.tls.HandshakeCertificates.Builder().heldCertificate(cert).build().sslSocketFactory(), false)
    }
    private val http = Bark.client(okhttp3.tls.HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate()).build().trustManager())
    private val token = "ab".repeat(32)

    private fun host() = "https://localhost:${server.port}"

    @org.junit.After fun stop() = server.shutdown()

    @Test
    fun alertPushHasApnsHeaders() {
        server.setProtocols(listOf(okhttp3.Protocol.HTTP_2, okhttp3.Protocol.HTTP_1_1))
        server.enqueue(okhttp3.mockwebserver.MockResponse().setResponseCode(200))
        server.start()
        val key = Bark.newKey()
        val payload = Bark.sealToFit(key, JSONObject().put("title", "Ahmed").put("body", "Hi"), "c1")
        val r = Bark.sendApns(http, token, false, payload, Bark.PushType.ALERT, "c1", 1234, host())
        assertTrue(r.toString(), r.ok)
        val req = server.takeRequest()
        assertEquals("/3/device/$token", req.path)
        assertEquals("POST", req.method)
        assertEquals("me.fin.bark", req.getHeader("apns-topic"))
        assertEquals("alert", req.getHeader("apns-push-type"))
        assertEquals("10", req.getHeader("apns-priority"))
        assertEquals("c1", req.getHeader("apns-collapse-id"))
        assertEquals("1234", req.getHeader("apns-expiration"))
        assertTrue(req.getHeader("authorization")!!.startsWith("bearer ey"))
        val body = JSONObject(req.body.readUtf8())
        assertFalse("nothing readable outside the ciphertext", body.toString().contains("Ahmed"))
        assertEquals("Ahmed", Bark.open(key, Bark.Sealed(body.getString("ciphertext"), body.getString("iv"))).getString("title"))
    }

    @Test
    fun deleteIsABackgroundPush() {
        server.setProtocols(listOf(okhttp3.Protocol.HTTP_2, okhttp3.Protocol.HTTP_1_1))
        server.enqueue(okhttp3.mockwebserver.MockResponse().setResponseCode(200))
        server.start()
        assertTrue(Bark.sendApns(http, token, true, Bark.deletePayload("r1"), Bark.PushType.BACKGROUND, "r1", 1, host()).ok)
        val req = server.takeRequest()
        assertEquals("background", req.getHeader("apns-push-type"))
        assertEquals("5", req.getHeader("apns-priority"))
        assertEquals("me.fin.bark.watch", req.getHeader("apns-topic"))
    }

    @Test
    fun appleErrorsAreRead() {
        server.setProtocols(listOf(okhttp3.Protocol.HTTP_2, okhttp3.Protocol.HTTP_1_1))
        server.enqueue(okhttp3.mockwebserver.MockResponse().setResponseCode(410).setBody("{\"reason\":\"Unregistered\"}"))
        server.start()
        val r = Bark.sendApns(http, token, false, JSONObject(), Bark.PushType.ALERT, null, 1, host())
        assertTrue(r.badDevice)
        assertEquals("Unregistered", r.reason)
    }

    @Test
    fun http1OnlyMeansUseTheRelay() {
        server.setProtocols(listOf(okhttp3.Protocol.HTTP_1_1))
        server.enqueue(okhttp3.mockwebserver.MockResponse().setResponseCode(200))
        server.start()
        assertEquals(-1, Bark.sendApns(http, token, false, JSONObject(), Bark.PushType.ALERT, null, 1, host()).status)
    }

    @Test
    fun relayRegistersThenPushes() {
        server.enqueue(okhttp3.mockwebserver.MockResponse().setBody("{\"code\":200,\"data\":{\"key\":\"RK1\"}}"))
        server.enqueue(okhttp3.mockwebserver.MockResponse().setBody("{\"code\":200,\"message\":\"success\"}"))
        server.enqueue(okhttp3.mockwebserver.MockResponse().setBody("{\"code\":400,\"message\":\"push failed: BadDeviceToken\"}"))
        server.start()
        val (r, relayKey) = Bark.relay(http, token, false, null, JSONObject().put("ciphertext", "C").put("iv", "I"), host())
        assertTrue(r.ok)
        assertEquals("RK1", relayKey)
        val reg = server.takeRequest()
        assertEquals("/register?devicetoken=$token&device_type=ios", reg.path)
        val push = server.takeRequest()
        assertEquals("/push", push.path)
        val body = JSONObject(push.body.readUtf8())
        assertEquals("RK1", body.getString("device_key"))
        assertEquals("C", body.getString("ciphertext"))

        val (r2, key2) = Bark.relay(http, token, false, "RK1", JSONObject(), host())
        assertTrue(r2.badDevice)
        assertNull(key2)
    }
}

class BarkErrorTextTest {
    @Test
    fun tlsFailuresAreNamedAsSuch() {
        val e = javax.net.ssl.SSLHandshakeException("Handshake failed")
        e.initCause(java.io.IOException("no shared cipher"))
        val r = Bark.Result(0, Bark.describe(e))
        assertTrue(r.tls)
        assertTrue(r.transient)
        assertEquals("no connection: SSLHandshakeException: Handshake failed (IOException: no shared cipher)", r.toString())
        assertFalse(Bark.Result(0, Bark.describe(java.net.UnknownHostException("api.push.apple.com"))).tls)
    }
}
