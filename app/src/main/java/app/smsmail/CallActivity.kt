package app.smsmail

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import app.smsmail.Kit.T

/** Receiver: incoming / outgoing / active call screen. Shows over the lock screen. */
class CallActivity : Activity(), CallManager.Listener {

    companion object {
        const val ACTION_ANSWER = "app.smsmail.ANSWER"
        /** From the "Call on your SIM phone" notification: pull the call here through the bridge. */
        const val ACTION_TAKE_OVER = "app.smsmail.TAKE_OVER"
        private const val MIC_REQUEST = 7

        fun intent(ctx: Context, action: String?): Intent =
            Intent(ctx, CallActivity::class.java).apply {
                if (action != null) this.action = action
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
    }

    /** Round in-call toggle with a label under it; filled while on. */
    private inner class Toggle(iconPath: String, label: String, onClick: () -> Unit) {
        private val icon = IconDrawable(iconPath, ui.dp(26), ui.p.onSurface)
        private val bg = ui.pressable(ui.p.surfaceContainerHighest, ui.p.onSurface, oval = true)
        private val name = label
        private var on: Boolean? = null
        val button = ImageButton(this@CallActivity).apply {
            setImageDrawable(icon)
            scaleType = ImageView.ScaleType.CENTER
            @Suppress("DEPRECATION")
            setBackgroundDrawable(bg.drawable)
            setPadding(0, 0, 0, 0)
            setOnClickListener { onClick() }
        }
        val view: LinearLayout = ui.col().apply {
            gravity = Gravity.CENTER_HORIZONTAL
            addView(button, ui.lp(ui.dp(68), ui.dp(68)))
            addView(ui.text(label, T.LABEL_M, ui.p.onSurfaceVariant).apply { gravity = Gravity.CENTER }, ui.lp(t = 8))
        }

        init { ui.squish(button, 0.92f); set(false, animate = false) }

        fun set(value: Boolean, animate: Boolean = true) {
            if (value == on) return
            on = value
            val fill = if (value) ui.p.primary else ui.p.surfaceContainerHighest
            if (animate) bg.animateFill(fill) else bg.setFill(fill)
            icon.setColor(if (value) ui.p.onPrimary else ui.p.onSurface)
            button.contentDescription = name + if (value) ", on" else ", off"
        }
    }

    private lateinit var ui: Kit
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var avatar: TextView
    private lateinit var nameView: TextView
    private lateinit var numberView: TextView
    private lateinit var stateView: TextView
    private lateinit var infoView: TextView
    private lateinit var ringingRow: LinearLayout
    private lateinit var activeRow: LinearLayout
    private lateinit var hangupBox: View
    private lateinit var mute: Toggle
    private lateinit var speaker: Toggle
    private lateinit var keypad: Toggle
    private lateinit var toPhoneBtn: Button
    private lateinit var keys: LinearLayout
    private var avatarFor: String? = null
    private var proximity: PowerManager.WakeLock? = null
    private var answerAfterMic = false

    private val tick = object : Runnable {
        override fun run() { render(); handler.postDelayed(this, 1000) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        ui = Kit.install(this, dark = true)
        super.onCreate(savedInstanceState)
        showOverLockScreen()
        title = "Call"
        val p = ui.p

        val body = ui.col().apply { gravity = Gravity.CENTER_HORIZONTAL; setPadding(ui.dp(24), ui.dp(48), ui.dp(24), ui.dp(32)) }

        // Who: avatar, name, number, state.
        avatar = ui.avatar("", 104)
        body.addView(avatar, ui.lp(ui.dp(104), ui.dp(104), b = 20, g = Gravity.CENTER_HORIZONTAL))
        nameView = ui.text("", T.HEADLINE_M, p.onSurface).apply { gravity = Gravity.CENTER }
        numberView = ui.text("", T.BODY_L, p.onSurfaceVariant).apply { gravity = Gravity.CENTER }
        stateView = ui.text("", T.TITLE_M, p.primary).apply { gravity = Gravity.CENTER }
        infoView = ui.text("", T.BODY_M, p.onSurfaceVariant).apply { gravity = Gravity.CENTER }
        body.addView(nameView, ui.lp())
        body.addView(numberView, ui.lp(t = 4))
        body.addView(stateView, ui.lp(t = 16))
        body.addView(infoView, ui.lp(t = 8, l = 8, r = 8))

        body.addView(View(this), ui.lp(Kit.MATCH, 0, 1f))

        keys = ui.keypad(keyColor = p.surfaceContainerHigh) { k ->
            CallManager.sendKey(k[0])
            stateView.text = (stateView.tag as? String ?: "") + k
            stateView.tag = stateView.text.toString()
        }.apply { visibility = View.GONE }
        body.addView(keys, ui.lp(Kit.WRAP, Kit.WRAP, t = 16, b = 8, g = Gravity.CENTER_HORIZONTAL))

        // Ringing: decline and answer, far apart like the system call screen.
        ringingRow = ui.line(Gravity.CENTER)
        ringingRow.addView(bigAction(Icons.CALL_END, "Decline", p.hangUp) { CallManager.decline(this) }, ui.lp(0, Kit.WRAP, 1f))
        ringingRow.addView(bigAction(Icons.CALL, "Answer", p.answer) { answer() }, ui.lp(0, Kit.WRAP, 1f))
        body.addView(ringingRow, ui.lp(t = 24))

        // In a call: mute, speaker, keypad.
        mute = Toggle(Icons.MIC_OFF, "Mute") { CallManager.toggleMute() }
        speaker = Toggle(Icons.SPEAKER, "Speaker") { CallManager.toggleSpeaker(); updateProximity() }
        keypad = Toggle(Icons.DIALPAD, "Keypad") {
            val show = keys.visibility != View.VISIBLE
            keys.visibility = if (show) View.VISIBLE else View.GONE
            stateView.tag = ""
            render()
        }
        activeRow = ui.line(Gravity.CENTER)
        for (t in listOf(mute, speaker, keypad)) activeRow.addView(t.view, ui.lp(0, Kit.WRAP, 1f))
        body.addView(activeRow, ui.lp(t = 16))

        // Call bridge only: put the call back on the SIM phone's own earpiece.
        toPhoneBtn = ui.button("Move call to the SIM phone", Kit.B.TONAL, Icons.PHONE) { CallManager.moveToPhone() }
        body.addView(toPhoneBtn, ui.lp(Kit.WRAP, Kit.WRAP, t = 16, g = Gravity.CENTER_HORIZONTAL))

        hangupBox = roundButton(Icons.CALL_END, "Hang up", p.hangUp, 88, 72) { CallManager.hangUp(this) }
        body.addView(hangupBox, ui.lp(ui.dp(88), ui.dp(72), t = 24, g = Gravity.CENTER_HORIZONTAL))

        val scroll = ScrollView(this).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            addView(body, FrameLayout.LayoutParams(Kit.MATCH, Kit.WRAP))
        }
        // A soft glow of the accent colour behind the caller, fading into the surface.
        val top = Tone.over(p.surface, p.primary, 0.16f)
        @Suppress("DEPRECATION")
        scroll.setBackgroundDrawable(GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(top, p.surface, p.surface)))
        ui.setContent(scroll)
        if (Build.VERSION.SDK_INT >= 21) window.statusBarColor = top
        ui.enter(body, step = 50)

        handleAction(intent)
    }

