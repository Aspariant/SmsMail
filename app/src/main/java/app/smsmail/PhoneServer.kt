package app.smsmail

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket

/**
 * The iPhone phone page, over HTTPS on port 8443 (Safari only allows the
 * microphone on secure pages). The certificate comes from LocalCa.
 *
 *   GET /phone?key=K   the phone page (keypad, incoming calls, in-call screen)
 *   GET /ws?key=K      WebSocket: call events as JSON, call audio as binary frames
 *   GET /ping?key=K    {"ok":true}
 *   GET /worklet.js    the page's audio code (no secrets, no key needed)
 *   GET /icon.png      Home Screen icon
 */
class PhoneServer(private val ctx: Context) {

    companion object {
        const val PORT = 8443
        private const val MAX_CONNECTIONS = 24
        /** The page pings every 10 s; a page silent this long is gone. */
        private const val WS_SILENT_MS = 35_000

        @Volatile var state: String = "stopped"
            private set
    }

    @Volatile private var server: SSLServerSocket? = null
    private val open = AtomicInteger()

    /** Throws if it cannot listen (port taken). */
    fun start(ssl: SSLContext) {
        val s = ssl.serverSocketFactory.createServerSocket() as SSLServerSocket
        s.reuseAddress = true
        s.bind(InetSocketAddress(PORT), 32)
        s.enabledProtocols = s.supportedProtocols.filter { it == "TLSv1.2" || it == "TLSv1.3" }
            .toTypedArray().ifEmpty { s.enabledProtocols }
        server = s
        state = "running"
        Thread({ acceptLoop(s) }, "smsmail-phone-accept").apply { isDaemon = true }.start()
    }

    /** Stops listening. Open pages stay connected unless [closePages]. */
    fun stop(closePages: Boolean = true) {
        try { server?.close() } catch (_: IOException) { }
        server = null
        state = "stopped"
        if (closePages) WebHub.closeAll()
    }

    private fun acceptLoop(s: SSLServerSocket) {
        while (!s.isClosed) {
            val client = try { s.accept() } catch (_: IOException) { break }
            if (open.incrementAndGet() > MAX_CONNECTIONS) {
                open.decrementAndGet()
                try { client.close() } catch (_: IOException) { }
                continue
            }
            Thread({
                try { handle(client) } finally { open.decrementAndGet() }
            }, "smsmail-phone-conn").apply { isDaemon = true }.start()
        }
    }

    private fun handle(sock: Socket) {
        var upgraded = false
        try {
            sock.soTimeout = 10_000
            sock.tcpNoDelay = true
            val input = sock.getInputStream() // the TLS handshake happens here
            val req = Http.read(input) ?: return
            upgraded = route(sock, input, req)
        } catch (_: IOException) {
            // Client left, or the iPhone doesn't trust the certificate yet.
        } catch (e: Exception) {
            Store(ctx).fail("Phone page: ${e.javaClass.simpleName}")
        } finally {
            if (!upgraded) try { sock.close() } catch (_: IOException) { }
        }
    }

    /** True if the socket became a WebSocket (and is now closed by WsConnection). */
    private fun route(sock: Socket, input: java.io.InputStream, req: HttpRequest): Boolean {
        val out = sock.getOutputStream()
        val secure = mapOf(
            "X-Frame-Options" to "DENY",
            "Referrer-Policy" to "no-referrer",
            "X-Content-Type-Options" to "nosniff",
        )
        when (req.path) {
            "/worklet.js" -> {
                Http.reply(out, 200, "text/javascript; charset=utf-8", PhonePage.worklet(ctx), secure); return false
            }
            "/icon.png" -> { Http.reply(out, 200, "image/png", icon(), secure); return false }
            "/", "/phone", "/ws", "/ping" -> Unit
            else -> { Http.reply(out, 404, "text/plain", "Not found\n"); return false }
        }
        val store = Store(ctx)
        if (!Http.keyMatches(req.key, store.lanKey())) {
            Thread.sleep(1000) // slows down guessing
            Http.reply(out, 401, "text/plain",
                "Wrong or missing key. Open SmsMail Phone from the setup page again.\n", secure)
            return false
        }
        when (req.path) {
            "/", "/phone" -> Http.reply(out, 200, "text/html; charset=utf-8", PhonePage.html(ctx), secure +
                ("Content-Security-Policy" to "default-src 'self'; script-src 'self' 'unsafe-inline'; " +
                    "style-src 'unsafe-inline'; img-src 'self' data:; connect-src 'self' wss:; frame-ancestors 'none'"))
            "/ping" -> Http.reply(out, 200, "application/json",
                JSONObject().put("ok", true).put("pages", WebHub.count).toString(), secure)
            "/ws" -> return webSocket(sock, input, req)
        }
        return false
    }

    private fun webSocket(sock: Socket, input: java.io.InputStream, req: HttpRequest): Boolean {
        val key = req.headers["sec-websocket-key"]
        if (req.headers["upgrade"]?.lowercase() != "websocket" || key.isNullOrBlank()) {
            Http.reply(sock.getOutputStream(), 400, "text/plain", "WebSocket expected\n")
            return false
        }
        val out = sock.getOutputStream()
        out.write(WsProto.handshakeResponse(key).toByteArray(Charsets.ISO_8859_1))
        out.flush()
        sock.soTimeout = WS_SILENT_MS
        val c = WsConnection(sock, input, WebHub)
        WebHub.attach(ctx, c)
        c.run() // until the page goes away
        return true
    }

    @Volatile private var iconPng: ByteArray? = null

    /** A green circle with a white handset, drawn once. */
    private fun icon(): ByteArray {
        iconPng?.let { return it }
        val size = 180
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(Color.rgb(52, 199, 89))
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 110f
            textAlign = Paint.Align.CENTER
        }
        c.drawText("☎", size / 2f, size / 2f - (p.descent() + p.ascent()) / 2, p)
        val bytes = ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        bmp.recycle()
        iconPng = bytes
        return bytes
    }
}
