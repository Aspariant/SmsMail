package app.smsmail

import android.Manifest
import android.annotation.TargetApi
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.media.MediaRecorder
import android.media.Ringtone
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Vibrator
import android.telecom.CallAudioState
import android.telecom.Connection
import android.telecom.ConnectionRequest
import android.telecom.ConnectionService
import android.telecom.DisconnectCause
import android.telecom.PhoneAccount
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import org.json.JSONObject

/**
 * The receiver's view of the SIM phone's call: one call at a time.
 * All methods run on the main thread.
 *
 * On Android 8+ the call is also registered with Android as a self-managed
 * ("VoIP") call, like WhatsApp or Signal calls: Bluetooth headsets, car
 * kits and the system's call-handling all treat it as a real call. On older
 * versions SmsMail handles the ringing and audio itself.
 */
object CallManager {

    enum class State { IDLE, RINGING, DIALING, ACTIVE, ENDED }

    /** Where a call's messages and audio come from: the SIM phone's app, or the ESP32 call bridge. */
    enum class Via { APP, BRIDGE }

    fun interface Listener { fun onCallChanged() }

    private val main = Handler(Looper.getMainLooper())
    private val listeners = ArrayList<Listener>()

    var state = State.IDLE; private set
    var number = ""; private set
    var name = ""; private set
    var incoming = false; private set
    /** When the call became active here (for the timer). */
    var activeSince = 0L; private set
    /** Info line for the call screen: errors, "Answered on the SIM phone"… */
    var message = ""; private set
    /** SIM phone audio mode: "system", "speaker" or "none" (see CallBridge). */
    var audioMode = CallBridge.MODE_NONE; private set
    var muted = false; private set
    var speaker = false; private set
    /** The link carrying the current call. Each call stays on the link it started on. */
    @Volatile var via = Via.APP; private set
    /** A call is going on the SIM phone itself, which the bridge can hand to us ("Take over"). */
    var phoneCallNumber: String? = null; private set
    private var takingOver = false
    /** The bridge link dropped mid-call; the bridge holds the call ~15 s for us to come back. */
    private var reconnecting = false
    private val reconnectTimeout = Runnable {
        if (reconnecting) end("Lost the call bridge: the call stays on the SIM phone")
    }

    private var answeredHere = false
    private var pipe: AudioPipe? = null
    private var ringtone: Ringtone? = null
    private var uiShown = false
    private var connection: Any? = null // RelayConnection on Android 8+
    private lateinit var app: Context

    fun addListener(l: Listener) { listeners += l }
    fun removeListener(l: Listener) { listeners -= l }
    private fun changed() = listeners.toList().forEach { it.onCallChanged() }

    val who: String get() = name.ifEmpty { number }

    // ---- from the SIM phone ----

