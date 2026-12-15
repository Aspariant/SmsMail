package app.smsmail

import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody
import org.json.JSONObject
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.security.KeyFactory
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.util.concurrent.TimeUnit
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * The Bark iPhone app's push protocol (github.com/Finb/Bark, MIT licence),
 * spoken directly, so SmsMail is the iPhone's Bark server.
 *
 * Bark's own server (github.com/Finb/bark-server, MIT) is open source and
 * publishes the app's Apple push key, so anyone can run one. SmsMail does the
 * same job: the Bark app registers its device token here (see LanServer), and
 * SmsMail sends each notification straight to Apple's push service (APNs),
 * which wakes the iPhone even when it is locked or on another network.
 *
 * Everything shown in a notification is end-to-end encrypted with AES-256-GCM
 * under a key only SmsMail and the Bark app know, so Apple (and Bark's relay,
 * on old Android) only ever see ciphertext.
 *
 * This file has no Android dependencies, so it runs in plain JVM unit tests.
 */
object Bark {
    const val APP_STORE = "https://apps.apple.com/app/id1403753865"

    private const val TOPIC = "me.fin.bark"
    private const val WATCH_TOPIC = "me.fin.bark.watch"
    private const val KEY_ID = "LH4T9V5U4R"
    private const val TEAM_ID = "5U8LBRXG3A"

    /**
     * Bark's APNs signing key (P-256, PKCS#8), exactly as published in
     * bark-server's apns/apns_certs.go. If Bark's developer ever replaces it,
     * Apple answers 403 and SmsMail falls back to the Shortcut until updated.
     */
    private const val APNS_KEY =
        "MIGTAgEAMBMGByqGSM49AgEGCCqGSM49AwEHBHkwdwIBAQQg4vtC3g5L5HgKGJ2+T1eA0tOivREvEAY2g+juRXJkYL2gCgYIKoZI" +
        "zj0DAQehRANCAASmOs3JkSyoGEWZsUGxFs/4pw1rIlSV2IC19M8u3G5kq36upOwyFWj9Gi3Ejc9d3sC7+SHRqXrEAJow8/7tRpV+"

    const val APNS_HOST = "https://api.push.apple.com"
    /** Bark's public server; only used on Android 4.x, which can't speak HTTP/2 to Apple. */
    const val RELAY_HOST = "https://api.day.app"

    /** Apple refuses payloads over 4 KB. */
    private const val MAX_PAYLOAD = 4096
    /** Bark's "category" with its Copy action, as Bark's own server sends it. */
    private const val CATEGORY = "myNotificationCategory"
    /** Bark's server default; the Bark app then plays the sound chosen in its settings. */
    private const val DEFAULT_SOUND = "1107"
    /** Shown only if the Bark app can't run its decryption step at all. */
    private const val PLACEHOLDER = "New notification from SmsMail"

    // ---- encryption (Bark: "Push Encryption", AES256 + GCM) ----

    const val KEY_LENGTH = 32
    private const val IV_LENGTH = 12
    private const val ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZabcdefghjkmnpqrstuvwxyz23456789"

    /** A new encryption key to paste into Bark: 32 letters and digits (Bark uses the characters as the AES-256 key). */
    fun newKey(): String = (1..KEY_LENGTH).map { ALPHABET[Rand.index(ALPHABET.length)] }.joinToString("")

    class Sealed(val ciphertext: String, val iv: String)

    /**
     * Encrypts Bark's parameters (title, body, call, level, …) the way the Bark
     * app decrypts them: AES-256-GCM, the key's and IV's characters as bytes,
     * base64(ciphertext + 16-byte tag). A fresh IV per push, sent alongside.
     */
    @OptIn(ExperimentalEncodingApi::class)
    fun seal(key: String, fields: JSONObject): Sealed {
        require(key.length == KEY_LENGTH) { "Bark key must be $KEY_LENGTH characters" }
        val iv = (1..IV_LENGTH).map { ALPHABET[Rand.index(ALPHABET.length)] }.joinToString("")
        val sealed = Crypto.gcmEncrypt(
            SecretKeySpec(key.toByteArray(Charsets.US_ASCII), "AES"),
            iv.toByteArray(Charsets.US_ASCII),
            fields.toString().toByteArray(Charsets.UTF_8),
        )
        return Sealed(Base64.Default.encode(sealed), iv)
    }

