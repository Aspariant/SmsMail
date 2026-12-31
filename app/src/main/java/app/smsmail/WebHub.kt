package app.smsmail

import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArrayList

/**
 * SIM phone side of the iPhone phone page: every open page is a WebSocket here.
 *
 * Call events go to every open page; the call's audio goes only to the page
 * that answered or dialled (the "owner"). If that page drops for a moment
 * (Safari reloads it, Wi-Fi blips), the next page that connects within a few
 * seconds takes the call over; otherwise the call goes back to the SIM phone.
 */
object WebHub : CallPeer, WsConnection.Listener {
    private const val OWNER_GRACE_MS = 8_000L

    private val clients = CopyOnWriteArrayList<WsConnection>()
    @Volatile private var owner: WsConnection? = null
    private val main = Handler(Looper.getMainLooper())
    private lateinit var app: android.content.Context

    override val isConnected: Boolean get() = clients.any { !it.closed }
    val count: Int get() = clients.count { !it.closed }

    fun attach(ctx: android.content.Context, c: WsConnection) {
        app = ctx.applicationContext
        SimCalls.init(app)
        Store(app).let { if (!it.phonePageUsed) it.phonePageUsed = true }
        clients += c
        // A page coming back while its call is still running takes the audio again.
        if (owner == null && SimCalls.ownedByPeer) owner = c
        c.sendText(SimCalls.statusJson(app).toString())
        SimCalls.resend()
    }

    /** Sends to every page; call messages say whether that page owns the call ("you"). */
    override fun send(msg: JSONObject): Boolean {
        var any = false
        val isCall = msg.optString("t") == "call"
        for (c in clients) {
            if (c.closed) continue
            val text = if (isCall) JSONObject(msg.toString()).put("you", c === owner).toString() else msg.toString()
            any = c.sendText(text) || any
        }
        return any
    }

    override fun sendAudio(pcm: ByteArray) {
        owner?.sendBinary(pcm)
    }

    override fun onText(c: WsConnection, text: String) {
        val msg = try { JSONObject(text) } catch (_: Exception) { return }
        val t = msg.optString("t")
        if ((t == "answer" || t == "dial") && LinphoneHub.isActive(app)) {
            c.sendText(JSONObject().put("t", "callError").put("message", "Calls go through the Linphone app now").toString())
            return
        }
        when (t) {
            "ping" -> c.sendText("""{"t":"pong"}""")
            "status" -> c.sendText(SimCalls.statusJson(app).toString())
            "answer" -> { owner = c; SimCalls.answer() }
            "decline", "hangup" -> SimCalls.hangUp()
            "dial" -> {
                val n = msg.optString("number").filter { it.isDigit() || it in "+*#," }
                if (n.isEmpty()) c.sendText(JSONObject().put("t", "callError").put("message", "Enter a number").toString())
                else { owner = c; SimCalls.dial(n) }
            }
            "speaker" -> SimCalls.speaker(msg.optBoolean("on"))
        }
    }

    override fun onBinary(c: WsConnection, data: ByteArray) {
        if (c === owner) SimCalls.audioFromPeer(data)
    }

    override fun onClosed(c: WsConnection) {
        clients -= c
        if (c !== owner) return
        owner = null
        main.postDelayed({
            if (owner == null) SimCalls.peerGone()
        }, OWNER_GRACE_MS)
    }

    /** The phone page server stopped: close every page. */
    fun closeAll() {
        clients.forEach { it.close() }
    }
}
