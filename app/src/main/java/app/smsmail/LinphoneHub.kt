package app.smsmail

import android.annotation.SuppressLint
import android.annotation.TargetApi
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.util.Log
import org.json.JSONObject
import org.linphone.core.Account
import org.linphone.core.Address
import org.linphone.core.Call
import org.linphone.core.ChatMessage
import org.linphone.core.ChatMessageListenerStub
import org.linphone.core.ChatRoom
import org.linphone.core.Conference
import org.linphone.core.Core
import org.linphone.core.CoreListenerStub
import org.linphone.core.Factory
import org.linphone.core.LogLevel
import org.linphone.core.MediaEncryption
import org.linphone.core.Reason
import org.linphone.core.RegistrationState
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Links this SIM phone to the free Linphone app on the iPhone, in "iPhone" mode.
 *
 * SmsMail signs in with a Linphone account of its own. When the SIM rings it calls
 * the iPhone's account, so the iPhone rings like any call, locked or not; once the
 * iPhone answers, the SIM's call is answered and the two are joined. Every
 * correspondent has a chat of their own on the iPhone: texts arrive there, what is
 * written there goes out as a text, and "call" there calls them. The "SmsMail"
 * chat reaches people who have no chat yet.
 *
 * Only the iPhone's address is listened to: Linphone addresses are public, and
 * anything else could send texts and make calls on this SIM.
 *
 * Linphone's library isn't thread-safe, so everything that touches it runs on one
 * thread ([h]), which also gives it its regular turn ([turn]).
 */
@TargetApi(23)
object LinphoneHub : CallPeer {
    private const val TAG = "SmsMailLinphone"
    /** The chat for commands. Can't clash with a real key: LinphoneText.chatKey never returns this. */
    private const val CONTROL = "#smsmail"
    private const val CONTROL_TITLE = "SmsMail"
    private const val SEND_TIMEOUT_MS = 60_000L

    private lateinit var app: Context
    private val h: Handler by lazy { Handler(HandlerThread("smsmail-linphone").apply { start() }.looper) }
    private val smsSender = Executors.newSingleThreadExecutor()

    // Used on [h] only.
    private var core: Core? = null
    private var account: Store.LinphoneAccount? = null
    private var iphone: Address? = null
    private var wake: PowerManager.WakeLock? = null
    private var retryAt = 0L

    @Volatile private var registered = false
    @Volatile private var leg: Leg? = null

    /** For the status screens. */
    @Volatile var state: String = "Off"
        private set
    /** The last thing that went wrong with a call or message; null after one worked. */
    @Volatile var problem: String? = null
        private set

    /** Linphone needs Android 6 and is only packed for ARM phones. */
    fun supported(ctx: Context): Boolean =
        Build.VERSION.SDK_INT >= 23 && File(ctx.applicationInfo.nativeLibraryDir, "liblinphone.so").exists()

    /** Calls and texts go to the iPhone's Linphone app. */
    fun isActive(ctx: Context): Boolean {
        val store = Store(ctx)
        return store.isLan() && store.hasLinphone() && supported(ctx)
    }

    override val isConnected: Boolean get() = registered || leg != null

    // ---- running ----

    /** Starts, stops or restarts to match the settings. */
    fun sync(ctx: Context) {
        app = ctx.applicationContext
        if (!supported(app)) return
        h.post {
            val want = if (isActive(app)) Store(app).linphone() else null
            if (want == account && (core != null) == (want != null)) return@post
            stopCore()
            if (want != null) try { state = "Starting"; startCore(want) } catch (e: Throwable) {
                Log.e(TAG, "start failed", e)
                stopCore()
                state = "Linphone could not start (${e.javaClass.simpleName})"
            }
        }
    }

    /** The background service stopped. */
    fun stop() {
        if (::app.isInitialized) h.post { stopCore() }
    }

    /** Signs in again now, for "Retry" and the settings screen. */
    fun reconnect(ctx: Context) {
        sync(ctx)
        h.post { core?.defaultAccount?.refreshRegister(); core?.refreshRegisters() }
    }

    private fun dir() = File(app.filesDir, "linphone").apply { mkdirs() }

    /** Linphone's own files: settings, chats, keys. It puts its databases next to [dir] rather than in it. */
    fun files(ctx: Context): List<File> = (ctx.filesDir.listFiles()?.filter {
        it.isFile && (it.name.endsWith(".db") || ".db-" in it.name || ".sqlite3" in it.name)
    } ?: emptyList()) + File(ctx.filesDir, "linphone").walk().filter { it.isFile }

