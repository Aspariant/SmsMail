package app.smsmail

import android.content.Context
import org.json.JSONObject
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * A tiny HTTP server for the local network. The iPhone Shortcut long-polls it:
 * each request waits up to [DEFAULT_WAIT_S] seconds and returns as soon as a
 * message is queued, which makes it feel like a push.
 *
 * The iPhone can reach it as http://smsmail-xxxx.local:8765 (see MdnsResponder),
 * which keeps working when this phone's IP address changes, or by IP address.
 *
 * Endpoints (all except "/" need ?key=… or an X-Key header):
 *   GET /next        JSON: {"text":"title\nbody", …} for a message, {} if nothing
 *                    came in, {"stop":"yes"} if a newer copy of the Shortcut took over
 *   GET /next.txt    plain text "title\nbody", or an empty reply (for curl/scripts;
 *                    iOS Shortcuts treats an empty reply as "has a value")
 *   GET /ping        {"ok":true,"waiting":N}, for testing from a browser
 *   GET /setup       the setup page the QR code opens on the iPhone
 *   GET /ca.crt      the certificate the iPhone installs to trust the phone page
 *
 * And for the Bark app, which takes "http://…:8765/bark/<key>" as its server
 * address (the key is part of the address, as Bark can't send headers):
 *   GET /bark/<key>/register?devicetoken=…   Bark registers the iPhone for pushes
 *   GET /bark/<key>/ping                      Bark checks the server
 *   GET /bark/<key>/status                    for the setup page: is Bark set up?
 *   GET /bark/<key>/test                      sends a test notification
 *   GET /bark/<key>/<deviceKey>/[title/]body  a notification, like Bark's own server
 */
class LanServer(private val ctx: Context, private val port: Int) {

    companion object {
        private const val DEFAULT_WAIT_S = 25 // stays under the Shortcuts request timeout
        private const val MAX_WAIT_S = 50
    }

    @Volatile private var server: ServerSocket? = null
    private val pool = ThreadPoolExecutor(0, 16, 30, TimeUnit.SECONDS, SynchronousQueue())

    /** Throws (for example BindException when the port is taken) if it cannot listen. */
    fun start() {
        val s = ServerSocket()
        s.reuseAddress = true
        s.bind(InetSocketAddress(port), 32)
        server = s
        Thread({ acceptLoop(s) }, "smsmail-lan-accept").apply { isDaemon = true }.start()
    }

    fun stop() {
        try { server?.close() } catch (_: IOException) { }
        server = null
        pool.shutdownNow()
    }

    private fun acceptLoop(s: ServerSocket) {
        while (!s.isClosed) {
            val client = try { s.accept() } catch (_: IOException) { break }
            try {
                pool.execute { handle(client) }
            } catch (_: RejectedExecutionException) {
                try { client.close() } catch (_: IOException) { }
            }
        }
    }

    private fun handle(sock: Socket) {
        // No sock.use {}: Socket is only Closeable from Android 4.4.
        try {
            sock.soTimeout = 10_000
            val req = Http.read(sock.getInputStream()) ?: return
            route(sock, req)
        } catch (_: IOException) {
            // Client went away; nothing to do.
        } catch (e: Exception) {
            Store(ctx).fail("LAN server: ${e.javaClass.simpleName}")
        } finally {
            try { sock.close() } catch (_: IOException) { }
        }
    }

    private fun reply(sock: Socket, code: Int, type: String, body: String, headers: Map<String, String> = emptyMap()) =
        Http.reply(sock.getOutputStream(), code, type, body, headers)

    private fun route(sock: Socket, req: HttpRequest) {
        if (req.path == "/") {
            return reply(sock, 200, "text/plain", "SmsMail is running. Scan the QR code in the app's Settings to set up your iPhone.\n")
        }
        if (req.path.startsWith("/bark/")) return bark(sock, req)
        if (req.path !in setOf("/next", "/next.json", "/next.txt", "/ping", "/setup", "/ca.crt")) {
            return reply(sock, 404, "text/plain", "Not found\n")
        }
        val store = Store(ctx)
        if (!Http.keyMatches(req.key, store.lanKey())) {
            Thread.sleep(1000) // slows down guessing
            return reply(sock, 401, "text/plain", "Wrong or missing key. Copy the URL again from SmsMail.\n")
        }

        when (req.path) {
            // The setup page checks from the iPhone whether the .local name works: allow that cross-origin read.
            "/ping" -> reply(sock, 200, "application/json",
                JSONObject().put("ok", true).put("waiting", Queue.names(ctx).size).toString(),
                mapOf("Access-Control-Allow-Origin" to "*"))

            "/setup" -> {
                val base = Http.hostBase("http", req.headers["host"]) ?: Net.baseUrl()
                    ?: "http://<phone-ip>:${LanService.PORT}"
                val host = store.lanHost()
                val key = store.lanKey()
                val ipBase = Net.baseUrl() ?: base
                reply(sock, 200, "text/html", ShortcutGuide.html(
                    nameUrl = ShortcutGuide.shortcutUrl(Net.nameBaseUrl(host), key),
                    ipUrl = ShortcutGuide.shortcutUrl(ipBase, key),
                    pingUrl = Net.nameBaseUrl(host) + "/ping?key=" + key,
                    certUrl = "$base/ca.crt?key=$key",
                    phoneUrl = Net.phoneUrl(host, key),
                    host = "$host.local",
                    fingerprint = LocalCa.caFingerprint(ctx),
                    waiting = Queue.names(ctx).size,
                    barkNameAddress = ShortcutGuide.barkAddress(Net.nameBaseUrl(host), key),
                    barkIpAddress = ShortcutGuide.barkAddress(ipBase, key),
                    barkKey = store.barkCryptoKey(),
                    barkStatusPath = "/bark/$key/status",
                    barkTestPath = "/bark/$key/test",
                ), mapOf("Referrer-Policy" to "no-referrer"))
            }

            // iOS offers to install a profile when it downloads this type.
            "/ca.crt" -> Http.reply(sock.getOutputStream(), 200, "application/x-x509-ca-cert", LocalCa.caCert(ctx),
                mapOf("Content-Disposition" to "attachment; filename=\"SmsMail-${store.lanHost()}.crt\""))

            else -> next(sock, req, json = req.path != "/next.txt", lan = store.isLan())
        }
    }

    // ---- Bark ----

    private fun barkReply(sock: Socket, code: Int, message: String, data: JSONObject? = null) =
        reply(sock, if (code == 200) 200 else 400, "application/json", JSONObject()
            .put("code", code).put("message", message)
            .apply { if (data != null) put("data", data) }
            .put("timestamp", System.currentTimeMillis() / 1000).toString())

    private fun bark(sock: Socket, req: HttpRequest) {
        val parts = req.path.removePrefix("/bark/").split('/').filter { it.isNotEmpty() }.map { decodeSegment(it) }
        val store = Store(ctx)
        if (!Http.keyMatches(parts.firstOrNull(), store.lanKey())) {
            Thread.sleep(1000) // slows down guessing
            return barkReply(sock, 401, "Wrong key. Add SmsMail to Bark again from the setup page.")
        }
        if (!store.isLan()) return barkReply(sock, 400, "SmsMail is not set to deliver to an iPhone.")
        val rest = parts.drop(1)
        when (rest.firstOrNull()) {
            "ping" -> barkReply(sock, 200, "pong")

            "register" -> {
                val token = req.query["devicetoken"]?.trim().orEmpty()
                if (!token.matches(Regex("^[0-9a-fA-F]{32,200}$"))) return barkReply(sock, 400, "device token is invalid")
                val dev = store.registerBark(req.query["key"], token.lowercase(), req.query["device_type"] == "watchos")
                BarkPush.flush(ctx) // anything waiting can go now
                barkReply(sock, 200, "success", JSONObject()
                    .put("key", dev.key).put("device_key", dev.key).put("device_token", dev.token))
            }

            "status" -> {
                val ok = store.barkLastOk()
                reply(sock, 200, "application/json", JSONObject()
                    .put("devices", store.barkDevices().size)
                    .put("lastOk", if (ok > 0) java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault()).format(java.util.Date(ok)) else null)
                    .put("error", store.barkLastError())
                    .put("state", BarkPush.state).toString())
            }

            "test" -> {
                val msg = BarkPush.test(ctx)
                reply(sock, 200, "application/json",
                    JSONObject().put("ok", msg.startsWith("Sent")).put("message", msg).toString())
            }

            null -> barkReply(sock, 404, "Not found")

            // /<deviceKey>/body, /<deviceKey>/title/body, /<deviceKey>/title/subtitle/body: Bark's own URL format.
            else -> {
                if (store.barkDevices().none { it.key == rest[0] }) return barkReply(sock, 400, "failed to get device token")
                val text = rest.drop(1)
                val f = JSONObject()
                when (text.size) {
                    0 -> f.put("body", req.query["body"] ?: "")
                    1 -> f.put("body", text[0])
                    2 -> f.put("title", text[0]).put("body", text[1])
                    else -> f.put("title", text[0]).put("subtitle", text[1]).put("body", text.drop(2).joinToString("/"))
                }
                req.query["title"]?.let { f.put("title", it) }
                req.query["body"]?.let { f.put("body", it) }
                val msg = BarkPush.custom(ctx, f)
                barkReply(sock, if (msg == null) 200 else 500, msg ?: "success")
            }
        }
    }

    /** Path segments are percent-encoded; "+" is a plus there, not a space. */
    private fun decodeSegment(s: String) =
        try { java.net.URLDecoder.decode(s.replace("+", "%2B"), "UTF-8") } catch (_: Exception) { s }

    private fun next(sock: Socket, req: HttpRequest, json: Boolean, lan: Boolean) {
        val type = if (json) "application/json" else "text/plain"
        val empty = if (json) "{}" else ""
        if (!lan) return reply(sock, 200, type, empty) // email mode: the iPhone gets nothing

        val gen = LanHub.newPoll()
        LanHub.confirmDelivered(ctx)
        val waitS = (req.query["wait"]?.toIntOrNull() ?: DEFAULT_WAIT_S).coerceIn(0, MAX_WAIT_S)
        val claim = when (val outcome = LanHub.await(ctx, gen, waitS * 1000L) { isConnected(sock) }) {
            is LanHub.Outcome.Message -> outcome.claim
            LanHub.Outcome.Nothing -> return reply(sock, 200, type, empty)
            LanHub.Outcome.Superseded ->
                return reply(sock, 200, type, if (json) JSONObject().put("stop", "yes").toString() else empty)
        }

        val item = claim.item
        // Still ringing and the phone page is set up: say where to answer.
        val ringing = item.isCall && SimCalls.isRinging && Store(ctx).phonePageUsed
        val bodyText = if (ringing) "Ringing now. Open SIM Phone in Safari to answer." else item.body()
        val text = item.title() + "\n" + bodyText
        val body = if (json) {
            JSONObject()
                .put("text", text)
                .put("id", claim.name.removeSuffix(".enc"))
                .put("kind", if (item.isCall) "call" else "sms")
                .put("from", item.number)
                .put("name", item.callerName ?: "")
                .put("time", item.time)
                .put("title", item.title())
                .put("body", bodyText)
                .apply {
                    if (item.isCall) Store(ctx).let { put("phone", Net.phoneUrl(it.lanHost(), it.lanKey())) }
                }
                .toString()
        } else {
            text
        }
        try {
            reply(sock, 200, type, body)
            LanHub.sent(claim)
        } catch (e: IOException) {
            LanHub.failed(claim)
            throw e
        }
    }

    /** True while the client keeps the connection open (it sends nothing more after the request). */
    private fun isConnected(sock: Socket): Boolean {
        val old = sock.soTimeout
        return try {
            sock.soTimeout = 1
            sock.getInputStream().read() != -1
        } catch (_: SocketTimeoutException) {
            true
        } catch (_: IOException) {
            false
        } finally {
            try { sock.soTimeout = old } catch (_: IOException) { }
        }
    }
}
