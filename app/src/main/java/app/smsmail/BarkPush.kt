package app.smsmail

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import okhttp3.OkHttpClient
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Delivers queued texts and call alerts as Bark push notifications, in
 * "Local network → iPhone" mode, once the iPhone's Bark app has registered.
 *
 * Bark gets the first try at every message. A message it can't push (no
 * internet, Apple unreachable) is released, so the iPhone Shortcut can still
 * fetch it, and Bark tries again later: on a network change, when the next
 * message arrives, and on a back-off timer. LanHub makes sure a message is
 * only ever on its way through one of the two.
 *
 * Calls: while the SIM rings, the iPhone gets a ringing notification (Bark's
 * 30-second ringtone). When the call is answered it is withdrawn; when it is
 * missed it becomes a quiet "Missed call" in its place.
 *
 * Everything runs on one thread, so a call's follow-up always comes after its
 * ring notification.
 */
object BarkPush {
    private lateinit var app: Context
    private val exec = ScheduledThreadPoolExecutor(1)
    private var retry: ScheduledFuture<*>? = null
    private var backoffMs = 0L

    /** For the status screens. */
    @Volatile var state: String = "Not set up"
        private set

    private const val RING_WINDOW_MS = 60_000L
    private const val TTL_SECONDS = 24 * 3600L
    /** The ringtone Bark loops for calls (one of Bark's built-in sounds). */
    private const val CALL_SOUND = "multiwayinvitation"

    private fun init(ctx: Context) {
        if (!::app.isInitialized) app = ctx.applicationContext
    }

    private val legacy = Build.VERSION.SDK_INT < 21

    /** On Android 4.x through Conscrypt (ModernTls): the built-in TLS can't connect to Apple. */
    private val http: OkHttpClient by lazy {
        Bark.client(Mailer.trust(app), tls12Only = legacy, provider = if (legacy) ModernTls.provider() else null)
    }

    /**
     * Push through Bark's relay instead of straight to Apple: when HTTP/2 to
     * Apple didn't work out, or on Android 4.x if Conscrypt can't load.
     * Decided on first use, so Conscrypt only loads when Bark is used.
     */
    @Volatile private var useRelay: Boolean? = null

    private fun relayNeeded(): Boolean =
        useRelay ?: (legacy && ModernTls.provider() == null).also { useRelay = it }

    fun isOn(ctx: Context): Boolean {
        val store = Store(ctx)
        return store.isLan() && store.barkDevices().isNotEmpty()
    }

    /**
     * Called for a new queue file, before it is visible. True: Bark has it
     * and [send] must follow; false: leave it to the Shortcut.
     */
    fun reserve(ctx: Context, name: String): Boolean {
        init(ctx)
        return isOn(ctx) && LanHub.claimForPush(name)
    }

    /** Pushes the message reserved with [reserve]. */
    fun send(ctx: Context, name: String) {
        init(ctx)
        exec.execute { if (deliver(name)) flushNow() }
    }

    /** Tries everything that is waiting, now (network change, start, setup). */
    fun flush(ctx: Context) {
        init(ctx)
        exec.execute {
            backoffMs = 0
            flushNow()
        }
    }

    private fun flushNow() {
        if (!isOn(app)) {
            state = if (Store(app).isLan()) "Not set up" else "Off"
            return
        }
        if (state == "Not set up" || state == "Off") state = "Ready"
        for (name in Queue.names(app)) {
            if (!LanHub.claimForPush(name)) continue // the Shortcut is fetching it
            if (!deliver(name)) break // no point trying the rest right now
        }
    }

    /** Pushes one claimed message. True if it is done with (sent, or nothing to send). */
    private fun deliver(name: String): Boolean {
        try {
            val item = Queue.read(app, name) ?: return true // LanHub drops unreadable files
            val store = Store(app)
            val fields = content(item, store) ?: run {
                Queue.delete(app, name) // an answered call: nothing left to tell
                return true
            }
            val id = fields.optString("id").ifEmpty { null }
            val ok = pushAll(store, fields, id)
            if (ok) {
                Queue.delete(app, name)
                store.success()
                if (fields.optString("call") == "1") ring?.pushed = true
            }
            return ok
        } catch (e: Exception) {
            note(Store(app), "Bark: ${e.javaClass.simpleName}: ${e.message}")
            scheduleRetry()
            return false
        } finally {
            LanHub.pushFinished(name)
        }
    }

    // ---- calls ----

    private class Ring(val time: Long, val id: String, val title: String, val body: String, val group: String) {
        @Volatile var pushed = false
    }

