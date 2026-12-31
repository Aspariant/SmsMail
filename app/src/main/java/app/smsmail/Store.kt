package app.smsmail

import android.content.Context

data class Config(
    val sender: String,
    val password: String,
    val recipient: String,
    val receiver: String = "iphone",
    val theme: String = "light",
    val callAlertsEnabled: Boolean = false
) {
    fun smtpHost(): String = when (receiver) {
        "android" -> "smtp.gmail.com"
        else -> "smtp.mail.me.com"
    }

    fun smtpPort(): Int = 587
}

/**
 * Settings and status. Sender, recipient and password are stored encrypted with
 * the Keystore key. Status holds timestamps and short error names only, never
 * message text and never credentials.
 */
class Store(context: Context) {
    private val appCtx = context.applicationContext
    private val prefs = appCtx
        .getSharedPreferences("smsmail", Context.MODE_PRIVATE)

    // ---- credentials & preferences ----
    fun save(
        sender: String,
        password: String?,
        recipient: String,
        theme: String = theme(),
        receiver: String = receiver(),
        callAlertsEnabled: Boolean = isCallAlertsEnabled()
    ) {
        val key = KeyStoreKey.get(appCtx)
        val e = prefs.edit()
            .putString("sender", Crypto.encryptString(key, sender))
            .putString("recipient", Crypto.encryptString(key, recipient))
            .putString("theme", themeValue(theme))
            .putString("receiver", if (receiver == "android") "android" else "iphone")
            .putBoolean("call_alerts_enabled", callAlertsEnabled)
        // Empty password field means "keep the saved one".
        if (!password.isNullOrEmpty()) e.putString("password", Crypto.encryptString(key, password))
        e.apply()
    }

    private fun secret(name: String): String? = try {
        prefs.getString(name, null)?.let { Crypto.decryptString(KeyStoreKey.get(appCtx), it) }
    } catch (e: Exception) {
        null
    }

    /** Saves only the email account; used when the user also fills it in while on LAN mode. */
    fun saveEmail(sender: String, password: String?, recipient: String) =
        save(sender, password, recipient)

    fun savePreferences(delivery: String, theme: String, receiver: String, callAlertsEnabled: Boolean) {
        prefs.edit()
            .putString("delivery", if (delivery in setOf(DELIVERY_EMAIL, DELIVERY_PAIR)) delivery else DELIVERY_LAN)
            .putString("theme", themeValue(theme))
            .putString("receiver", if (receiver == "android") "android" else "iphone")
            .putBoolean("call_alerts_enabled", callAlertsEnabled)
            .apply()
    }

    fun sender() = secret("sender")
    fun recipient() = secret("recipient")
    fun hasPassword() = prefs.contains("password")
    /** "light", "dark" or "system" (follow the phone's dark theme; the default). */
    fun theme(): String = themeValue(prefs.getString("theme", null))

    private fun themeValue(v: String?) = when (v) { "dark" -> "dark"; "light" -> "light"; else -> "system" }
    fun receiver(): String = if (prefs.getString("receiver", "iphone") == "android") "android" else "iphone"
    fun isCallAlertsEnabled(): Boolean = prefs.getBoolean("call_alerts_enabled", false)

    /**
     * How messages leave the phone: "lan" (recommended, iPhone Shortcut on the same
     * Wi-Fi) or "email". New installs default to LAN; installs that were already
     * set up for email before LAN existed keep email until the user changes it.
     */
    fun delivery(): String = when (prefs.getString("delivery", null)) {
        DELIVERY_EMAIL -> DELIVERY_EMAIL
        DELIVERY_LAN -> DELIVERY_LAN
        DELIVERY_PAIR -> DELIVERY_PAIR
        else -> if (hasPassword()) DELIVERY_EMAIL else DELIVERY_LAN
    }

    fun isLan(): Boolean = !isReceiver() && delivery() == DELIVERY_LAN

    /** SIM phone forwarding to a paired Android phone (calls + messages). */
    fun isPairSender(): Boolean = !isReceiver() && delivery() == DELIVERY_PAIR

    // ---- paired Android phones ----

    /** "sender": this phone has the SIM. "receiver": the phone you carry, paired with the SIM phone. */
    fun role(): String = if (prefs.getString("role", ROLE_SENDER) == ROLE_RECEIVER) ROLE_RECEIVER else ROLE_SENDER
    fun isReceiver(): Boolean = role() == ROLE_RECEIVER
    fun setRole(role: String) {
        prefs.edit().putString("role", if (role == ROLE_RECEIVER) ROLE_RECEIVER else ROLE_SENDER).commit()
    }

