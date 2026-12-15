package app.smsmail

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import app.smsmail.Kit.I
import app.smsmail.Kit.T
import org.json.JSONObject

/** Receiver: one conversation, or a new message when started without a number. */
class ThreadActivity : Activity(), ReceiverHub.Listener {

    companion object {
        private const val EXTRA_THREAD = "thread"
        private const val EXTRA_NUMBER = "number"
        private const val EXTRA_NAME = "name"
        private const val PICK_CONTACT = 1

        fun intent(ctx: Context, thread: Long, number: String, name: String): Intent =
            Intent(ctx, ThreadActivity::class.java)
                .putExtra(EXTRA_THREAD, thread)
                .putExtra(EXTRA_NUMBER, number)
                .putExtra(EXTRA_NAME, name)
    }

    private lateinit var store: Store
    private lateinit var ui: Kit
    private var thread = -1L
    private var number = ""
    private var name = ""
    private var items: List<JSONObject> = emptyList()
    private lateinit var list: ListView
    private lateinit var input: EditText
    private lateinit var sendBtn: ImageButton
    private lateinit var toRow: LinearLayout
    private lateinit var toField: Kit.Field
    private lateinit var header: TextView
    private lateinit var headerSub: TextView
    private lateinit var avatar: TextView
    private lateinit var status: TextView
    private val adapter = Adapter()
    private var sending = false