    /** Signs out and deletes the account and everything Linphone kept. */
    fun forget(ctx: Context) {
        app = ctx.applicationContext
        Store(app).setLinphone(null)
        if (!supported(app)) return
        h.post {
            // Says goodbye to the server first, so it stops sending things here.
            core?.defaultAccount?.let { a ->
                a.params = a.params.clone().apply { isRegisterEnabled = false }
                val until = System.currentTimeMillis() + 2000
                while (a.state != RegistrationState.Cleared && a.state != RegistrationState.None &&
                    a.state != RegistrationState.Failed && System.currentTimeMillis() < until) {
                    core?.iterate(); Thread.sleep(20)
                }
            }
            stopCore()
            files(app).forEach { it.delete() }
        }
    }

    private fun startCore(a: Store.LinphoneAccount) {
        LinphoneCard.load()
        val f = Factory.instance()
        f.loggingService.setLogLevel(LogLevel.Warning)
        // Linphone keeps chats and the password in files of its own; SmsMail never leaves those readable.
        val key = Store(app).linphoneFileKey()
        check(f.setVfsEncryption(2, key, key.size)) { "file encryption unavailable" } // 2 = AES-256-GCM
        f.setDataDir(dir().path)
        f.setConfigDir(dir().path)
        val config = f.createConfig(File(dir(), "settings").path)
        config.setInt("sip", "sip_port", -2); config.setInt("sip", "sip_tcp_port", -2); config.setInt("sip", "sip_tls_port", -2)
        config.setInt("sip", "use_ipv6", 1)
        config.setInt("sip", "use_cpim", 1)
        config.setInt("sip", "keepalive_period", 30_000)
        config.setInt("sip", "chat_messages_aggregation", 0)
        config.setInt("net", "mtu", 1300)
        // The SIM's call takes the phone's audio; Linphone must not pause or interfere because of it.
        config.setInt("audio", "android_disable_audio_focus_requests", 1)
        config.setInt("audio", "android_pause_calls_when_audio_focus_lost", 0)
        config.setInt("audio", "android_monitor_audio_devices", 0)
        config.setInt("sound", "disable_ringing", 1)

        val c = f.createCoreWithConfig(config, app)
        core = c
        account = a
        c.isAutoIterateEnabled = false
        c.setUserAgent("SmsMail", null)
        c.isPushNotificationEnabled = false
        c.isNativeRingingEnabled = false
        c.isVibrationOnIncomingCallEnabled = false
        c.ring = null
        c.ringback = null
        c.isVideoCaptureEnabled = false
        c.isVideoDisplayEnabled = false
        c.isEchoCancellationEnabled = false
        c.maxCalls = 3
        c.isKeepAliveEnabled = true
        c.addListener(listener)
        check(c.start() == 0) { "core did not start" }
        if (!LinphoneCard.attach(c)) problem = "Calls won't have sound: Linphone's sound card didn't load"

        iphone = f.createAddress("sip:" + a.iphone) ?: error("bad iPhone address")
        signIn(c, f, a)
        state = "Connecting"
        wake = (app.getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "smsmail:linphone").apply { setReferenceCounted(false) }
        // Asleep, this phone would miss replies and drop its connection. It is meant to stay on a charger.
        @SuppressLint("WakelockTimeout")
        wake?.acquire()
        h.removeCallbacks(turn)
        h.post(turn)
    }

    private fun signIn(c: Core, f: Factory, a: Store.LinphoneAccount) {
        val me = f.createAddress(a.address) ?: error("bad address")
        val old = c.accountList.firstOrNull { it.params.identityAddress?.weakEqual(me) == true }
        c.accountList.filter { it != old }.forEach { c.removeAccountWithData(it) }
        c.clearAllAuthInfo()
        c.addAuthInfo(f.createAuthInfo(a.user, null, a.password, null, null, a.domain.substringBefore(':')))
        val p = old?.params?.clone() ?: c.createAccountParams()
        p.identityAddress = me
        p.serverAddress = f.createAddress("sip:${a.domain};transport=tls")
        p.isRegisterEnabled = true
        p.expires = 3600
        p.isPublishEnabled = false
        p.pushNotificationAllowed = false
        p.isUnregisterAtStopEnabled = true
        p.isCpimInBasicChatRoomEnabled = true
        if (a.domain == LinphoneText.DOMAIN) {
            p.conferenceFactoryAddress = f.createAddress("sip:conference-factory@$DOMAIN")
            p.limeServerUrl = "https://lime.linphone.org/lime-server/lime-server.php"
            p.limeAlgo = "c25519"
            p.natPolicy = c.createNatPolicy().apply {
                stunServer = "stun.linphone.org"; isStunEnabled = true; isIceEnabled = true
            }
            c.isLimeX3DhEnabled = true
        }
        if (old != null) old.params = p else c.createAccount(p).let { c.addAccount(it); c.defaultAccount = it }
    }