    /** SIM phone: the pairing code it shows. Created on first use, stored encrypted. */
    @Synchronized
    fun pairCode(): String = secret("pair_code")?.let { PairCrypto.normalize(it) } ?: regeneratePairCode()

    @Synchronized
    fun regeneratePairCode(): String {
        val code = PairCrypto.newCode()
        prefs.edit().putString("pair_code", Crypto.encryptString(KeyStoreKey.get(appCtx), code)).commit()
        return code
    }

    /**
     * The 32-byte link secret: on the SIM phone derived from its code, on the
     * receiver the one saved when the user typed the code. Null = not paired.
     */
    fun pairSecret(): ByteArray? =
        if (isReceiver()) secret("pair_code_rx")?.let { PairCrypto.secretFromCode(it) }
        else PairCrypto.secretFromCode(pairCode())

    fun isPaired(): Boolean = !isReceiver() || prefs.contains("pair_code_rx")

    /** Receiver: remembers the code it was paired with. */
    fun setReceiverCode(code: String?) {
        val e = prefs.edit()
        if (code == null) e.remove("pair_code_rx").remove("pair_last_host")
        else e.putString("pair_code_rx", Crypto.encryptString(KeyStoreKey.get(appCtx), code))
        e.commit()
    }

    fun pairLastHost(): String? = prefs.getString("pair_last_host", null)
    fun setPairLastHost(host: String) { prefs.edit().putString("pair_last_host", host).apply() }
    fun bridgeLastHost(): String? = prefs.getString("bridge_last_host", null)
    fun setBridgeLastHost(host: String) { prefs.edit().putString("bridge_last_host", host).apply() }
    /** Ever connected to a call bridge: keep looking for it more often. */
    fun bridgeSeen(): Boolean = prefs.contains("bridge_last_host")
    /** Receiver: take calls through the call bridge when there is one (off: through the SIM phone's app). */
    fun useBridge(): Boolean = prefs.getBoolean("use_bridge", true)
    fun setUseBridge(on: Boolean) { prefs.edit().putBoolean("use_bridge", on).apply() }

    /** Receiver: newest message time the user has seen in each conversation (for "unread"). */
    fun threadSeen(thread: Long): Long = prefs.getLong("seen_$thread", 0L)
    fun setThreadSeen(thread: Long, time: Long) {
        if (time > threadSeen(thread)) prefs.edit().putLong("seen_$thread", time).apply()
    }

    /**
     * Secret the iPhone must send with every LAN request. Created on first use and
     * stored encrypted like the email password.
     */
    @Synchronized
    fun lanKey(): String = secret("lan_key") ?: regenerateLanKey()

    @Synchronized
    fun regenerateLanKey(): String {
        // No 0/O/1/I/L so it can be read and typed by hand if ever needed. 14 chars = 70 bits.
        val alphabet = "ABCDEFGHJKMNPQRSTUVWXYZ23456789"
        val key = (1..14).map { alphabet[Rand.index(alphabet.length)] }.joinToString("")
        prefs.edit().putString("lan_key", Crypto.encryptString(KeyStoreKey.get(appCtx), key)).commit()
        return key
    }

    /**
     * This phone's name on the local network, without ".local", e.g. "smsmail-k7p2".
     * The iPhone finds the phone by this name (mDNS), so its URLs keep working
     * when the phone's IP address changes. Not secret; created on first use.
     */
    @Synchronized
    fun lanHost(): String {
        prefs.getString("lan_host", null)?.let { return it }
        val alphabet = "abcdefghjkmnpqrstuvwxyz23456789"
        val host = "smsmail-" + (1..4).map { alphabet[Rand.index(alphabet.length)] }.joinToString("")
        prefs.edit().putString("lan_host", host).commit()
        return host
    }

    /** Set once an iPhone has opened the phone page, so call alerts can point there. */
    var phonePageUsed: Boolean
        get() = prefs.getBoolean("phone_page_used", false)
        set(v) { prefs.edit().putBoolean("phone_page_used", v).apply() }

    // ---- Bark: push notifications on the iPhone ----

    /** An iPhone (or Apple Watch) whose Bark app registered with this phone. */
    data class BarkDevice(
        /** The key Bark shows in its push URLs; ours to choose. */
        val key: String,
        /** Apple's device token: where pushes go. */
        val token: String,
        val watch: Boolean,
        val registeredAt: Long,
        /** Android 4.x only: this device's key on Bark's relay server. */
        val relayKey: String? = null,
    )