    override fun onCreate(savedInstanceState: Bundle?) {
        store = Store(this)
        ui = Kit.install(this)
        super.onCreate(savedInstanceState)
        thread = intent.getLongExtra(EXTRA_THREAD, -1)
        number = intent.getStringExtra(EXTRA_NUMBER) ?: ""
        name = intent.getStringExtra(EXTRA_NAME) ?: ""

        val bar = ui.TopBar("", back = true)
        bar.titleBox.removeAllViews()
        avatar = TextView(this)
        bar.titleBox.addView(avatar, ui.lp(ui.dp(40), ui.dp(40), r = 12))
        val names = ui.col()
        header = ui.text("", T.TITLE_M).apply { setSingleLine(); ellipsize = TextUtils.TruncateAt.END }
        headerSub = ui.text("", T.BODY_S, ui.p.onSurfaceVariant).apply { setSingleLine() }
        names.addView(header, ui.lp())
        names.addView(headerSub, ui.lp())
        bar.titleBox.addView(names, ui.lp(0, Kit.WRAP, 1f))
        bar.action(Icons.CALL, "Call") {
            val n = currentNumber() ?: return@action
            CallManager.dial(this, n)?.let { ui.snack(it) }
        }

        // "To" row, only for a new message.
        toRow = ui.line(Gravity.CENTER_VERTICAL).apply { setPadding(ui.dp(16), 0, ui.dp(8), ui.dp(8)) }
        toField = ui.Field("To: phone number", InputType.TYPE_CLASS_PHONE)
        toRow.addView(toField, ui.lp(0, Kit.WRAP, 1f, r = 8))
        toRow.addView(ui.iconButton(Icons.CONTACTS, "Choose a contact", I.TONAL) {
            try { startActivityForResult(Contacts.pickIntent(), PICK_CONTACT) } catch (_: Exception) {
                ui.snack("No contacts app")
            }
        }, ui.lp(ui.dp(48), ui.dp(48), t = 8))

        list = ListView(this).apply {
            adapter = this@ThreadActivity.adapter
            divider = null
            dividerHeight = 0
            selector = ColorDrawable(Color.TRANSPARENT)
            cacheColorHint = Color.TRANSPARENT
            transcriptMode = ListView.TRANSCRIPT_MODE_ALWAYS_SCROLL
            isStackFromBottom = true
            clipToPadding = false
            setPadding(0, ui.dp(8), 0, ui.dp(8))
            setOnScrollListener(object : AbsListView.OnScrollListener {
                override fun onScrollStateChanged(view: AbsListView?, scrollState: Int) {}
                override fun onScroll(view: AbsListView, first: Int, visible: Int, total: Int) {
                    bar.lift(total > visible && (first > 0 || (view.getChildAt(0)?.top ?: 0) < view.paddingTop))
                }
            })
        }

        status = ui.text("", T.LABEL_M, ui.p.onSurfaceVariant).apply {
            gravity = Gravity.CENTER
            setPadding(ui.dp(16), ui.dp(4), ui.dp(16), ui.dp(4))
            visibility = View.GONE
        }

        // Composer: rounded field and a round send button.
        val bottom = ui.line(Gravity.BOTTOM).apply { setPadding(ui.dp(12), ui.dp(4), ui.dp(12), ui.dp(12)) }
        input = EditText(this).apply {
            hint = "Text message"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            maxLines = 5
            ui.style(this, T.BODY_L, ui.p.onSurface)
            setHintTextColor(ui.p.onSurfaceVariant)
            highlightColor = Tone.alpha(ui.p.primary, 0.3f)
            @Suppress("DEPRECATION")
            setBackgroundDrawable(ui.round(ui.p.item, 24f))
            minHeight = ui.dp(48)
            setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(12))
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                textCursorDrawable = GradientDrawable().apply { setColor(ui.p.primary); setSize(ui.dp(2), 1) }
            }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) = updateSend()
            })
        }
        bottom.addView(input, ui.lp(0, Kit.WRAP, 1f, r = 8))
        sendBtn = ImageButton(this).apply {
            val fg = ColorStateList(
                arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
                intArrayOf(Tone.alpha(ui.p.onSurface, 0.38f), ui.p.onPrimary),
            )
            setImageDrawable(IconDrawable(Icons.SEND, ui.dp(22), fg))
            scaleType = android.widget.ImageView.ScaleType.CENTER
            @Suppress("DEPRECATION")
            setBackgroundDrawable(ui.pressable(ui.p.primary, ui.p.onPrimary, oval = true,
                disabled = Tone.alpha(ui.p.onSurface, 0.12f)).drawable)
            setPadding(0, 0, 0, 0)
            contentDescription = "Send"
            setOnClickListener { send() }
        }
        ui.squish(sendBtn, 0.9f)
        bottom.addView(sendBtn, ui.lp(ui.dp(48), ui.dp(48)))

        val page = ui.col()
        page.addView(bar.view, ui.lp())
        page.addView(toRow, ui.lp())
        page.addView(list, ui.lp(Kit.MATCH, 0, 1f))
        page.addView(status, ui.lp())
        page.addView(bottom, ui.lp())
        ui.setContent(page)
        updateHeader()
        updateSend()
    }

    override fun onResume() {
        super.onResume()
        ReceiverHub.addListener(this)
        load()
    }

    override fun onPause() {
        ReceiverHub.removeListener(this)
        super.onPause()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != PICK_CONTACT || resultCode != RESULT_OK) return
        val (n, num) = Contacts.fromPick(this, data?.data) ?: return
        number = num; name = n
        updateHeader()
        load()
    }

    override fun onHubEvent(event: String, data: JSONObject?) {
        when (event) {
            "sms" -> if (data != null && number.isNotEmpty() && Ui.sameNumber(data.optString("number"), number)) {
                load(); list.postDelayed({ load() }, 2500)
            }
            "link" -> load()
        }
    }

    private fun currentNumber(): String? {
        val n = number.ifEmpty { toField.text.trim() }
        if (n.isEmpty()) { ui.snack("Enter a number first"); return null }
        return n
    }

    private fun updateHeader() {
        val display = Contacts.nameFor(this, number) ?: name.ifEmpty { number }
        header.text = if (number.isEmpty()) "New message" else display
        headerSub.text = if (number.isNotEmpty() && display != number) number else ""
        headerSub.visibility = if (headerSub.text.isEmpty()) View.GONE else View.VISIBLE
        ui.bindAvatar(avatar, if (number.isEmpty()) "" else display, 40)
        toRow.visibility = if (number.isEmpty()) View.VISIBLE else View.GONE
        title = header.text
    }

    private fun setStatus(s: String, error: Boolean = false) {
        status.text = s
        status.setTextColor(if (error) ui.p.error else ui.p.onSurfaceVariant)
        status.visibility = if (s.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun updateSend() {
        if (::sendBtn.isInitialized) sendBtn.isEnabled = !sending && input.text.isNotBlank()
    }

    private fun load() {
        setStatus(if (ReceiverHub.isConnected) "" else "Not connected to your SIM phone", !ReceiverHub.isConnected)
        if (!ReceiverHub.isConnected || (thread < 0 && number.isEmpty())) { adapter.notifyDataSetChanged(); return }
        ReceiverHub.request(JSONObject().put("t", "messages").put("thread", thread).put("address", number)) { reply ->
            if (reply == null) { setStatus("The SIM phone didn't answer", true); return@request }
            thread = reply.optLong("thread", thread)
            val arr = reply.optJSONArray("items") ?: return@request
            items = (0 until arr.length()).map { arr.getJSONObject(it) }
            adapter.notifyDataSetChanged()
            items.lastOrNull()?.let { if (thread >= 0) store.setThreadSeen(thread, it.optLong("date")) }
            if (number.isNotEmpty()) ReceiverNotify.cancelSms(this, number)
        }
    }

    private fun send() {
        if (sending) return
        val to = currentNumber() ?: return
        val body = input.text.toString()
        if (body.isBlank()) return
        if (!ReceiverHub.isConnected) { ui.snack("Not connected to your SIM phone"); return }
        sending = true
        updateSend()
        setStatus("Sending through your SIM phone…")
        if (number.isEmpty()) { number = to; updateHeader() }
        ReceiverHub.request(JSONObject().put("t", "send").put("to", to).put("body", body), timeoutMs = 75_000) { reply ->
            sending = false
            when {
                reply == null -> setStatus("No answer from the SIM phone. The message may not have been sent.", true)
                reply.optBoolean("ok") -> {
                    setStatus("")
                    input.setText("")
                    reply.optLong("thread", -1).takeIf { it >= 0 }?.let { thread = it }
                    load()
                }
                else -> setStatus("Not sent: " + reply.optString("error"), true)
            }
            updateSend()
        }
    }

    private class Holder(val body: TextView, val time: TextView)

    private inner class Adapter : BaseAdapter() {
        override fun getCount() = items.size
        override fun getItem(p: Int) = items[p]
        override fun getItemId(p: Int) = items[p].optLong("id")

        override fun getView(p: Int, convert: View?, parent: ViewGroup?): View {
            val a = this@ThreadActivity
            val row = (convert as? LinearLayout) ?: ui.col().apply {
                setPadding(ui.dp(16), ui.dp(3), ui.dp(16), ui.dp(3))
                layoutParams = AbsListView.LayoutParams(Kit.MATCH, Kit.WRAP)
                val body = ui.text("", T.BODY_L).apply {
                    setTextIsSelectable(true)
                    setPadding(ui.dp(16), ui.dp(10), ui.dp(16), ui.dp(10))
                    maxWidth = (resources.displayMetrics.widthPixels * 0.78).toInt()
                }
                val time = ui.text("", T.LABEL_S, ui.p.onSurfaceVariant).apply {
                    setPadding(ui.dp(6), ui.dp(3), ui.dp(6), ui.dp(4))
                }
                addView(body, LinearLayout.LayoutParams(Kit.WRAP, Kit.WRAP))
                addView(time, LinearLayout.LayoutParams(Kit.WRAP, Kit.WRAP))
                tag = Holder(body, time)
            }
            val h = row.tag as Holder
            val m = items[p]
            val out = m.optBoolean("out")
            val failed = m.optString("state") == "failed"
            val side = if (out) Gravity.RIGHT else Gravity.LEFT
            row.gravity = side
            (h.body.layoutParams as LinearLayout.LayoutParams).gravity = side
            (h.time.layoutParams as LinearLayout.LayoutParams).gravity = side
            h.body.text = m.optString("body")
            val big = a.ui.dpf(20f); val small = a.ui.dpf(6f)
            @Suppress("DEPRECATION")
            h.body.setBackgroundDrawable(GradientDrawable().apply {
                setColor(if (out) ui.p.primary else ui.p.item)
                // The corner nearest the sender is tighter, like a speech bubble's tail.
                cornerRadii = if (out) floatArrayOf(big, big, big, big, small, small, big, big)
                else floatArrayOf(big, big, big, big, big, big, small, small)
            })
            h.body.setTextColor(if (out) ui.p.onPrimary else ui.p.onSurface)
            h.body.alpha = if (m.optString("state") == "sending") 0.7f else 1f
            h.time.text = Ui.fullTime(m.optLong("date")) + when (m.optString("state")) {
                "failed" -> "  · Failed"
                "sending" -> "  · Sending"
                else -> ""
            }
            h.time.setTextColor(if (failed) ui.p.error else ui.p.onSurfaceVariant)
            return row
        }
    }
}