    /** The call whose ring notification is (or is about to be) on the iPhone. */
    @Volatile private var ring: Ring? = null
    /** When the last ring ended, and whether it was answered. */
    @Volatile private var lastEndAt = 0L
    @Volatile private var lastEndAnswered = false

    /** From SimCalls: the ringing call was answered (here or on the iPhone page) or missed. */
    fun ringEnded(ctx: Context, answered: Boolean) {
        init(ctx)
        val at = System.currentTimeMillis()
        exec.execute {
            lastEndAt = at
            lastEndAnswered = answered
            val r = ring ?: return@execute
            ring = null
            if (!r.pushed || !isOn(app)) return@execute
            val store = Store(app)
            if (answered) {
                pushAll(store, null, r.id, delete = true)
            } else {
                pushAll(store, missed(r.title, r.body, r.group, r.id), r.id)
            }
        }
    }

    private fun missed(title: String, body: String, group: String, id: String) = JSONObject()
        .put("title", title.replaceFirst("Incoming call", "Missed call"))
        .put("body", body)
        .put("group", group)
        .put("level", "passive")
        .put("id", id)

    // ---- what the iPhone shows ----

    /** Bark's fields for [item], or null if there is nothing to show (a call that was answered). */
    private fun content(item: Queue.Item, store: Store): JSONObject? {
        val f = JSONObject()
        val time = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(item.time))
        val late = System.currentTimeMillis() - item.time > 3 * 60_000L
        if (!item.isCall) {
            val name = Contacts.nameFor(app, item.number)
            f.put("title", name ?: item.number)
            f.put("body", item.text)
            f.put("group", item.number)
            val code = Bark.findCode(item.text)
            val sub = listOfNotNull(
                if (name != null) item.number else null,
                if (code != null) "Code $code: long-press to copy" else null,
                if (late) "Received $time" else null,
            )
            if (sub.isNotEmpty()) f.put("subtitle", sub.joinToString(" · "))
            if (code != null) f.put("copy", code).put("autocopy", "1")
            return f
        }

