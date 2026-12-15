package app.smsmail

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import app.smsmail.Kit.T

/** Receiver: keypad and contacts for calling out through the SIM phone. */
class DialerActivity : Activity() {

    companion object {
        private const val EXTRA_NUMBER = "number"
        private const val PICK_CONTACT = 1

        fun intent(ctx: Context, number: String): Intent =
            Intent(ctx, DialerActivity::class.java).putExtra(EXTRA_NUMBER, number)

        val KEYS = listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "*", "0", "#")
        val LETTERS = listOf("", "ABC", "DEF", "GHI", "JKL", "MNO", "PQRS", "TUV", "WXYZ", "", "+", "")
    }

    private lateinit var ui: Kit
    private lateinit var numberField: EditText
    private var tones: ToneGenerator? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        ui = Kit.install(this)
        super.onCreate(savedInstanceState)
        title = "Phone"

        val bar = ui.TopBar("Phone", back = true)
        bar.action(Icons.CHAT, "Message") {
            val n = numberField.text.toString().trim()
            startActivity(ThreadActivity.intent(this, -1, n, ""))
        }

        val body = ui.col().apply { gravity = Gravity.CENTER_HORIZONTAL; setPadding(0, 0, 0, ui.dp(24)) }

        numberField = EditText(this).apply {
            ui.style(this, T.DISPLAY_S, ui.p.onSurface)
            gravity = Gravity.CENTER
            inputType = InputType.TYPE_CLASS_PHONE
            setSingleLine()
            setText(intent.getStringExtra(EXTRA_NUMBER) ?: "")
            hint = "Enter a number"
            setHintTextColor(Tone.alpha(ui.p.onSurfaceVariant, 0.6f))
            @Suppress("DEPRECATION")
            setBackgroundDrawable(null)
            highlightColor = Tone.alpha(ui.p.primary, 0.3f)
            if (Build.VERSION.SDK_INT >= 29) {
                textCursorDrawable = android.graphics.drawable.GradientDrawable().apply {
                    setColor(ui.p.primary); setSize(ui.dp(2), 1)
                }
            }
            // The keypad below types; the system keyboard only when tapped.
            if (Build.VERSION.SDK_INT >= 21) showSoftInputOnFocus = false
        }
        body.addView(android.view.View(this), ui.lp(Kit.MATCH, 0, 1f))
        body.addView(numberField, ui.lp(Kit.MATCH, Kit.WRAP, l = 24, r = 24, b = 24))
        body.addView(ui.keypad { key -> press(key) }, ui.lp(Kit.WRAP, Kit.WRAP, g = Gravity.CENTER_HORIZONTAL))

        // Contacts · Call · Delete, like the system dialer.
        val actions = ui.line(Gravity.CENTER)
        val contacts = ui.iconButton(Icons.CONTACTS, "Contacts") {
            try { startActivityForResult(Contacts.pickIntent(), PICK_CONTACT) } catch (_: Exception) {
                ui.snack("No contacts app")
            }
        }
        actions.addView(contacts, ui.lp(ui.dp(72), ui.dp(72), l = 12, r = 12))
        val call = ImageButton(this).apply {
            setImageDrawable(IconDrawable(Icons.CALL, ui.dp(28), android.graphics.Color.WHITE))
            scaleType = ImageView.ScaleType.CENTER
            @Suppress("DEPRECATION")
            setBackgroundDrawable(ui.pressable(ui.p.answer, android.graphics.Color.WHITE, radius = 28f).drawable)
            setPadding(0, 0, 0, 0)
            contentDescription = "Call"
            if (Build.VERSION.SDK_INT >= 21) elevation = ui.dpf(3f)
            setOnClickListener { call() }
        }
        ui.squish(call, 0.92f)
        actions.addView(call, ui.lp(ui.dp(96), ui.dp(72), l = 12, r = 12))
        val del = ui.iconButton(Icons.BACKSPACE, "Delete") {
            val t = numberField.text
            if (t.isNotEmpty()) t.delete(t.length - 1, t.length)
        }.apply { setOnLongClickListener { numberField.setText(""); true } }
        actions.addView(del, ui.lp(ui.dp(72), ui.dp(72), l = 12, r = 12))
        body.addView(actions, ui.lp(Kit.WRAP, Kit.WRAP, t = 12, g = Gravity.CENTER_HORIZONTAL))

        val page = ui.col()
        page.addView(bar.view, ui.lp())
        page.addView(body, ui.lp(Kit.MATCH, 0, 1f))
        ui.setContent(page)
        ui.enter(body, step = 30)
    }

    override fun onResume() {
        super.onResume()
        tones = try { ToneGenerator(AudioManager.STREAM_DTMF, 60) } catch (_: Exception) { null }
    }

    override fun onPause() {
        tones?.release(); tones = null
        super.onPause()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != PICK_CONTACT || resultCode != RESULT_OK) return
        Contacts.fromPick(this, data?.data)?.let { numberField.setText(it.second); numberField.setSelection(numberField.length()) }
    }

    private fun press(key: String) {
        val t = numberField.text
        val at = numberField.selectionStart.takeIf { it >= 0 && numberField.hasFocus() } ?: t.length
        t.insert(at, key)
        tones?.startTone(toneFor(key[0]), 120)
    }

    private fun call() {
        val err = CallManager.dial(this, numberField.text.toString())
        if (err != null) ui.snack(err)
    }
}

fun toneFor(c: Char): Int = when (c) {
    '0' -> ToneGenerator.TONE_DTMF_0; '1' -> ToneGenerator.TONE_DTMF_1; '2' -> ToneGenerator.TONE_DTMF_2
    '3' -> ToneGenerator.TONE_DTMF_3; '4' -> ToneGenerator.TONE_DTMF_4; '5' -> ToneGenerator.TONE_DTMF_5
    '6' -> ToneGenerator.TONE_DTMF_6; '7' -> ToneGenerator.TONE_DTMF_7; '8' -> ToneGenerator.TONE_DTMF_8
    '9' -> ToneGenerator.TONE_DTMF_9; '*' -> ToneGenerator.TONE_DTMF_S; '#' -> ToneGenerator.TONE_DTMF_P
    else -> ToneGenerator.TONE_DTMF_0
}
