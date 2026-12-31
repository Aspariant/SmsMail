package app.smsmail

import android.content.Context
import android.os.Build
import android.telephony.TelephonyManager
import org.json.JSONObject
import java.util.concurrent.Executors

/**
 * The phone that takes over the SIM phone's calls: the paired Android phone
 * (SenderHub), the Linphone app on an iPhone (LinphoneHub) or an iPhone with the
 * phone page open (WebHub). All speak the same JSON messages and carry the same audio frames (16 kHz mono PCM, 20 ms).
 */
interface CallPeer {
    val isConnected: Boolean
    fun send(msg: JSONObject): Boolean
    fun sendAudio(pcm: ByteArray)
}

/**
 * The SIM's call, as seen through PHONE_STATE broadcasts, relayed to whichever
 * phone is in use: SenderHub in "Paired Android phone" mode; in "iPhone" mode
 * LinphoneHub once Linphone is set up, otherwise WebHub (the phone page).
 *
 * Android only says IDLE / RINGING / OFFHOOK (no "remote party picked up" for
 * outgoing calls), so the other phone shows an outgoing call as connected once
 * it's dialling.
 */
object SimCalls {
    private lateinit var app: Context
    private val ctl = Executors.newSingleThreadExecutor()
    private val main = android.os.Handler(android.os.Looper.getMainLooper())

    @Volatile private var state = TelephonyManager.EXTRA_STATE_IDLE
    private var number = ""
    private var incoming = false
    /** The other phone answered or dialled this call, so it carries the audio. */
    @Volatile private var peerOwns = false
    private var answerRequested = false
    private var pendingDial: String? = null
    private var pendingDialAt = 0L
    private var since = 0L
    @Volatile private var pipe: AudioPipe? = null

    fun init(ctx: Context) {
        if (::app.isInitialized) return
        app = ctx.applicationContext
        ctl.execute { RootAudio.recover(app) }
    }

    private val peer: CallPeer get() = when {
        Store(app).isPairSender() -> SenderHub
        LinphoneHub.isActive(app) -> LinphoneHub
        else -> WebHub
    }

    /** The SIM is ringing right now. */
    val isRinging: Boolean get() = state == TelephonyManager.EXTRA_STATE_RINGING

    /** A call is in progress and the other phone is carrying it. */
    val ownedByPeer: Boolean get() = peerOwns && state == TelephonyManager.EXTRA_STATE_OFFHOOK

    /** What the SIM phone can do, for the other phone's screen. */
    fun statusJson(ctx: Context): JSONObject {
        init(ctx)
        return JSONObject().put("t", "status")
            .put("audio", CallBridge.mode(app))
            .put("canAnswer", CallControl.canAnswer(app))
            .put("canDial", CallControl.canDial(app))
            .put("canReadSms", SmsDb.canRead(app))
            .put("canSendSms", SmsDb.canSend(app))
            .put("android", Build.VERSION.SDK_INT)
            // Lets a page that was offline notice that its call ended meanwhile.
            .put("call", when (state) {
                TelephonyManager.EXTRA_STATE_RINGING -> "ringing"
                TelephonyManager.EXTRA_STATE_OFFHOOK -> "offhook"
                else -> "idle"
            })
    }

    /** From CallReceiver, on the main thread. Number may be null (not known yet). */
    fun onPhoneState(ctx: Context, newState: String, rawNumber: String?) {
        init(ctx)
        ctl.execute { handle(newState, rawNumber) }
    }

    private fun handle(newState: String, rawNumber: String?) {
        val num = rawNumber?.takeIf { it.isNotBlank() }
        val p = peer
        when (newState) {
            TelephonyManager.EXTRA_STATE_RINGING -> {
                if (state == TelephonyManager.EXTRA_STATE_OFFHOOK) return // call waiting: not relayed
                val upgraded = state == TelephonyManager.EXTRA_STATE_RINGING && number.isEmpty() && num != null
                if (state == TelephonyManager.EXTRA_STATE_RINGING && !upgraded) return
                if (state != TelephonyManager.EXTRA_STATE_RINGING) {
                    peerOwns = false; answerRequested = false; since = System.currentTimeMillis()
                }
                state = newState; incoming = true; number = num ?: number
                if (p.isConnected) sendCall("ringing")
                else if (!upgraded) queueMissedCall()
            }
            TelephonyManager.EXTRA_STATE_OFFHOOK -> {
                if (state == TelephonyManager.EXTRA_STATE_OFFHOOK) return
                val wasRinging = state == TelephonyManager.EXTRA_STATE_RINGING
                state = newState
                since = System.currentTimeMillis()
                if (wasRinging) {
                    BarkPush.ringEnded(app, answered = true)
                    peerOwns = answerRequested && p.isConnected
                } else {
                    incoming = false
                    val dial = pendingDial
                    peerOwns = dial != null && System.currentTimeMillis() - pendingDialAt < 20_000 && p.isConnected
                    number = if (peerOwns) dial!! else (num ?: "")
                    pendingDial = null
                }
                // Audio first, so "active" tells the other phone whether it can talk.
                if (peerOwns) startAudio()
                if (peerOwns) sendCall("active") else if (wasRinging) sendCall("elsewhere")
                if (peerOwns && RootAudio.current == RootAudio.Route.LISTEN_ONLY) {
                    error("You can hear the caller, but this SIM phone can't play your voice into the call")
                }
            }
            TelephonyManager.EXTRA_STATE_IDLE -> {
                if (state == TelephonyManager.EXTRA_STATE_IDLE) return
                val missed = state == TelephonyManager.EXTRA_STATE_RINGING
                if (missed) BarkPush.ringEnded(app, answered = false)
                state = newState
                stopAudio()
                sendCall(if (missed) "missed" else "ended")
                peerOwns = false; answerRequested = false
                number = ""
            }
        }
    }