    private const val DOMAIN = LinphoneText.DOMAIN

    private fun stopCore() {
        h.removeCallbacks(turn)
        endLeg()
        chats.clear()
        sending.toList().forEach { it.finish(false) }
        sending.clear()
        core?.let { c ->
            c.removeListener(listener)
            try { c.stop() } catch (e: Throwable) { Log.w(TAG, "stop: $e") }
        }
        core = null
        account = null
        iphone = null
        registered = false
        state = "Off"
        problem = null
        wake?.let { if (it.isHeld) it.release() }
        wake = null
    }

    /** Linphone does all its work in here, so it has to come round often: quickly while something is going on. */
    private val turn = object : Runnable {
        override fun run() {
            val c = core ?: return
            try { c.iterate() } catch (e: Throwable) { Log.e(TAG, "iterate", e) }
            val now = System.currentTimeMillis()
            sending.filter { now > it.deadline }.forEach { it.finish(false) }
            if (registered && retryAt in 1 until now) { retryAt = 0; pushQueue() }
            h.postDelayed(this, if (leg != null || sending.isNotEmpty()) 20 else 100)
        }
    }

    private val listener = object : CoreListenerStub() {
        override fun onAccountRegistrationStateChanged(core: Core, account: Account, s: RegistrationState, message: String) {
            Log.i(TAG, "registration $s $message")
            when (s) {
                RegistrationState.Ok -> {
                    val first = !registered
                    registered = true
                    state = "Connected"
                    if (first) { greet(); pushQueue() }
                }
                RegistrationState.Failed -> {
                    registered = false
                    state = when (account.error) {
                        Reason.Forbidden, Reason.Unauthorized, Reason.NotFound ->
                            "Sign-in refused: check SmsMail's username and password"
                        Reason.IOError, Reason.NoResponse, Reason.ServerTimeout -> "No connection to the Linphone server"
                        else -> "Not connected ($message)"
                    }
                }
                RegistrationState.Cleared, RegistrationState.None -> { registered = false; state = "Not connected" }
                RegistrationState.Progress -> if (!registered) state = "Connecting"
                else -> Unit // refreshing: still signed in
            }
        }

        override fun onCallStateChanged(core: Core, call: Call, s: Call.State, message: String) = onCall(call, s, message)

        override fun onDtmfReceived(core: Core, call: Call, dtmf: Int) {
            if (leg?.call == call) SimCalls.key(dtmf.toChar())
        }

        override fun onMessageReceived(core: Core, room: ChatRoom, m: ChatMessage) = onMessage(room, m)

        override fun onMessagesReceived(core: Core, room: ChatRoom, ms: Array<out ChatMessage>) =
            ms.forEach { onMessage(room, it) }

        override fun onMessageReceivedUnableDecrypt(core: Core, room: ChatRoom, m: ChatMessage) {
            if (iphone?.let { m.fromAddress.weakEqual(it) } != true) return
            say(chatOf(room) ?: control(), "⚠ That message could not be decrypted and was not sent. Please write it again.")
        }

        override fun onChatRoomStateChanged(core: Core, room: ChatRoom, s: ChatRoom.State) {
            val chat = chats.values.firstOrNull { it.room == room } ?: return
            when (s) {
                ChatRoom.State.Created -> {
                    room.identifier?.let { Store(app).setLinphoneChat(chat.key, Store.LinphoneChat(it, chat.number)) }
                    chat.ready()
                }
                ChatRoom.State.CreationFailed -> {
                    Log.w(TAG, "chat could not be created")
                    chat.room = null
                    sending.filter { it.chat === chat }.forEach { it.finish(false) }
                }
                ChatRoom.State.Terminated, ChatRoom.State.Deleted -> chat.room = null
                else -> Unit
            }
        }
    }