    /** Registered devices, newest first. Stored encrypted: a token lets anyone send this iPhone notifications. */
    @Synchronized
    fun barkDevices(): List<BarkDevice> {
        val json = secret("bark_devices") ?: return emptyList()
        return try {
            val a = org.json.JSONArray(json)
            (0 until a.length()).map { a.getJSONObject(it) }.map {
                BarkDevice(it.getString("key"), it.getString("token"), it.optBoolean("watch"),
                    it.optLong("at"), it.optString("relay").ifEmpty { null })
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    @Synchronized
    fun saveBarkDevices(list: List<BarkDevice>) {
        val a = org.json.JSONArray()
        list.take(MAX_BARK_DEVICES).forEach {
            a.put(org.json.JSONObject().put("key", it.key).put("token", it.token).put("watch", it.watch)
                .put("at", it.registeredAt).apply { if (it.relayKey != null) put("relay", it.relayKey) })
        }
        prefs.edit().putString("bark_devices", Crypto.encryptString(KeyStoreKey.get(appCtx), a.toString())).commit()
    }

    /**
     * Bark registered a device token. Bark sends back the key we gave it, if any;
     * the same token keeps its key, so re-adding the server doesn't double up.
     */
    @Synchronized
    fun registerBark(key: String?, token: String, watch: Boolean): BarkDevice {
        val list = barkDevices()
        val old = list.firstOrNull { it.token == token } ?: key?.let { k -> list.firstOrNull { it.key == k } }
        val dev = BarkDevice(
            key = old?.key ?: newBarkKey(),
            token = token, watch = watch, registeredAt = System.currentTimeMillis(),
            relayKey = old?.relayKey?.takeIf { old.token == token },
        )
        saveBarkDevices(listOf(dev) + list.filter { it.key != dev.key && it.token != token })
        prefs.edit().remove("bark_last_error").apply() // a fresh start; the next push says how it goes
        return dev
    }

    @Synchronized
    fun removeBarkDevice(token: String) = saveBarkDevices(barkDevices().filter { it.token != token })

    @Synchronized
    fun setBarkRelayKey(token: String, relayKey: String?) =
        saveBarkDevices(barkDevices().map { if (it.token == token) it.copy(relayKey = relayKey) else it })

    private fun newBarkKey(): String {
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
        return (1..22).map { alphabet[Rand.index(alphabet.length)] }.joinToString("")
    }

    /** The key the user pastes into Bark's Push Encryption. Created on first use, stored encrypted. */
    @Synchronized
    fun barkCryptoKey(): String = secret("bark_crypto")?.takeIf { it.length == Bark.KEY_LENGTH } ?: run {
        val k = Bark.newKey()
        prefs.edit().putString("bark_crypto", Crypto.encryptString(KeyStoreKey.get(appCtx), k)).commit()
        k
    }

    /** Forget every Bark device and make a new encryption key (after "New key" or "Disconnect Bark"). */
    @Synchronized
    fun resetBark() {
        prefs.edit().remove("bark_devices").remove("bark_crypto").remove("bark_last_ok")
            .remove("bark_last_error").remove("bark_last_error_time").commit()
    }

    /** Ringing calls use Bark's critical alerts, which sound even when the iPhone is on silent. */
    var barkCriticalCalls: Boolean
        get() = prefs.getBoolean("bark_critical_calls", false)
        set(v) { prefs.edit().putBoolean("bark_critical_calls", v).apply() }

    fun barkOk() { prefs.edit().putLong("bark_last_ok", System.currentTimeMillis()).remove("bark_last_error").apply() }
    fun barkError(reason: String) {
        prefs.edit().putString("bark_last_error", reason.take(300)).putLong("bark_last_error_time", System.currentTimeMillis()).apply()
    }
    fun barkLastOk(): Long = prefs.getLong("bark_last_ok", 0L)
    fun barkLastError(): String? = prefs.getString("bark_last_error", null)
    fun barkLastErrorTime(): Long = prefs.getLong("bark_last_error_time", 0L)

    // ---- Linphone: calls and texts in the Linphone app on the iPhone ----

    /** SmsMail's own Linphone account, and the address the iPhone's Linphone is signed in with. */
    data class LinphoneAccount(val user: String, val domain: String, val password: String, val iphone: String) {
        val address get() = "sip:$user@$domain"
        // Never the password, in case this ends up in a log.
        override fun toString() = "LinphoneAccount($domain)"
    }

    fun linphone(): LinphoneAccount? = secret("linphone")?.let {
        try {
            val o = org.json.JSONObject(it)
            LinphoneAccount(o.getString("user"), o.getString("domain"), o.getString("password"), o.getString("iphone"))
        } catch (_: Exception) { null }
    }

    fun hasLinphone(): Boolean = prefs.contains("linphone")

    /** Chats belong to a pair of accounts, so changing either starts new ones. */
    @Synchronized
    fun setLinphone(a: LinphoneAccount?) {
        val old = linphone()
        val e = prefs.edit()
        if (a == null) e.remove("linphone")
        else e.putString("linphone", Crypto.encryptString(KeyStoreKey.get(appCtx), org.json.JSONObject()
            .put("user", a.user).put("domain", a.domain).put("password", a.password).put("iphone", a.iphone).toString()))
        if (a == null || old == null || old.address != a.address || old.iphone != a.iphone) e.remove("linphone_chats")
        e.commit()
    }

    /** One chat on the iPhone: Linphone's [id] for it, and the number its replies go to ("" for the SmsMail chat). */
    data class LinphoneChat(val id: String, val number: String)

    @Synchronized
    fun linphoneChats(): Map<String, LinphoneChat> {
        val json = secret("linphone_chats") ?: return emptyMap()
        return try {
            val o = org.json.JSONObject(json)
            o.keys().asSequence().associateWith { k ->
                o.getJSONObject(k).let { LinphoneChat(it.getString("id"), it.optString("number")) }
            }
        } catch (_: Exception) { emptyMap() }
    }

    @Synchronized
    fun setLinphoneChat(key: String, chat: LinphoneChat) {
        val o = org.json.JSONObject()
        (linphoneChats() + (key to chat)).forEach { (k, c) ->
            o.put(k, org.json.JSONObject().put("id", c.id).put("number", c.number))
        }
        prefs.edit().putString("linphone_chats", Crypto.encryptString(KeyStoreKey.get(appCtx), o.toString())).commit()
    }

    /** Encrypts Linphone's own files on this phone (its settings and chat history). */
    @Synchronized
    fun linphoneFileKey(): ByteArray {
        val hex = secret("linphone_file_key") ?: run {
            val k = ByteArray(32).also { java.security.SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
            prefs.edit().putString("linphone_file_key", Crypto.encryptString(KeyStoreKey.get(appCtx), k)).commit()
            k
        }
        return ByteArray(hex.length / 2) { hex.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
    }

    fun config(): Config? {
        val s = sender() ?: return null
        val p = secret("password") ?: return null
        val r = recipient() ?: return null
        return Config(
            sender = s,
            password = p,
            recipient = r,
            receiver = receiver(),
            theme = theme(),
            callAlertsEnabled = isCallAlertsEnabled()
        )
    }

    // ---- status ----
    fun success() {
        prefs.edit().putLong("last_ok", System.currentTimeMillis()).apply()
    }

    fun fail(reason: String) {
        prefs.edit()
            .putLong("last_fail_time", System.currentTimeMillis())
            .putString("last_fail", reason.take(700))
            .apply()
    }

    fun lastSuccess(): Long = prefs.getLong("last_ok", 0L)
    fun lastFailure(): String? = prefs.getString("last_fail", null)
    fun lastFailureTime(): Long = prefs.getLong("last_fail_time", 0L)

    // ---- rate limit: max 30 sends per 10 minutes ----
    fun tryAcquireSlot(now: Long): Boolean = synchronized(LOCK) {
        val recent = (prefs.getString("sent_times", "") ?: "")
            .split(",").mapNotNull { it.toLongOrNull() }
            .filter { now - it < WINDOW_MS }
        if (recent.size >= MAX_PER_WINDOW) return false
        prefs.edit().putString("sent_times", (recent + now).joinToString(",")).apply()
        true
    }

    companion object {
        const val DELIVERY_LAN = "lan"
        const val DELIVERY_EMAIL = "email"
        const val DELIVERY_PAIR = "pair"
        const val ROLE_SENDER = "sender"
        const val ROLE_RECEIVER = "receiver"
        private val LOCK = Any()
        const val MAX_PER_WINDOW = 30
        const val MAX_BARK_DEVICES = 4
        const val WINDOW_MS = 10 * 60 * 1000L
    }
}