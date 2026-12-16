package app.smsmail

import android.content.Context
import org.json.JSONObject
import java.util.concurrent.Executors

/**
 * SIM phone side of the paired-Android link.
 *
 *  - Pushes queued SMS / missed-call alerts to the receiver; deletes each one
 *    only after the receiver confirms it ("ack"), so nothing is lost while the
 *    phones are apart.
 *  - Answers the receiver's requests: conversation list, messages, send SMS.
 *  - Relays calls (SimCalls): tells the receiver when the SIM rings, answers /
 *    declines / hangs up / dials on its command, and carries the call audio.
 */
object SenderHub : PairLink.Listener, CallPeer {

    private lateinit var app: Context
    @Volatile private var link: PairLink? = null
    /** Queue files sent but not yet acknowledged -> time sent. */
    private val awaitingAck = HashMap<String, Long>()
    private val ctl = Executors.newSingleThreadExecutor()  // queue + calls: always quick
    private val db = Executors.newSingleThreadExecutor()   // SMS database: may take a moment
    private const val RESEND_MS = 60_000L

    override val isConnected: Boolean get() = link?.closed == false
    val receiverAddress: String? get() = link?.takeIf { !it.closed }?.remoteHost

    fun init(ctx: Context) {
        if (!::app.isInitialized) app = ctx.applicationContext
        SimCalls.init(ctx)
    }

    /** A receiver passed the handshake: it replaces any previous connection. */
    fun attach(newLink: PairLink) {
        val old = link
        link = newLink
        old?.close()
        synchronized(awaitingAck) { awaitingAck.clear() }
        newLink.start()
        sendStatus()
        SimCalls.resend()
        pushQueue(app)
        PairService.refresh(app)
    }

    override fun send(msg: JSONObject): Boolean = link?.send(msg) ?: false

    override fun sendAudio(pcm: ByteArray) { link?.sendAudio(pcm) }

    fun sendStatus() {
        send(SimCalls.statusJson(app))
    }

    /** Sends every queued alert the receiver hasn't confirmed yet. */
    fun pushQueue(ctx: Context) {
        init(ctx)
        ctl.execute {
            val l = link?.takeIf { !it.closed } ?: return@execute
            val now = System.currentTimeMillis()
            for (name in Queue.names(app)) {
                synchronized(awaitingAck) {
                    val t = awaitingAck[name]
                    if (t != null && now - t < RESEND_MS) return@synchronized null
                    awaitingAck[name] = now
                    name
                } ?: continue
                val item = Queue.read(app, name)
                if (item == null) {
                    Queue.delete(app, name)
                    continue
                }
                val name2 = if (item.isCall) item.callerName else Contacts.nameFor(app, item.number)
                l.send(JSONObject().put("t", "item").put("q", name)
                    .put("kind", if (item.isCall) "call" else "sms")
                    .put("number", item.number).put("name", name2 ?: "")
                    .put("time", item.time).put("text", if (item.isCall) "" else item.text)
                    .put("thread", if (item.isCall) -1 else SmsDb.threadFor(app, item.number)))
            }
        }
    }

    override fun onJson(link: PairLink, msg: JSONObject) {
        if (link !== this.link) return
        val id = msg.optLong("id", -1)
        when (msg.optString("t")) {
            "ping" -> link.send(JSONObject().put("t", "pong"))
            "ack" -> ctl.execute {
                val name = msg.optString("q")
                if (name.endsWith(".enc") && !name.contains('/')) {
                    Queue.delete(app, name)
                    synchronized(awaitingAck) { awaitingAck.remove(name) }
                    Store(app).success()
                }
            }
            "threads" -> db.execute {
                reply(link, id, JSONObject().put("items", SmsDb.threads(app)))
            }
            "messages" -> db.execute {
                var thread = msg.optLong("thread", -1)
                if (thread < 0) thread = SmsDb.threadFor(app, msg.optString("address"))
                reply(link, id, JSONObject().put("thread", thread)
                    .put("items", if (thread < 0) org.json.JSONArray() else SmsDb.messages(app, thread)))
            }
            "send" -> db.execute {
                val to = msg.optString("to")
                val err = SmsDb.send(app, to, msg.optString("body"))
                reply(link, id, JSONObject().put("ok", err == null).put("error", err ?: "")
                    .put("thread", SmsDb.threadFor(app, to)))
            }
            "answer" -> SimCalls.answer()
            "decline", "hangup" -> SimCalls.hangUp()
            "dial" -> SimCalls.dial(msg.optString("number"))
            "speaker" -> SimCalls.speaker(msg.optBoolean("on"))
            "status" -> sendStatus()
        }
    }

    private fun reply(link: PairLink, id: Long, body: JSONObject) {
        link.send(body.put("t", "reply").put("id", id))
    }

    override fun onAudio(link: PairLink, pcm: ByteArray) {
        if (link === this.link) SimCalls.audioFromPeer(pcm)
    }

    override fun onClosed(link: PairLink) {
        if (link === this.link) {
            this.link = null
            SimCalls.peerGone()
            if (::app.isInitialized) PairService.refresh(app)
        }
    }
}