    // ---- chats ----

    private class Chat(val key: String, var number: String, var title: String) {
        var room: ChatRoom? = null

        /** Sends what was waiting for the chat to be made. */
        fun ready() = sending.filter { it.chat === this && it.message == null }.forEach { it.send() }
    }

    /** A message on its way to the iPhone. [done] is called once, with whether the server has it. */
    private class Outgoing(val chat: Chat, val text: String, val done: (Boolean) -> Unit) {
        val deadline = System.currentTimeMillis() + SEND_TIMEOUT_MS
        var message: ChatMessage? = null
        private var finished = false

        fun send() {
            val m = chat.room?.createMessageFromUtf8(text) ?: return finish(false)
            message = m
            m.addListener(object : ChatMessageListenerStub() {
                override fun onMsgStateChanged(message: ChatMessage, state: ChatMessage.State) {
                    when (state) {
                        ChatMessage.State.Delivered, ChatMessage.State.DeliveredToUser, ChatMessage.State.Displayed -> finish(true)
                        ChatMessage.State.NotDelivered -> {
                            Log.w(TAG, "message not delivered: ${message.errorInfo.reason} ${message.errorInfo.phrase}")
                            finish(false)
                        }
                        else -> Unit
                    }
                }
            })
            m.send()
        }

        fun finish(ok: Boolean) {
            if (finished) return
            finished = true
            sending -= this
            if (ok) problem = null
            else problem = "A message could not be delivered to the iPhone's Linphone"
            done(ok)
        }
    }

    // Used on [h] only.
    private val chats = HashMap<String, Chat>()
    private val sending = ArrayList<Outgoing>()

    private fun control() = chat(CONTROL, "", CONTROL_TITLE)

    /** The chat for a number, known or new. The room on the iPhone is made when the first message goes out. */
    private fun chatFor(number: String): Chat {
        if (number.startsWith(CONTROL_TITLE)) return control() // the app's own test message
        return chat(LinphoneText.chatKey(number), number, Contacts.nameFor(app, number) ?: number)
    }

    private fun chat(key: String, number: String, title: String): Chat {
        val c = chats.getOrPut(key) {
            Chat(key, number, title).also { c ->
                Store(app).linphoneChats()[key]?.let { saved -> c.room = core?.searchChatRoomByIdentifier(saved.id) }
            }
        }
        c.number = number
        c.title = title
        return c
    }

    /** The chat a message from the iPhone was written in; null if SmsMail didn't make it. */
    private fun chatOf(room: ChatRoom): Chat? {
        chats.values.firstOrNull { it.room == room }?.let { return it }
        val id = room.identifier ?: return null
        val (key, saved) = Store(app).linphoneChats().entries.firstOrNull { it.value.id == id } ?: return null
        return (if (key == CONTROL) control() else chat(key, saved.number, Contacts.nameFor(app, saved.number) ?: saved.number))
            .also { it.room = room }
    }

    private fun usable(r: ChatRoom): Boolean =
        // Deleting a chat on the iPhone leaves it; the next message then needs a new one.
        r.state == ChatRoom.State.Created && !r.isReadOnly && !r.hasBeenLeft() && r.nbParticipants > 0

    private fun say(chat: Chat, text: String, done: (Boolean) -> Unit = {}) {
        val c = core
        val to = iphone
        if (c == null || to == null) return done(false)
        val out = Outgoing(chat, text, done)
        sending += out
        val room = chat.room
        when {
            room != null && usable(room) -> {
                if (room.subjectUtf8 != chat.title) room.subjectUtf8 = chat.title // saved, renamed or removed since
                out.send()
            }
            room != null && room.state in setOf(ChatRoom.State.Instantiated, ChatRoom.State.CreationPending) -> Unit // sent by ready()
            else -> {
                chat.room = makeRoom(c, chat.title, to)
                val made = chat.room
                if (made == null) out.finish(false)
                else if (made.state == ChatRoom.State.Created) listener.onChatRoomStateChanged(c, made, made.state)
            }
        }
    }