        val who = item.callerName?.let { "$it (${item.number})" } ?: item.number.ifBlank { "Unknown" }
        val title = "Incoming call"
        val group = "Calls"
        val endedAfter = lastEndAt >= item.time - 2_000
        val ringing = !endedAfter && System.currentTimeMillis() - item.time < RING_WINDOW_MS
        when {
            ringing -> {
                val id = randomId()
                ring = Ring(item.time, id, title, who, group)
                f.put("title", title).put("body", who).put("group", group).put("id", id)
                    .put("call", "1").put("sound", CALL_SOUND)
                    .put("level", if (store.barkCriticalCalls) "critical" else "timeSensitive")
                if (store.barkCriticalCalls) f.put("volume", "7")
                if (store.phonePageUsed) f.put("url", Net.phoneUrl(store.lanHost(), store.lanKey()))
            }
            endedAfter && lastEndAnswered -> return null
            endedAfter -> return missed(title, who, group, randomId()).put("subtitle", "At $time")
            else -> f.put("title", "Call from $who").put("body", "At $time").put("group", group)
        }
        return f
    }

    private fun randomId(): String {
        val a = "abcdefghijklmnopqrstuvwxyz0123456789"
        return (1..16).map { a[Rand.index(a.length)] }.joinToString("")
    }

    // ---- sending ----

    /**
     * Sends to every registered device. True if at least one got it. Forgets
     * devices Apple says are gone; schedules a retry on network trouble.
     */
    private fun pushAll(store: Store, fields: JSONObject?, id: String?, delete: Boolean = false): Boolean {
        val devices = store.barkDevices()
        if (devices.isEmpty()) return false
        val key = store.barkCryptoKey()
        var any = false
        var problem: String? = null
        var gone: Bark.Result? = null
        val expires = System.currentTimeMillis() / 1000 + TTL_SECONDS
        for (d in devices) {
            var relayed = relayNeeded()
            val r = if (relayed) viaRelay(store, d, fields, id, delete, key) else {
                val payload = if (delete) Bark.deletePayload(id!!) else Bark.sealToFit(key, fields!!, null)
                val type = if (delete) Bark.PushType.BACKGROUND else Bark.PushType.ALERT
                val res = Bark.sendApns(http, d.token, d.watch, payload, type, id, expires)
                if (res.status == -1) {
                    useRelay = true // this Android can't do HTTP/2 to Apple after all
                    relayed = true
                    viaRelay(store, d, fields, id, delete, key)
                } else res
            }
            val via = if (relayed) "Bark's relay server (api.day.app)" else "Apple's push service"
            when {
                r.ok -> any = true
                r.badDevice -> { store.removeBarkDevice(d.token); gone = r }
                else -> problem = when {
                    r.badKey -> "Apple refused Bark's push key ($r). SmsMail needs an update; the Shortcut still works."
                    r.tls -> "Couldn't set up a secure connection to $via ($r)" +
                        (ModernTls.failure()?.let { ". Modern TLS didn't load: $it" } ?: "")
                    r.status == 0 -> "Couldn't reach $via. Is there internet? ($r)"
                    else -> "$via: $r"
                }
            }
        }
        when {
            any -> {
                store.barkOk()
                state = "Working" + if (useRelay == true) " (through Bark's relay)" else ""
                backoffMs = 0
            }
            store.barkDevices().isEmpty() -> {
                note(store, "Apple no longer accepts the iPhone's Bark registration ($gone). " +
                    "Was Bark removed? Add SmsMail to Bark again from the setup page.")
            }
            else -> {
                note(store, problem ?: "Bark push failed")
                if (!delete) scheduleRetry(longer = problem?.startsWith("Apple refused") == true)
            }
        }
        return any
    }

    private fun viaRelay(
        store: Store, d: Store.BarkDevice, fields: JSONObject?, id: String?, delete: Boolean, key: String,
    ): Bark.Result {
        val params = if (delete) JSONObject().put("delete", "1").put("id", id) else {
            val p = Bark.sealToFit(key, fields!!, null)
            JSONObject().put("body", "New notification from SmsMail")
                .put("ciphertext", p.getString("ciphertext")).put("iv", p.getString("iv"))
                .apply { if (id != null) put("id", id) }
        }
        val (res, relayKey) = Bark.relay(http, d.token, d.watch, d.relayKey, params)
        if (relayKey != d.relayKey) store.setBarkRelayKey(d.token, relayKey)
        return res
    }

    private fun note(store: Store, reason: String) {
        state = reason
        store.barkError(reason)
    }

    private fun scheduleRetry(longer: Boolean = false) {
        if (retry?.isDone == false) return
        backoffMs = when {
            longer -> 60 * 60_000L
            backoffMs == 0L -> 30_000L
            else -> minOf(backoffMs * 2, 15 * 60_000L)
        }
        retry = exec.schedule({ flushNow() }, backoffMs, TimeUnit.MILLISECONDS)
    }

    // ---- internet coming back ----

    private var netCallback: ConnectivityManager.NetworkCallback? = null

    /**
     * Retries waiting messages as soon as the internet is back (mobile data
     * included; NetWatch only follows Wi-Fi). Android 4.x has no callback and
     * relies on NetWatch and the retry timer.
     */
    fun watchInternet(ctx: Context) {
        init(ctx)
        if (Build.VERSION.SDK_INT < 21 || netCallback != null) return
        val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                exec.execute { if (retry?.isDone == false) { retry?.cancel(false); backoffMs = 0; flushNow() } }
            }
        }
        try {
            cm.registerNetworkCallback(
                NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(), cb,
            )
            netCallback = cb
        } catch (_: Exception) { }
    }

    fun unwatchInternet() {
        if (Build.VERSION.SDK_INT < 21) return
        val cb = netCallback ?: return
        netCallback = null
        try { (app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager).unregisterNetworkCallback(cb) }
        catch (_: Exception) { }
    }

    // ---- test notification (from the setup page and Settings) ----

    /** A notification asked for through Bark's own URL format. Null if sent, else why not. */
    fun custom(ctx: Context, fields: JSONObject): String? {
        init(ctx)
        val store = Store(ctx)
        return exec.submit<String?> {
            if (pushAll(store, fields, null)) null else store.barkLastError() ?: "push failed"
        }.get(60, TimeUnit.SECONDS)
    }

    /** Sends a test notification now and waits for the answer. Not on the main thread. */
    fun test(ctx: Context): String {
        init(ctx)
        val store = Store(ctx)
        if (store.barkDevices().isEmpty()) return "No iPhone has added SmsMail to Bark yet."
        return exec.submit<String> {
            val f = JSONObject().put("title", "SmsMail").put("body", "Test notification: texts and calls will arrive like this.")
                .put("group", "SmsMail")
            if (pushAll(store, f, null)) "Sent. It should appear on the iPhone in a few seconds."
            else "Not sent: ${store.barkLastError() ?: "unknown error"}"
        }.get(60, TimeUnit.SECONDS)
    }
}