    /** 72dp round call button with a label under it. */
    private fun bigAction(iconPath: String, label: String, color: Int, onClick: () -> Unit): LinearLayout =
        ui.col().apply {
            gravity = Gravity.CENTER_HORIZONTAL
            addView(roundButton(iconPath, label, color, 72, 72, onClick), ui.lp(ui.dp(72), ui.dp(72)))
            addView(ui.text(label, T.LABEL_L, ui.p.onSurface).apply { gravity = Gravity.CENTER }, ui.lp(t = 10))
        }

    private fun roundButton(iconPath: String, desc: String, color: Int, w: Int, h: Int, onClick: () -> Unit): ImageButton =
        ImageButton(this).apply {
            setImageDrawable(IconDrawable(iconPath, ui.dp(30), Color.WHITE))
            scaleType = ImageView.ScaleType.CENTER
            @Suppress("DEPRECATION")
            setBackgroundDrawable(ui.pressable(color, Color.WHITE, radius = Math.min(w, h) / 2f).drawable)
            setPadding(0, 0, 0, 0)
            contentDescription = desc
            if (Build.VERSION.SDK_INT >= 21) elevation = ui.dpf(4f)
            setOnClickListener { onClick() }
            ui.squish(this, 0.92f)
        }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleAction(intent)
    }

    private fun handleAction(i: Intent?) {
        when (i?.action) {
            ACTION_ANSWER -> answer()
            ACTION_TAKE_OVER -> {
                i.action = null // not again on rotation
                if (Compat.hasRuntimePermissions && !Compat.hasPermission(this, Manifest.permission.RECORD_AUDIO)) {
                    requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), MIC_REQUEST)
                }
                CallManager.takeOver(this)?.let { Ui.toast(this, it); if (CallManager.state == CallManager.State.IDLE) finish() }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        CallManager.addListener(this)
        handler.post(tick)
        updateProximity()
    }

    override fun onPause() {
        CallManager.removeListener(this)
        handler.removeCallbacks(tick)
        releaseProximity()
        super.onPause()
    }

    override fun onCallChanged() {
        render()
        updateProximity()
    }

    private fun answer() {
        if (CallManager.state != CallManager.State.RINGING) return
        if (Compat.hasRuntimePermissions && !Compat.hasPermission(this, Manifest.permission.RECORD_AUDIO)) {
            answerAfterMic = true
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), MIC_REQUEST)
            return
        }
        CallManager.answer(this)
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, perms, results)
        if (code == MIC_REQUEST && answerAfterMic) {
            answerAfterMic = false
            CallManager.answer(this) // without the mic the caller still can't hear you, but you hear them
        }
    }

    private fun render() {
        val cm = CallManager
        if (cm.state == CallManager.State.IDLE) { finish(); return }
        val who = cm.who.ifEmpty { "Unknown" }
        nameView.text = who
        if (avatarFor != cm.name) { avatarFor = cm.name; ui.bindAvatar(avatar, cm.name, 104) }
        numberView.text = if (cm.name.isNotEmpty()) cm.number else ""
        numberView.visibility = if (numberView.text.isEmpty()) View.GONE else View.VISIBLE
        if (stateView.tag == null || keys.visibility != View.VISIBLE) {
            stateView.text = when (cm.state) {
                CallManager.State.RINGING -> "Incoming call on your SIM phone"
                CallManager.State.DIALING -> "Calling…"
                CallManager.State.ACTIVE -> elapsed(cm.activeSince)
                CallManager.State.ENDED -> cm.message
                CallManager.State.IDLE -> ""
            }
        }
        infoView.text = if (cm.state == CallManager.State.ENDED) "" else cm.message.ifEmpty {
            if (cm.state == CallManager.State.RINGING && cm.audioMode == CallBridge.MODE_NONE)
                "The SIM phone can't relay call audio, so you'd talk on the SIM phone." else ""
        }
        infoView.visibility = if (infoView.text.isEmpty()) View.GONE else View.VISIBLE
        ringingRow.visibility = if (cm.state == CallManager.State.RINGING) View.VISIBLE else View.GONE
        val inCall = cm.state == CallManager.State.ACTIVE || cm.state == CallManager.State.DIALING
        activeRow.visibility = if (inCall) View.VISIBLE else View.GONE
        hangupBox.visibility = if (inCall) View.VISIBLE else View.GONE
        toPhoneBtn.visibility = if (cm.canMoveToPhone) View.VISIBLE else View.GONE
        if (!inCall) keys.visibility = View.GONE
        // The keypad needs the room the avatar takes.
        avatar.visibility = if (keys.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        mute.set(cm.muted)
        speaker.set(cm.speaker)
        keypad.set(keys.visibility == View.VISIBLE)
    }

    private fun elapsed(since: Long): String {
        val s = ((System.currentTimeMillis() - since) / 1000).coerceAtLeast(0)
        return "%d:%02d".format(s / 60, s % 60)
    }

    @Suppress("DEPRECATION")
    private fun showOverLockScreen() {
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }
        window.addFlags(
            WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        )
    }

    /** Screen off when the phone is at your ear (not on speaker). */
    private fun updateProximity() {
        val want = CallManager.state == CallManager.State.ACTIVE && !CallManager.speaker
        if (!want) { releaseProximity(); return }
        if (proximity != null || Build.VERSION.SDK_INT < 21) return
        try {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            if (pm.isWakeLockLevelSupported(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK)) {
                proximity = pm.newWakeLock(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK, "smsmail:proximity")
                    .apply { acquire(4 * 60 * 60 * 1000L) }
            }
        } catch (_: Exception) { }
    }

    private fun releaseProximity() {
        proximity?.let { if (it.isHeld) it.release() }
        proximity = null
    }
}