    private fun makeRoom(c: Core, title: String, to: Address): ChatRoom? {
        val p = c.createConferenceParams(null)
        p.isChatEnabled = true
        p.isAudioEnabled = false
        p.isVideoEnabled = false
        p.isGroupEnabled = true // a group of two: that is what gives the chat a name of its own
        p.subjectUtf8 = title
        // End-to-end encrypted, so Linphone's server can't read the texts.
        p.securityLevel = if (account?.domain == DOMAIN) Conference.SecurityLevel.EndToEnd else Conference.SecurityLevel.None
        p.chatParams?.apply { backend = ChatRoom.Backend.FlexisipChat; ephemeralLifetime = 0 }
        return c.createChatRoom(p, arrayOf(to))
    }

    /** First sign-in with this pair of accounts: the SmsMail chat explains itself. */
    private fun greet() {
        if (Store(app).linphoneChats()[CONTROL] == null) say(control(), "SmsMail is connected.\n\n" + LinphoneText.HELP)
    }

    // ---- texts and alerts to the iPhone ----

    /** A new message in the queue that was claimed for Linphone (Queue.add). */
    fun push(ctx: Context, name: String) {
        app = ctx.applicationContext
        h.post { deliver(name) }
    }

    /** Everything that is waiting and nobody else is delivering. */
    private fun pushQueue() {
        for (name in Queue.names(app)) if (LanHub.claimForPush(name)) deliver(name)
    }

    private fun deliver(name: String) {
        val item = Queue.read(app, name)
        if (item == null) { LanHub.pushFinished(name); return } // LanHub drops unreadable files
        val late = System.currentTimeMillis() - item.time > 3 * 60_000L
        val text = when {
            item.isCall -> "📞 Call at ${clock(item.time)}"
            late -> "${item.text}\n\n(received ${clock(item.time)})"
            else -> item.text
        }
        say(chatFor(item.number), text.ifEmpty { "(empty message)" }) { ok ->
            if (ok) {
                Queue.delete(app, name)
                Store(app).success()
            }
            LanHub.pushFinished(name)
            if (!ok) {
                // Bark is the backup; without it, try again in a while.
                if (BarkPush.isOn(app)) BarkPush.flush(app) else retryAt = System.currentTimeMillis() + SEND_TIMEOUT_MS
            }
        }
    }

    private fun clock(t: Long) = SimpleDateFormat("HH:mm, d MMM", Locale.getDefault()).format(Date(t))

    // ---- texts from the iPhone ----

    private val handled = object : LinkedHashSet<String>() {
        override fun add(element: String): Boolean {
            if (size > 200) remove(first())
            return super.add(element)
        }
    }

    private fun onMessage(room: ChatRoom, m: ChatMessage) {
        if (m.isOutgoing) return
        if (iphone?.let { m.fromAddress.weakEqual(it) } != true) {
            Log.w(TAG, "ignored a message from another address")
            return
        }
        if (!handled.add(m.messageId ?: System.nanoTime().toString())) return
        val chat = chatOf(room) ?: control()
        val text = m.utf8Text ?: ""
        when {
            chat.key == CONTROL -> { room.markAsRead(); command(text) }
            text.isBlank() -> say(chat, "⚠ Only text can be sent as an SMS.")
            LinphoneText.isCallCommand(text) -> { room.markAsRead(); callOut(chat) }
            chat.key.startsWith("@") -> say(chat, "⚠ ${chat.title} is a name, not a number, so it can't receive texts.")
            else -> {
                val number = chat.number
                smsSender.execute {
                    val err = SmsDb.send(app, number, text)
                    h.post {
                        // "Read" on the iPhone means it went out.
                        if (err == null) room.markAsRead() else say(chat, "⚠ Not sent: $err")
                    }
                }
            }
        }
    }

    /** Something typed in the SmsMail chat. */
    private fun command(text: String) {
        val cmd = LinphoneText.command(text)
        val who = when (cmd) {
            is LinphoneText.Command.Call -> cmd.who
            is LinphoneText.Command.Open -> cmd.who
            LinphoneText.Command.Help -> return say(control(), LinphoneText.HELP)
        }
        val found = LinphoneText.phoneNumber(who)?.let { listOf(it to it) } ?: Contacts.find(app, who)
        when {
            found.isEmpty() -> say(control(), "No contact called \"$who\" on the SIM phone. Send a number instead.")
            found.size > 1 -> say(control(), "Which one? Send the number:\n" + found.joinToString("\n") { "${it.first}: ${it.second}" })
            cmd is LinphoneText.Command.Call -> callOut(chatFor(found[0].second))
            else -> say(chatFor(found[0].second), "Write here to text ${found[0].first}. Send \"call\" to call.")
        }
    }