    /**
     * Paired Android mode: the other phone is away, so the ring becomes a
     * missed-call alert it gets on reconnect. (In iPhone mode CallReceiver has
     * already queued the alert for the Shortcut.)
     */
    private fun queueMissedCall() {
        if (!Store(app).isPairSender()) return
        try {
            Queue.add(app, "CALL", number.ifEmpty { "Unknown" }, System.currentTimeMillis(),
                Contacts.nameFor(app, number) ?: "")
        } catch (_: Exception) { }
    }

    private fun sendCall(s: String) {
        peer.send(JSONObject().put("t", "call").put("state", s)
            .put("number", number.ifEmpty { "Unknown" })
            .put("name", Contacts.nameFor(app, number) ?: "")
            .put("incoming", incoming)
            .put("since", since)
            .put("audio", if (s == "active") (if (pipe != null) CallBridge.openMode() else CallBridge.MODE_NONE)
                          else CallBridge.mode(app)))
    }

    private fun error(text: String) {
        peer.send(JSONObject().put("t", "callError").put("message", text))
    }

    /** After a (re)connect: tell the other phone about a call already in progress. */
    fun resend() = ctl.execute {
        if (!::app.isInitialized) return@execute
        when (state) {
            TelephonyManager.EXTRA_STATE_RINGING -> sendCall("ringing")
            TelephonyManager.EXTRA_STATE_OFFHOOK -> sendCall(if (peerOwns) "active" else "elsewhere")
        }
    }

    fun answer() = ctl.execute {
        if (state != TelephonyManager.EXTRA_STATE_RINGING) return@execute
        answerRequested = true
        CallControl.answer(app)?.let { err ->
            answerRequested = false
            error(err)
            return@execute
        }
        if (RootAudio.isMediaTek) answerAgain(8)
    }

    /** MediaTek modems ignore an answer in the first second or two of ringing, so repeat it. */
    private fun answerAgain(left: Int) {
        main.postDelayed({
            ctl.execute {
                if (state != TelephonyManager.EXTRA_STATE_RINGING || !answerRequested || left == 0) return@execute
                CallControl.answer(app)
                answerAgain(left - 1)
            }
        }, 400)
    }

    fun hangUp() = ctl.execute {
        if (state == TelephonyManager.EXTRA_STATE_IDLE) {
            pendingDial = null
            return@execute
        }
        CallControl.hangUp(app)?.let { error(it) }
    }

    fun dial(n: String) = ctl.execute {
        if (state != TelephonyManager.EXTRA_STATE_IDLE) {
            error("The SIM phone is already in a call")
            return@execute
        }
        pendingDial = n; pendingDialAt = System.currentTimeMillis()
        CallControl.dial(app, n)?.let {
            pendingDial = null
            error(it)
        }
    }

    fun speaker(on: Boolean) = ctl.execute { CallControl.speaker(app, on) }

    fun audioFromPeer(pcm: ByteArray) {
        pipe?.play(pcm)
    }

    /** A keypad key pressed on the other phone during the call (LinphoneHub; the others send the tone as sound). */
    fun key(k: Char) {
        val p = pipe ?: return
        if (k in "0123456789*#") AudioPipe.dtmf(k).forEach { p.play(it) }
    }

    /** The other phone left: the conversation can't continue there, so put it back on the SIM phone. */
    fun peerGone() = ctl.execute {
        if (peerOwns) {
            stopAudio()
            peerOwns = false
        }
    }

    private fun startAudio() {
        if (pipe != null) return
        // No way to carry audio: the "active" message already says audio "none", so stay quiet.
        if (CallBridge.mode(app) == CallBridge.MODE_NONE) return
        CallAudioService.start(app, "Call relayed to your other phone")
        val p = peer
        pipe = CallBridge.open(app) { frame -> p.sendAudio(frame) }
        if (pipe == null) {
            CallAudioService.stop(app)
            error("The SIM phone can't carry call audio. Talk on the SIM phone.")
        }
    }

    private fun stopAudio() {
        val p = pipe ?: return
        pipe = null
        p.stop()
        CallBridge.close(app)
        CallAudioService.stop(app)
    }
}
