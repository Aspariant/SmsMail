package app.smsmail

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Receiver side of the paired-Android link: the one place the screens talk to.
 * Everything it reports to listeners and callbacks happens on the main thread.
 */
object ReceiverHub : PairLink.Listener {

    /** Something changed: "link" (connected/disconnected), "sms" (a text arrived), "status", "bridge". */
    fun interface Listener { fun onHubEvent(event: String, data: JSONObject?) }

    private lateinit var app: Context
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var link: PairLink? = null
    private val listeners = CopyOnWriteArrayList<Listener>()
    private val pending = HashMap<Long, (JSONObject?) -> Unit>()
    private var nextId = 1L

    /** What the SIM phone said it can do (audio mode, permissions). */
    @Volatile var senderStatus: JSONObject = JSONObject()
        private set

    val isConnected: Boolean get() = link?.closed == false

    fun init(ctx: Context) {
        if (!::app.isInitialized) app = ctx.applicationContext
    }

    fun addListener(l: Listener) { listeners += l }
    fun removeListener(l: Listener) { listeners -= l }

    private fun emit(event: String, data: JSONObject? = null) = main.post {
        listeners.forEach { it.onHubEvent(event, data) }
    }

    /** For BridgeHub: "bridge" when the call bridge connects, drops or reports. Main thread. */
    fun notifyListeners(event: String, data: JSONObject?) = listeners.forEach { it.onHubEvent(event, data) }

    fun attach(ch: SecureChannel): PairLink {
        val l = PairLink(ch, this)
        link?.close()
        link = l
        l.start()
        l.send(JSONObject().put("t", "status"))
        emit("link")
        return l
    }

    fun disconnect() {
        link?.close()
    }

    /** Wi-Fi changed: drop a link whose local address is gone, so we reconnect at once. */
    fun networkChanged() {
        val l = link ?: return
        val local = l.localAddress ?: return
        val stillHere = try {
            java.net.NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                .any { nif -> nif.inetAddresses.toList().any { it.hostAddress == local } }
        } catch (_: Exception) { true }
        if (!stillHere) l.close()
    }

    /** Fire-and-forget command to the SIM phone. False when not connected. */
    fun send(msg: JSONObject): Boolean = link?.send(msg) ?: false

    fun sendAudio(pcm: ByteArray) { link?.sendAudio(pcm) }

    /**
     * Request with a reply. [cb] gets the reply, or null if not connected or
     * no answer within [timeoutMs].
     */
    fun request(msg: JSONObject, timeoutMs: Long = 20_000, cb: (JSONObject?) -> Unit) {
        val id = synchronized(pending) { nextId++.also { pending[it] = cb } }
        if (link?.send(msg.put("id", id)) != true) {
            synchronized(pending) { pending.remove(id) }
            main.post { cb(null) }
            return
        }
        main.postDelayed({
            val c = synchronized(pending) { pending.remove(id) }
            c?.invoke(null)
        }, timeoutMs)
    }

    override fun onJson(link: PairLink, msg: JSONObject) {
        if (link !== this.link) return
        when (msg.optString("t")) {
            "ping" -> link.send(JSONObject().put("t", "pong"))
            "reply" -> {
                val c = synchronized(pending) { pending.remove(msg.optLong("id")) }
                if (c != null) main.post { c(msg) }
            }
            "status" -> {
                senderStatus = msg
                emit("status", msg)
            }
            "item" -> {
                val q = msg.optString("q")
                main.post {
                    try {
                        if (msg.optString("kind") == "call") {
                            // With the call bridge in charge, it reports missed calls itself.
                            if (!BridgeHub.handlesCalls) {
                                ReceiverNotify.missedCall(app, msg.optString("number"), msg.optString("name"), msg.optLong("time"))
                            }
                        } else {
                            ReceiverNotify.sms(app, msg)
                            listeners.forEach { it.onHubEvent("sms", msg) }
                        }
                        link.send(JSONObject().put("t", "ack").put("q", q))
                    } catch (_: Exception) { }
                }
            }
            "call" -> main.post { CallManager.onRemote(app, msg, CallManager.Via.APP) }
            "callError" -> main.post { CallManager.onRemoteError(app, msg.optString("message"), CallManager.Via.APP) }
        }
    }

    override fun onAudio(link: PairLink, pcm: ByteArray) {
        if (link === this.link) CallManager.audioFrom(CallManager.Via.APP, pcm)
    }

    override fun onClosed(link: PairLink) {
        if (link !== this.link) return
        this.link = null
        val waiting = synchronized(pending) { pending.values.toList().also { pending.clear() } }
        main.post {
            waiting.forEach { it(null) }
            CallManager.linkLost(app, CallManager.Via.APP)
            listeners.forEach { it.onHubEvent("link", null) }
        }
        PairService.refresh(app)
        PairService.reconnectNow()
    }
}