    // ---- calls ----

    /** One call to the iPhone. [number] is the other side on the SIM; [test]: no SIM call behind it. */
    private class Leg(val call: Call, val chat: Chat?, val incoming: Boolean, val number: String, val test: Boolean) {
        @Volatile var answered = false
        /** We ended it ourselves, so its end is no news. */
        var ending = false
    }

    /** The SIM call that was last rung through, so a missed one is noted once. */
    private var rungFor = 0L

    /** From SimCalls. */
    override fun send(msg: JSONObject): Boolean {
        h.post {
            when (msg.optString("t")) {
                "call" -> onSimCall(msg)
                "callError" -> {
                    val l = leg
                    say(l?.chat ?: control(), "⚠ " + msg.optString("message"))
                    // Answering or dialling failed. (With the SIM's call up, only its sound did: leave it.)
                    if (l != null && !l.test && !SimCalls.ownedByPeer) endLeg()
                }
            }
        }
        return isConnected
    }

    private fun onSimCall(msg: JSONObject) {
        val since = msg.optLong("since")
        val number = msg.optString("number")
        when (msg.optString("state")) {
            "ringing" -> if (leg == null && since != rungFor) {
                rungFor = since
                val chat = chatFor(number)
                if (!ring(chat, incoming = true)) backup(number)
            }
            "active" -> if (msg.optString("audio") == CallBridge.MODE_NONE) {
                say(chatFor(number), "⚠ This call has no sound here. On the SIM phone, turn on call audio in SmsMail's settings.")
            }
            "elsewhere" -> { rungFor = 0; endLeg() } // answered on the SIM phone itself
            "missed" -> {
                endLeg()
                if (rungFor != 0L) say(chatFor(number), "📞 Missed call at ${clock(System.currentTimeMillis())}")
                rungFor = 0
            }
            "ended" -> { rungFor = 0; endLeg() }
        }
    }

    /** Calls the iPhone, showing [chat]'s name as the caller. False if that isn't possible now. */
    private fun ring(chat: Chat?, incoming: Boolean, test: Boolean = false): Boolean {
        val c = core ?: return false
        val a = account ?: return false
        val to = iphone ?: return false
        if (!registered || leg != null) return false
        val p = c.createCallParams(null) ?: return false
        p.isAudioEnabled = true
        p.isVideoEnabled = false
        p.mediaEncryption = MediaEncryption.SRTP
        p.fromHeader = LinphoneText.quoted(chat?.title ?: "SmsMail test") + " <${a.address}>"
        LinphoneCard.find(c)?.let { p.inputAudioDevice = it; p.outputAudioDevice = it }
        val call = c.inviteAddressWithParams(to, p) ?: return false
        leg = Leg(call, chat, incoming, chat?.number ?: "", test)
        Log.i(TAG, "ringing the iPhone")
        return true
    }

    /** "call" in a chat: rings the iPhone first, and dials once it is picked up. */
    private fun callOut(chat: Chat) {
        when {
            chat.key.startsWith("@") -> say(chat, "⚠ ${chat.title} is a name, not a number, so it can't be called.")
            leg != null -> say(chat, "⚠ There is a call already.")
            !CallControl.canDial(app) -> say(chat, "⚠ SmsMail has no permission to make calls on the SIM phone.")
            !ring(chat, incoming = false) -> say(chat, "⚠ Could not ring this iPhone.")
        }
    }