    /** The inverse of [seal], for tests. */
    @OptIn(ExperimentalEncodingApi::class)
    fun open(key: String, sealed: Sealed): JSONObject = JSONObject(String(
        Crypto.gcmDecrypt(
            SecretKeySpec(key.toByteArray(Charsets.US_ASCII), "AES"),
            sealed.iv.toByteArray(Charsets.US_ASCII),
            Base64.Default.decode(sealed.ciphertext),
        ), Charsets.UTF_8,
    ))

    // ---- APNs payloads, as bark-server builds them ----

    /** A visible notification whose content is all inside [sealed]. */
    fun alertPayload(sealed: Sealed, id: String?): JSONObject {
        val aps = JSONObject()
            .put("alert", JSONObject().put("body", PLACEHOLDER))
            .put("sound", DEFAULT_SOUND)
            .put("category", CATEGORY)
            .put("mutable-content", 1)
        return JSONObject().put("aps", aps)
            .put("ciphertext", sealed.ciphertext)
            .put("iv", sealed.iv)
            .apply { if (id != null) put("id", id) }
    }

    /** Silent push asking Bark to remove notification [id] (for a call that was answered). */
    fun deletePayload(id: String): JSONObject = JSONObject()
        .put("aps", JSONObject().put("mutable-content", 1).put("content-available", 1))
        .put("delete", "1")
        .put("id", id)

    /**
     * Seals [fields] and checks the result fits Apple's limit. Long texts are
     * shortened (their "body"), keeping the end marker, until they fit.
     */
    fun sealToFit(key: String, fields: JSONObject, id: String?): JSONObject {
        var f = fields
        while (true) {
            val payload = alertPayload(seal(key, f), id)
            val size = payload.toString().toByteArray(Charsets.UTF_8).size
            val body = f.optString("body")
            if (size <= MAX_PAYLOAD || body.length < 40) return payload
            // Shrink the text in proportion, with some room for the marker and base64 rounding.
            val keep = (body.length.toLong() * (MAX_PAYLOAD - 300) / size).toInt().coerceIn(20, body.length - 20)
            f = JSONObject(f.toString()).put("body", body.take(keep).trimEnd() + " … (shortened)")
        }
    }

    // ---- Apple's provider token (JWT, ES256) ----

    private val privateKey: PrivateKey by lazy { loadKey(APNS_KEY) }