    fun onRemote(ctx: Context, msg: JSONObject, from: Via) {
        app = ctx.applicationContext
        val s = msg.optString("state")
        if (from == Via.BRIDGE) trackPhoneCall(s, msg)
        if (state == State.IDLE || state == State.ENDED) {
            // With the bridge in charge, the SIM phone app's copy of the same call is ignored.
            if (from == Via.APP && BridgeHub.handlesCalls) return
            if (s == "ringing" || s == "active") via = from
        } else if (from != via) {
            return
        }
        audioMode = msg.optString("audio", audioMode)
        when (s) {
            "ringing" -> {
                if (state == State.RINGING) {
                    // Number arrived late: update the screen.
                    number = msg.optString("number"); name = displayName(msg); changed(); return
                }
                if (state != State.IDLE && state != State.ENDED) return
                main.removeCallbacksAndMessages(null)
                reset()
                state = State.RINGING
                incoming = true
                number = msg.optString("number")
                name = displayName(msg)
                startRinging()
            }
            "active" -> {
                if (state != State.RINGING && state != State.DIALING) {
                    // Reconnected in the middle of a call we were carrying.
                    if (state != State.ACTIVE) { number = msg.optString("number"); name = displayName(msg); incoming = msg.optBoolean("incoming") }
                }
                stopRinging()
                takingOver = false
                if (reconnecting) {
                    reconnecting = false
                    main.removeCallbacks(reconnectTimeout)
                    message = ""
                }
                if (state != State.ACTIVE) {
                    val wasIdle = state == State.IDLE || state == State.ENDED
                    state = State.ACTIVE
                    activeSince = System.currentTimeMillis()
                    message = if (audioMode == CallBridge.MODE_NONE) "The SIM phone can't relay audio: talk on the SIM phone" else ""
                    if (Build.VERSION.SDK_INT >= 26) Telecom.setActive(connection)
                    startAudio()
                    if (wasIdle) try {
                        app.startActivity(CallActivity.intent(app, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    } catch (_: Exception) { }
                }
            }
            "elsewhere" -> end(when {
                takingOver -> "Couldn't take over the call"
                reconnecting -> "Lost the call bridge: the call stays on the SIM phone"
                state == State.ACTIVE -> "Moved to the SIM phone"
                else -> "Answered on the SIM phone"
            })
            "missed" -> {
                if (state == State.RINGING) {
                    ReceiverNotify.missedCall(app, number, name, System.currentTimeMillis())
                    end("Missed call")
                } else end("Call ended")
            }
            "ended" -> end("Call ended")
        }
        changed()
    }

    fun onRemoteError(ctx: Context, text: String, from: Via) {
        app = ctx.applicationContext
        val idle = state == State.IDLE || state == State.ENDED
        if (if (idle) from == Via.APP && BridgeHub.handlesCalls else from != via) return
        message = text
        if (state == State.DIALING) end(text)
        changed()
    }

    /** Call audio from either link; network thread. Only the call's own link is played. */
    fun audioFrom(from: Via, pcm: ByteArray) {
        if (from == via) pipe?.play(pcm)
    }

    /** [frames] of 20 ms went missing on the way: the player fills them in. */
    fun audioLost(from: Via, frames: Int) {
        if (from == via) pipe?.lost(frames)
    }

    /** The bridge's status after a reconnect: the call we were waiting for may be over. */
    fun bridgeStatus(msg: JSONObject) {
        if (reconnecting && via == Via.BRIDGE && msg.optString("call") == "idle") end("Call ended")
    }

    /**
     * The link carrying calls is gone. [mayReturn]: the bridge link dropped
     * (not the SIM phone's Bluetooth), and the bridge holds a call it was
     * carrying for us for a moment, so wait for the reconnect.
     */
    fun linkLost(ctx: Context, from: Via, mayReturn: Boolean = false) {
        app = ctx.applicationContext
        if (from == Via.BRIDGE) clearPhoneCall()
        if (from != via) return
        if (mayReturn && from == Via.BRIDGE && !takingOver && (state == State.ACTIVE || state == State.DIALING)) {
            if (!reconnecting) {
                reconnecting = true
                message = "Reconnecting to the call bridge…"
                main.postDelayed(reconnectTimeout, 16_000)
                changed()
            }
            return
        }
        if (state == State.RINGING || state == State.DIALING || state == State.ACTIVE) {
            end(if (from == Via.BRIDGE) "Lost the call bridge: the call stays on the SIM phone"
                else "Lost the connection to the SIM phone")
        }
    }

    /** The bridge's view of a call on the SIM phone itself, for "Take over". */
    private fun trackPhoneCall(s: String, msg: JSONObject) {
        when (s) {
            "elsewhere" -> {
                phoneCallNumber = msg.optString("number")
                val n = phoneCallNumber ?: ""
                ReceiverNotify.showOnPhone(app, Contacts.nameFor(app, n) ?: n)
            }
            "ringing", "active", "ended", "missed" -> clearPhoneCall()
        }
    }

    private fun clearPhoneCall() {
        if (phoneCallNumber == null) return
        phoneCallNumber = null
        ReceiverNotify.cancelOnPhone(app)
        changed()
    }

    /** Sends a call command over the link carrying the call. */
    private fun send(msg: JSONObject): Boolean =
        if (via == Via.BRIDGE) BridgeHub.send(msg) else ReceiverHub.send(msg)

    private fun displayName(msg: JSONObject): String =
        msg.optString("name").ifEmpty { Contacts.nameFor(app, msg.optString("number")) ?: "" }

    // ---- from the user ----

    fun answer(ctx: Context) {
        app = ctx.applicationContext
        if (state != State.RINGING || answeredHere) return
        answeredHere = true
        stopRinging()
        message = "Connecting…"
        if (!send(JSONObject().put("t", "answer"))) end("Not connected to the SIM phone")
        changed()
    }

    fun decline(ctx: Context) {
        app = ctx.applicationContext
        if (state != State.RINGING) return
        send(JSONObject().put("t", "decline"))
        end("Declined")
    }

    fun hangUp(ctx: Context) {
        app = ctx.applicationContext
        if (state == State.IDLE || state == State.ENDED) return
        send(JSONObject().put("t", "hangup"))
        end("Call ended")
    }

    /** Places a call through the SIM phone. Returns an error to show, or null. */
    fun dial(ctx: Context, rawNumber: String): String? {
        app = ctx.applicationContext
        val n = rawNumber.filter { it.isDigit() || it in "+*#," }
        if (n.isEmpty()) return "Enter a number"
        if (state != State.IDLE && state != State.ENDED) return "Already in a call"
        val bridge = BridgeHub.handlesCalls
        if (!bridge) {
            if (!ReceiverHub.isConnected) return "Not connected to your SIM phone"
            if (ReceiverHub.senderStatus.has("canDial") && !ReceiverHub.senderStatus.optBoolean("canDial")) {
                return "The SIM phone needs the Phone permission to make calls"
            }
        }
        main.removeCallbacksAndMessages(null)
        reset()
        via = if (bridge) Via.BRIDGE else Via.APP
        state = State.DIALING
        incoming = false
        number = n
        name = Contacts.nameFor(app, n) ?: ""
        message = "Calling through your SIM phone…"
        send(JSONObject().put("t", "dial").put("number", n))
        if (Build.VERSION.SDK_INT >= 26) Telecom.placeOutgoing(app, n)
        app.startActivity(CallActivity.intent(app, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        changed()
        return null
    }

    fun toggleMute() {
        if (state == State.IDLE || state == State.ENDED) return
        muted = !muted
        pipe?.muted = muted
        changed()
    }

    fun toggleSpeaker() {
        if (state == State.IDLE || state == State.ENDED) return
        speaker = !speaker
        if (Build.VERSION.SDK_INT >= 26 && connection != null) Telecom.route(connection, speaker)
        else {
            @Suppress("DEPRECATION")
            (app.getSystemService(Context.AUDIO_SERVICE) as AudioManager).isSpeakerphoneOn = speaker
        }
        changed()
    }

    fun sendKey(c: Char) {
        // The bridge has the SIM phone send a real keypad tone (AT+VTS); otherwise mix one into our audio.
        if (via == Via.BRIDGE) send(JSONObject().put("t", "dtmf").put("key", c.toString()))
        else pipe?.sendKey(c)
    }

    /** A bridge call is on this phone: hand it back to the SIM phone. */
    val canMoveToPhone: Boolean get() = via == Via.BRIDGE && state == State.ACTIVE

    fun moveToPhone() {
        if (canMoveToPhone) send(JSONObject().put("t", "audio").put("on", false))
    }

    /** Pulls a call that's on the SIM phone over to this phone, through the bridge. */
    fun takeOver(ctx: Context): String? {
        app = ctx.applicationContext
        val n = phoneCallNumber ?: return "There's no call on the SIM phone"
        if (!BridgeHub.handlesCalls) return "The call bridge isn't connected"
        if (state != State.IDLE && state != State.ENDED) return null
        main.removeCallbacksAndMessages(null)
        reset()
        via = Via.BRIDGE
        state = State.DIALING
        incoming = false
        number = n
        name = Contacts.nameFor(app, n) ?: ""
        message = "Taking over the call…"
        takingOver = true
        BridgeHub.send(JSONObject().put("t", "audio").put("on", true))
        main.postDelayed({ if (takingOver && state == State.DIALING) end("Couldn't take over the call") }, 6000)
        changed()
        return null
    }

    // ---- ringing ----

    private fun startRinging() {
        uiShown = false
        if (Build.VERSION.SDK_INT >= 26 && Telecom.addIncoming(app, number)) {
            // Android calls showIncomingUi(); if it doesn't (e.g. it refused), do it ourselves.
            main.postDelayed({ if (state == State.RINGING && !uiShown) showIncomingUi() }, 2500)
        } else {
            showIncomingUi()
        }
    }

    /** Ringtone, vibration and the full-screen call notification. */
    fun showIncomingUi() {
        if (state != State.RINGING || uiShown) return
        uiShown = true
        ReceiverNotify.showRinging(app, who, number)
        try {
            val am = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            if (am.ringerMode == AudioManager.RINGER_MODE_NORMAL) {
                ringtone = RingtoneManager.getRingtone(app, RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE))
                    ?.also { it.play() }
            }
            if (am.ringerMode != AudioManager.RINGER_MODE_SILENT) {
                @Suppress("DEPRECATION")
                (app.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator)?.vibrate(longArrayOf(0, 1000, 1000), 0)
            }
        } catch (_: Exception) { }
        // Unlocked and in use: open the call screen straight away (allowed while our notification is shown).
        try {
            app.startActivity(CallActivity.intent(app, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) { }
    }

    private fun stopRinging() {
        try { ringtone?.stop() } catch (_: Exception) { }
        ringtone = null
        try {
            (app.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator)?.cancel()
        } catch (_: Exception) { }
        ReceiverNotify.cancelRinging(app)
    }

    // ---- audio ----

    private fun startAudio() {
        if (pipe != null || audioMode == CallBridge.MODE_NONE) return
        if (!Compat.hasPermission(app, Manifest.permission.RECORD_AUDIO)) {
            message = "Allow the microphone for SmsMail to talk from this phone"
            return
        }
        CallAudioService.start(app, if (who.isNotEmpty()) "Call with $who" else "Call in progress")
        val am = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        if (connection == null) am.mode = AudioManager.MODE_IN_COMMUNICATION
        val rec = AudioPipe.newRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
            ?: AudioPipe.newRecord(MediaRecorder.AudioSource.MIC)
        val track = AudioPipe.newVoiceTrack()
        if (rec == null || track == null) {
            rec?.release(); track?.release()
            message = "This phone's microphone is busy"
            return
        }
        val out: (ByteArray) -> Unit = if (via == Via.BRIDGE) { pcm -> BridgeHub.sendAudio(pcm) } else { pcm -> ReceiverHub.sendAudio(pcm) }
        // Bridge calls arrive at telephone level, often quiet: level them up.
        pipe = AudioPipe(rec, track, out, boost = via == Via.BRIDGE).also { it.muted = muted; it.start() }
    }

    private fun stopAudio() {
        pipe?.stop()
        pipe = null
        CallAudioService.stop(app)
        try {
            val am = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            if (connection == null) {
                @Suppress("DEPRECATION")
                am.isSpeakerphoneOn = false
                am.mode = AudioManager.MODE_NORMAL
            }
        } catch (_: Exception) { }
    }

    // ---- ending ----

    private fun end(reason: String) {
        if (state == State.IDLE || state == State.ENDED) return
        reconnecting = false
        main.removeCallbacks(reconnectTimeout)
        stopRinging()
        stopAudio()
        if (Build.VERSION.SDK_INT >= 26) Telecom.disconnect(connection, reason)
        connection = null
        state = State.ENDED
        message = reason
        changed()
        main.postDelayed({
            if (state == State.ENDED) { reset(); changed() }
        }, 2500)
    }

    private fun reset() {
        state = State.IDLE
        number = ""; name = ""; message = ""
        answeredHere = false; muted = false; speaker = false; takingOver = false; reconnecting = false
        activeSince = 0L
        uiShown = false
    }

    // ---- Android Telecom (self-managed calls, Android 8+) ----

    @TargetApi(26)
    object Telecom {
        private const val ACCOUNT_ID = "smsmail_relay"

        fun handle(ctx: Context) = PhoneAccountHandle(ComponentName(ctx, RelayConnectionService::class.java), ACCOUNT_ID)

        private fun telecom(ctx: Context) = ctx.getSystemService(Context.TELECOM_SERVICE) as TelecomManager

        private fun register(ctx: Context): Boolean = try {
            telecom(ctx).registerPhoneAccount(
                PhoneAccount.builder(handle(ctx), "SmsMail (SIM phone)")
                    .setCapabilities(PhoneAccount.CAPABILITY_SELF_MANAGED)
                    .addSupportedUriScheme(PhoneAccount.SCHEME_TEL)
                    .build()
            )
            true
        } catch (_: Exception) {
            false
        }

        fun addIncoming(ctx: Context, number: String): Boolean {
            if (!Compat.hasPermission(ctx, Manifest.permission.MANAGE_OWN_CALLS) || !register(ctx)) return false
            return try {
                val tm = telecom(ctx)
                if (!tm.isIncomingCallPermitted(handle(ctx))) return false
                tm.addNewIncomingCall(handle(ctx), Bundle().apply {
                    putParcelable(TelecomManager.EXTRA_INCOMING_CALL_ADDRESS, Uri.fromParts("tel", number, null))
                })
                true
            } catch (_: Exception) {
                false
            }
        }

        fun placeOutgoing(ctx: Context, number: String) {
            if (!Compat.hasPermission(ctx, Manifest.permission.MANAGE_OWN_CALLS) || !register(ctx)) return
            try {
                val tm = telecom(ctx)
                if (!tm.isOutgoingCallPermitted(handle(ctx))) return
                @Suppress("MissingPermission")
                tm.placeCall(Uri.fromParts("tel", number, null), Bundle().apply {
                    putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, handle(ctx))
                })
            } catch (_: Exception) { }
        }

        fun attach(c: RelayConnection) { CallManager.connection = c }

        fun setActive(c: Any?) { (c as? RelayConnection)?.setActive() }

        fun route(c: Any?, speakerOn: Boolean) {
            (c as? RelayConnection)?.setAudioRoute(if (speakerOn) CallAudioState.ROUTE_SPEAKER else CallAudioState.ROUTE_WIRED_OR_EARPIECE)
        }

        fun disconnect(c: Any?, reason: String) {
            val conn = c as? RelayConnection ?: return
            conn.ending = true
            try {
                conn.setDisconnected(DisconnectCause(DisconnectCause.REMOTE, reason))
                conn.destroy()
            } catch (_: Exception) { }
        }
    }
}

/** The receiver's call as Android sees it. Every user action goes back to CallManager. */
@TargetApi(26)
class RelayConnection(private val ctx: Context) : Connection() {
    var ending = false

    init {
        connectionProperties = PROPERTY_SELF_MANAGED
        connectionCapabilities = CAPABILITY_MUTE
        audioModeIsVoip = true
    }

    override fun onShowIncomingCallUi() = CallManager.showIncomingUi()
    override fun onAnswer() = CallManager.answer(ctx)
    override fun onAnswer(videoState: Int) = CallManager.answer(ctx)
    override fun onReject() = CallManager.decline(ctx)
    override fun onDisconnect() { if (!ending) CallManager.hangUp(ctx) }
    override fun onAbort() { if (!ending) CallManager.hangUp(ctx) }
}

@TargetApi(26)
class RelayConnectionService : ConnectionService() {
    override fun onCreateIncomingConnection(acct: PhoneAccountHandle?, req: ConnectionRequest?): Connection {
        val c = RelayConnection(applicationContext)
        c.setAddress(req?.address ?: Uri.fromParts("tel", CallManager.number, null), TelecomManager.PRESENTATION_ALLOWED)
        if (CallManager.name.isNotEmpty()) c.setCallerDisplayName(CallManager.name, TelecomManager.PRESENTATION_ALLOWED)
        c.setRinging()
        CallManager.Telecom.attach(c)
        return c
    }

    override fun onCreateOutgoingConnection(acct: PhoneAccountHandle?, req: ConnectionRequest?): Connection {
        val c = RelayConnection(applicationContext)
        c.setAddress(req?.address, TelecomManager.PRESENTATION_ALLOWED)
        c.setDialing()
        CallManager.Telecom.attach(c)
        // The SIM phone may already have confirmed the call.
        if (CallManager.state == CallManager.State.ACTIVE) c.setActive()
        return c
    }

    override fun onCreateIncomingConnectionFailed(acct: PhoneAccountHandle?, req: ConnectionRequest?) {
        CallManager.showIncomingUi()
    }
}

/** "Decline" button on the incoming-call notification. */
class CallActionReceiver : BroadcastReceiver() {
    companion object {
        const val DECLINE = "app.smsmail.DECLINE"
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == DECLINE) CallManager.decline(context)
    }
}