    private fun onCall(call: Call, s: Call.State, message: String) {
        val l = leg
        if (l == null || l.call != call) {
            // Calling SmsMail's own account can't be meant for anyone: say how it works, but only to the iPhone.
            if (s == Call.State.IncomingReceived || s == Call.State.PushIncomingReceived) {
                val known = iphone?.let { call.remoteAddress.weakEqual(it) } == true
                call.decline(Reason.Declined)
                if (known) say(control(), "To call someone, send \"call\" in their chat, or here: call 0123456789")
            }
            return
        }
        Log.i(TAG, "call $s $message")
        when (s) {
            Call.State.Connected, Call.State.StreamsRunning -> if (!l.answered) {
                l.answered = true
                problem = null
                LinphoneCard.clear()
                if (l.test) runTest(l) else {
                    carryVoice(l)
                    if (l.incoming) SimCalls.answer() else SimCalls.dial(l.number)
                }
            }
            Call.State.End, Call.State.Error, Call.State.Released -> {
                leg = null
                if (l.ending) return
                val reason = call.errorInfo.reason
                if (l.test) {
                    if (!l.answered) testResult?.invoke(when (reason) {
                        Reason.Declined, Reason.Busy, Reason.DoNotDisturb -> "It worked: the iPhone rang and the call was declined."
                        Reason.NotAnswered -> "Nobody answered on the iPhone."
                        Reason.NotFound -> "Linphone doesn't know the iPhone's address. Check it, and that Linphone is signed in there."
                        else -> "The iPhone could not be reached ($reason). Is Linphone signed in there?"
                    })
                    return
                }
                when {
                    l.answered -> SimCalls.hangUp()
                    !l.incoming -> Unit // the iPhone didn't take a call it asked for
                    reason == Reason.Declined -> { rungFor = 0; SimCalls.hangUp() } // not a missed call
                    reason == Reason.Busy || reason == Reason.NotAnswered || reason == Reason.DoNotDisturb -> Unit
                    else -> {
                        problem = "The iPhone could not be called ($reason)"
                        if (SimCalls.isRinging) backup(l.number)
                    }
                }
            }
            else -> Unit
        }
    }

    private fun endLeg() {
        val l = leg ?: return
        leg = null
        l.ending = true
        try { l.call.terminate() } catch (_: Throwable) { }
    }

    /** The iPhone can't ring now: at least show the call there. */
    private fun backup(number: String) {
        if (!BarkPush.isOn(app)) return
        rungFor = 0 // Bark turns its own alert into "Missed call"
        val name = Contacts.nameFor(app, number) ?: ""
        smsSender.execute {
            try { Queue.add(app, "CALL", number, System.currentTimeMillis(), name, viaLinphone = false) }
            catch (e: Exception) { Store(app).fail("Could not queue a call alert: ${e.javaClass.simpleName}") }
        }
    }

    /** The caller's voice, from the SIM's call to the iPhone. */
    override fun sendAudio(pcm: ByteArray) {
        if (leg?.answered == true) LinphoneCard.put(pcm)
    }

    /** The iPhone's voice, into the SIM's call. */
    private fun carryVoice(l: Leg) {
        Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
            while (leg === l) {
                val frame = ByteArray(AudioPipe.FRAME_BYTES)
                if (LinphoneCard.take(frame, 200)) SimCalls.audioFromPeer(frame)
            }
        }, "smsmail-linphone-voice").start()
    }

    // ---- tests from the settings screen ----

    /** Sends a line to the SmsMail chat. [result] gets what happened, on any thread. */
    fun testMessage(result: (String) -> Unit) {
        h.post {
            if (!registered) return@post result("Not sent. Linphone: $state")
            say(control(), "Test message. Texts will arrive in chats like this one.") { ok ->
                result(if (ok) "Sent. Look for the \"SmsMail\" chat in Linphone on the iPhone."
                    else "Not delivered. Check the iPhone's Linphone address, and that it is signed in.")
            }
        }
    }

    @Volatile private var testResult: ((String) -> Unit)? = null

    /** Rings the iPhone, then plays a soft chord to it for ten seconds and listens for its microphone. */
    fun testCall(result: (String) -> Unit) {
        h.post {
            if (!registered) return@post result("Not called. Linphone: $state")
            testResult = result
            if (!ring(null, incoming = false, test = true)) result("There is a call already")
        }
    }

    private fun runTest(l: Leg) {
        Thread({
            val tone = AudioPipe.Companion.Tone(doubleArrayOf(261.6, 329.6, 392.0), 2500)
            val heard = ByteArray(AudioPipe.FRAME_BYTES)
            var loudest = 0
            val start = System.nanoTime()
            for (i in 0 until 500) {
                if (leg !== l) break
                LinphoneCard.put(tone.next())
                if (LinphoneCard.take(heard, 0) && i > 50) loudest = maxOf(loudest, AudioPipe.rms(heard))
                val ahead = start + (i + 1) * 20_000_000L - System.nanoTime()
                if (ahead > 0) Thread.sleep(ahead / 1_000_000)
            }
            h.post { if (leg === l) endLeg() }
            testResult?.invoke("The iPhone answered. " +
                if (loudest > 300) "Its microphone was heard here." else "Nothing was heard from its microphone (was it quiet?).")
        }, "smsmail-linphone-test").start()
    }
}