    @OptIn(ExperimentalEncodingApi::class)
    fun loadKey(pkcs8Base64: String): PrivateKey =
        KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(Base64.Default.decode(pkcs8Base64)))

    @OptIn(ExperimentalEncodingApi::class)
    private fun b64url(b: ByteArray) = Base64.UrlSafe.encode(b).trimEnd('=')

    /** {"alg":"ES256","kid":…}.{"iss":team,"iat":now}.signature, as APNs wants it. */
    fun jwt(nowSeconds: Long, key: PrivateKey = privateKey, keyId: String = KEY_ID, teamId: String = TEAM_ID): String {
        val header = b64url(JSONObject().put("alg", "ES256").put("kid", keyId).toString().toByteArray())
        val claims = b64url(JSONObject().put("iss", teamId).put("iat", nowSeconds).toString().toByteArray())
        val signer = Signature.getInstance("SHA256withECDSA")
        signer.initSign(key)
        signer.update("$header.$claims".toByteArray(Charsets.US_ASCII))
        return "$header.$claims.${b64url(derToJose(signer.sign()))}"
    }

    /** Java signs ECDSA as DER SEQUENCE{r, s}; JWT wants r and s as two 32-byte numbers. */
    fun derToJose(der: ByteArray, size: Int = 32): ByteArray {
        var i = 0
        require(der[i++].toInt() == 0x30) { "not a DER sequence" }
        if (der[i].toInt() and 0x80 != 0) i += 1 + (der[i].toInt() and 0x7F) else i++ // sequence length
        val out = ByteArray(size * 2)
        for (part in 0..1) {
            require(der[i++].toInt() == 0x02) { "not a DER integer" }
            val len = der[i++].toInt() and 0xFF
            var start = i
            var n = len
            while (n > size && der[start].toInt() == 0) { start++; n-- } // sign padding
            require(n <= size) { "integer too long" }
            System.arraycopy(der, start, out, part * size + (size - n), n)
            i += len
        }
        return out
    }

    /** Apple asks providers to reuse a token for 20 to 60 minutes. */
    private class CachedJwt(val token: String, val at: Long)
    @Volatile private var cached: CachedJwt? = null

    private fun currentJwt(): String {
        val now = System.currentTimeMillis()
        cached?.let { if (now - it.at < 40 * 60_000L) return it.token }
        return jwt(now / 1000).also { cached = CachedJwt(it, now) }
    }

    /** Forget the token, after Apple calls it expired. */
    fun dropJwt() { cached = null }

    // ---- sending ----

    /**
     * What Apple (or the relay) said. [status] 200 is success; 0 means no
     * connection was made (no internet, timeout, failed TLS handshake).
     */
    class Result(val status: Int, val reason: String?) {
        val ok get() = status == 200
        /** The iPhone uninstalled Bark or the token is wrong: forget this device. */
        val badDevice get() = status == 410 ||
            (status == 400 && reason in setOf("BadDeviceToken", "DeviceTokenNotForTopic", "Unregistered"))
        /** Apple refused Bark's key. */
        val badKey get() = status == 403 && reason != "ExpiredProviderToken"
        /** Worth trying again later. */
        val transient get() = status == 0 || status == 429 || status >= 500 || reason == "ExpiredProviderToken"
        /** The connection failed at the TLS handshake, which points to TLS support, not to the network. */
        val tls get() = status == 0 && reason?.startsWith("SSL") == true
        override fun toString() = if (ok) "OK" else "${if (status == 0) "no connection" else "HTTP $status"}${reason?.let { ": $it" } ?: ""}"
    }

    /** "SSLHandshakeException: Handshake failed (cause: …)", short enough for a status line. */
    fun describe(e: Throwable): String {
        val root = generateSequence(e) { it.cause?.takeIf { c -> c !== it } }.last()
        val msg = e.message?.take(120)
        val cause = if (root !== e) root.message?.take(120)?.let { " (${root.javaClass.simpleName}: $it)" } else null
        return e.javaClass.simpleName + (msg?.let { ": $it" } ?: "") + (cause ?: "")
    }

    enum class PushType(val header: String) { ALERT("alert"), BACKGROUND("background") }

    private val JSON_TYPE = MediaType.parse("application/json; charset=utf-8")

    /**
     * Builds an HTTP client that trusts [trust] (system plus SmsMail's bundled
     * roots). [provider]: the TLS implementation to use (Conscrypt on Android 4.x).
     */
    fun client(trust: X509TrustManager?, tls12Only: Boolean = false, provider: java.security.Provider? = null): OkHttpClient {
        val b = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
        if (trust != null) {
            val ctx = if (provider != null) SSLContext.getInstance("TLS", provider) else SSLContext.getInstance("TLS")
            ctx.init(null, arrayOf(trust), null)
            // Android 4.1–4.4 has TLS 1.2 but leaves it switched off.
            val sf = if (tls12Only) Tls12SocketFactory(ctx.socketFactory) else ctx.socketFactory
            b.sslSocketFactory(sf, trust)
        }
        return b.build()
    }

    /**
     * One push straight to Apple. Needs HTTP/2, which Android has from 5.0:
     * if the connection falls back to HTTP/1.1 the result is status -1 and the
     * caller should use [relay] instead.
     */
    fun sendApns(
        http: OkHttpClient, token: String, watch: Boolean, payload: JSONObject, type: PushType,
        collapseId: String?, expiresAtSeconds: Long, host: String = APNS_HOST,
    ): Result {
        val req = Request.Builder()
            .url("$host/3/device/$token")
            .header("authorization", "bearer ${currentJwt()}")
            .header("apns-topic", if (watch) WATCH_TOPIC else TOPIC)
            .header("apns-push-type", type.header)
            // Apple: background pushes must use priority 5.
            .header("apns-priority", if (type == PushType.BACKGROUND) "5" else "10")
            .header("apns-expiration", expiresAtSeconds.toString())
            .apply { if (collapseId != null) header("apns-collapse-id", collapseId) }
            .post(RequestBody.create(JSON_TYPE, payload.toString()))
            .build()
        return try {
            http.newCall(req).execute().use { resp ->
                if (resp.protocol() != Protocol.HTTP_2) return Result(-1, "NoHttp2")
                val reason = if (resp.code() == 200) null else try {
                    JSONObject(resp.body()?.string() ?: "").optString("reason").ifEmpty { null }
                } catch (_: Exception) { null }
                if (reason == "ExpiredProviderToken") dropJwt()
                Result(resp.code(), reason)
            }
        } catch (e: IOException) {
            Result(0, describe(e))
        }
    }

    /**
     * Android 4.x: no HTTP/2, so the encrypted push goes through Bark's public
     * server, which forwards it to Apple. It sees only the device token and
     * ciphertext. Registers [token] there first if [relayKey] is null.
     * Returns the result and the relay key to remember.
     */
    fun relay(
        http: OkHttpClient, token: String, watch: Boolean, relayKey: String?, params: JSONObject,
        host: String = RELAY_HOST,
    ): Pair<Result, String?> {
        val key = relayKey ?: run {
            val reg = Request.Builder()
                .url("$host/register?devicetoken=$token&device_type=${if (watch) "watchos" else "ios"}")
                .get().build()
            try {
                http.newCall(reg).execute().use { resp ->
                    val j = try { JSONObject(resp.body()?.string() ?: "") } catch (_: Exception) { JSONObject() }
                    j.optJSONObject("data")?.optString("key")?.ifEmpty { null }
                        ?: return Result(if (resp.code() == 200) 500 else resp.code(), "relay register: ${j.optString("message")}") to null
                }
            } catch (e: IOException) {
                return Result(0, describe(e)) to null
            }
        }
        val body = JSONObject(params.toString()).put("device_key", key)
        val req = Request.Builder().url("$host/push").post(RequestBody.create(JSON_TYPE, body.toString())).build()
        return try {
            http.newCall(req).execute().use { resp ->
                val j = try { JSONObject(resp.body()?.string() ?: "") } catch (_: Exception) { JSONObject() }
                val code = j.optInt("code", resp.code())
                val msg = j.optString("message")
                when {
                    code == 200 -> Result(200, null) to key
                    // bark-server: "push failed: BadDeviceToken" / "failed to get device token".
                    "BadDeviceToken" in msg || "Unregistered" in msg -> Result(410, "Unregistered") to null
                    "device token" in msg -> Result(503, "relay lost the registration") to null
                    else -> Result(code, msg.ifEmpty { null }) to key
                }
            }
        } catch (e: IOException) {
            Result(0, describe(e)) to key
        }
    }

    /** Turns TLS 1.2 (and 1.3 where known) on for every socket; Android 4.1–4.4 leaves 1.2 off. */
    private class Tls12SocketFactory(private val d: SSLSocketFactory) : SSLSocketFactory() {
        override fun getDefaultCipherSuites(): Array<String> = d.defaultCipherSuites
        override fun getSupportedCipherSuites(): Array<String> = d.supportedCipherSuites
        private fun on(s: Socket): Socket {
            if (s is SSLSocket) {
                val want = listOf("TLSv1.2", "TLSv1.3").filter { it in s.supportedProtocols }
                if (want.isNotEmpty()) s.enabledProtocols = want.toTypedArray()
            }
            return s
        }
        override fun createSocket(s: Socket, host: String, port: Int, autoClose: Boolean) = on(d.createSocket(s, host, port, autoClose))
        override fun createSocket(host: String, port: Int) = on(d.createSocket(host, port))
        override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int) =
            on(d.createSocket(host, port, localHost, localPort))
        override fun createSocket(host: InetAddress, port: Int) = on(d.createSocket(host, port))
        override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int) =
            on(d.createSocket(address, port, localAddress, localPort))
    }

    // ---- verification codes ----

    private val CODE_WORDS = Regex(
        "code|otp|passcode|password|pin\\b|verif|one[- ]time|security|login|sign[- ]in|" +
            "رمز|كود|الرمز|التحقق|كلمة المرور|تفعيل",
        RegexOption.IGNORE_CASE,
    )
    // Not part of a longer number, amount, date or time ("G-482913" still counts).
    private val CODE = Regex("(?<![\\d.,:/])(\\d{4,8}|\\d{3}[- ]\\d{3})(?![\\d.,:/-]?\\d)")

    /**
     * The verification code in an SMS, e.g. "Your code is 482913" → "482913".
     * Only when the text talks about a code, so prices and dates are left alone.
     */
    fun findCode(text: String): String? {
        // Arabic-Indic and Persian digits to ASCII.
        val t = text.map { c ->
            when (c) {
                in '٠'..'٩' -> '0' + (c - '٠')
                in '۰'..'۹' -> '0' + (c - '۰')
                else -> c
            }
        }.joinToString("")
        if (!CODE_WORDS.containsMatchIn(t)) return null
        return CODE.find(t)?.value?.replace(Regex("[- ]"), "")
    }
}
