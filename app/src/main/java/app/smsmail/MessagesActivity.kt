package app.smsmail

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import app.smsmail.Kit.Mood
import app.smsmail.Kit.T
import org.json.JSONObject

/** Receiver: the SIM phone's conversations, newest first. */
class MessagesActivity : Activity(), ReceiverHub.Listener {

    companion object {
        /** Last list shown, so the screen isn't empty while reconnecting. */
        private var cached: List<JSONObject> = emptyList()
    }

    private lateinit var store: Store
    private lateinit var ui: Kit
    private lateinit var status: FrameLayout
    private lateinit var empty: LinearLayout
    private lateinit var emptyText: TextView
    private lateinit var list: ListView
    private var items: List<JSONObject> = cached
    private val adapter = Adapter()

    override fun onCreate(savedInstanceState: Bundle?) {
        store = Store(this)
        ui = Kit.install(this)
        super.onCreate(savedInstanceState)
        if (!store.isReceiver()) { startActivity(Intent(this, MainActivity::class.java)); finish(); return }
        title = "Messages"

        val bar = ui.TopBar("Messages", back = !isTaskRoot)
        bar.action(Icons.DIALPAD, "Phone") { startActivity(DialerActivity.intent(this, "")) }
        bar.action(Icons.SETTINGS, "Status and settings") { startActivity(Intent(this, MainActivity::class.java)) }
        bar.showTitle(false, animate = false)

        val header = ui.col().apply { setPadding(ui.dp(16), 0, ui.dp(16), ui.dp(8)) }
        val big = ui.text("Messages", T.HEADLINE_L).apply { setPadding(ui.dp(4), ui.dp(4), ui.dp(4), ui.dp(16)) }
        header.addView(big, ui.lp())
        status = FrameLayout(this)
        header.addView(status, ui.lp(b = 8))

        empty = ui.col().apply { gravity = Gravity.CENTER_HORIZONTAL; setPadding(ui.dp(24), ui.dp(48), ui.dp(24), ui.dp(24)) }
        val circle = FrameLayout(this).apply {
            @Suppress("DEPRECATION")
            setBackgroundDrawable(ui.oval(ui.p.secondaryContainer))
            addView(ui.icon(Icons.CHAT, ui.p.onSecondaryContainer, 32), FrameLayout.LayoutParams(ui.dp(32), ui.dp(32), Gravity.CENTER))
        }
        empty.addView(circle, ui.lp(ui.dp(80), ui.dp(80), b = 20, g = Gravity.CENTER_HORIZONTAL))
        empty.addView(ui.text("No conversations", T.TITLE_M).apply { gravity = Gravity.CENTER }, ui.lp(b = 6))
        emptyText = ui.note("").apply { gravity = Gravity.CENTER }
        empty.addView(emptyText, ui.lp())
        header.addView(empty, ui.lp())

        list = ListView(this).apply {
            divider = null
            dividerHeight = 0
            selector = ColorDrawable(Color.TRANSPARENT)
            cacheColorHint = Color.TRANSPARENT
            isVerticalScrollBarEnabled = false
            clipToPadding = false
            setPadding(0, 0, 0, ui.dp(104))
            addHeaderView(header, null, false)
            adapter = this@MessagesActivity.adapter
            setOnItemClickListener { _, _, pos, _ ->
                val t = items.getOrNull(pos - headerViewsCount) ?: return@setOnItemClickListener
                startActivity(ThreadActivity.intent(this@MessagesActivity,
                    t.optLong("thread"), t.optString("address"), displayName(t)))
            }
            setOnScrollListener(object : AbsListView.OnScrollListener {
                override fun onScrollStateChanged(view: AbsListView?, scrollState: Int) {}
                override fun onScroll(view: AbsListView, first: Int, visible: Int, total: Int) {
                    val top = view.getChildAt(0)?.top ?: 0
                    bar.lift(first > 0 || top < 0)
                    bar.showTitle(first > 0 || top + big.bottom < ui.dp(12))
                }
            })
        }

        val page = ui.col()
        page.addView(bar.view, ui.lp())
        page.addView(list, ui.lp(Kit.MATCH, 0, 1f))
        val fab = ui.fab(Icons.EDIT, "Start chat") {
            startActivity(ThreadActivity.intent(this, -1, "", ""))
        }
        ui.setContent(page, fab)
        ui.enter(header)
        fab.scaleX = 0.6f; fab.scaleY = 0.6f; fab.alpha = 0f
        fab.animate().scaleX(1f).scaleY(1f).alpha(1f).setStartDelay(200).setDuration(Motion.LONG)
            .setInterpolator(Motion.enter).start()
    }

    override fun onResume() {
        super.onResume()
        ReceiverHub.addListener(this)
        PairService.start(this)
        load()
    }

    override fun onPause() {
        ReceiverHub.removeListener(this)
        super.onPause()
    }

    override fun onHubEvent(event: String, data: JSONObject?) {
        when (event) {
            "link" -> load()
            // The SIM phone's messaging app may store a new text a moment after it arrives.
            "sms" -> { load(); status.postDelayed({ load() }, 2500) }
            "status", "bridge" -> showStatus()
        }
    }

    private fun showStatus() {
        val s = ReceiverHub.senderStatus
        val v: View = when {
            !store.isPaired() -> ui.banner(Mood.BAD, Icons.WARNING,
                "Not paired. Tap ⚙ → Settings and enter the SIM phone's pairing code.")
            !ReceiverHub.isConnected && BridgeHub.handlesCalls -> ui.banner(Mood.WARN, Icons.INFO,
                "Calls work through the call bridge, but texts need the SIM phone app (${PairService.state}).")
            !ReceiverHub.isConnected -> ui.banner(Mood.WARN, Icons.WIFI,
                "Not connected to your SIM phone (${PairService.state}). Both phones need the same Wi-Fi, " +
                    "or this phone on the SIM phone's hotspot.")
            s.has("canReadSms") && !s.optBoolean("canReadSms") -> ui.banner(Mood.WARN, Icons.SHIELD,
                "Connected, but the SIM phone hasn't allowed SmsMail to read SMS. Grant it on the SIM phone.")
            BridgeHub.handlesCalls -> ui.pill("Connected · calls through the call bridge", Mood.GOOD)
            else -> ui.pill("Connected to your SIM phone", Mood.GOOD)
        }
        status.removeAllViews()
        status.addView(v, FrameLayout.LayoutParams(
            if (v is LinearLayout) Kit.MATCH else Kit.WRAP, Kit.WRAP))
    }

    private fun load() {
        showStatus()
        if (!ReceiverHub.isConnected) { render(); return }
        ReceiverHub.request(JSONObject().put("t", "threads")) { reply ->
            val arr = reply?.optJSONArray("items")
            if (arr != null) {
                items = (0 until arr.length()).map { arr.getJSONObject(it) }
                cached = items
            }
            render()
        }
    }

    private fun render() {
        emptyText.text = if (ReceiverHub.isConnected) "Start one with the button below."
        else "Conversations appear here once this phone connects to your SIM phone."
        empty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
        adapter.notifyDataSetChanged()
    }

    private val names = HashMap<String, String?>()

    /** This phone's contact name first, then the SIM phone's, then the number. */
    private fun displayName(t: JSONObject): String {
        val address = t.optString("address")
        return names.getOrPut(address) { Contacts.nameFor(this, address) } ?: t.optString("name").ifEmpty { address }
    }

    private class Holder(val avatar: TextView, val name: TextView, val time: TextView, val snippet: TextView, val dot: View)

    private inner class Adapter : BaseAdapter() {
        override fun getCount() = items.size
        override fun getItem(p: Int) = items[p]
        override fun getItemId(p: Int) = items[p].optLong("thread")

        override fun getView(p: Int, convert: View?, parent: ViewGroup?): View {
            val row = (convert as? LinearLayout) ?: newRow()
            val h = row.tag as Holder
            val t = items[p]
            val unread = !t.optBoolean("out") && t.optLong("date") > store.threadSeen(t.optLong("thread"))
            val name = displayName(t)
            ui.bindAvatar(h.avatar, name, 48)
            h.name.text = name
            h.name.typeface = if (unread) Kit.medium else Kit.regular
            h.time.text = Ui.shortTime(t.optLong("date"))
            h.time.setTextColor(if (unread) ui.p.primary else ui.p.onSurfaceVariant)
            h.time.typeface = if (unread) Kit.medium else Kit.regular
            h.snippet.text = (if (t.optBoolean("out")) "You: " else "") + t.optString("snippet")
            h.snippet.setTextColor(if (unread) ui.p.onSurface else ui.p.onSurfaceVariant)
            h.snippet.typeface = if (unread) Kit.medium else Kit.regular
            h.dot.visibility = if (unread) View.VISIBLE else View.GONE
            row.contentDescription = (if (unread) "Unread. " else "") + "$name. ${h.snippet.text}. ${h.time.text}"
            return row
        }

        private fun newRow(): LinearLayout {
            val a = this@MessagesActivity
            val row = ui.line(Gravity.CENTER_VERTICAL).apply {
                minimumHeight = ui.dp(80)
                setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(12))
                @Suppress("DEPRECATION")
                setBackgroundDrawable(ui.pressable(Color.TRANSPARENT, ui.p.onSurface, radius = 0f).drawable)
                layoutParams = AbsListView.LayoutParams(Kit.MATCH, Kit.WRAP)
            }
            val avatar = TextView(a)
            row.addView(avatar, ui.lp(ui.dp(48), ui.dp(48), r = 16))
            val texts = ui.col()
            val top = ui.line()
            val name = ui.text("", T.BODY_L).apply { setSingleLine(); ellipsize = TextUtils.TruncateAt.END }
            top.addView(name, ui.lp(0, Kit.WRAP, 1f))
            val time = ui.text("", T.LABEL_M, ui.p.onSurfaceVariant)
            top.addView(time, ui.lp(Kit.WRAP, Kit.WRAP, l = 8))
            texts.addView(top, ui.lp())
            val bottom = ui.line(Gravity.TOP)
            val snippet = ui.text("", T.BODY_M, ui.p.onSurfaceVariant).apply {
                maxLines = 2; ellipsize = TextUtils.TruncateAt.END
            }
            bottom.addView(snippet, ui.lp(0, Kit.WRAP, 1f, t = 2))
            val dot = View(a).apply {
                @Suppress("DEPRECATION")
                setBackgroundDrawable(ui.oval(ui.p.primary))
            }
            bottom.addView(dot, ui.lp(ui.dp(10), ui.dp(10), l = 12, t = 8))
            texts.addView(bottom, ui.lp())
            row.addView(texts, ui.lp(0, Kit.WRAP, 1f))
            row.tag = Holder(avatar, name, time, snippet, dot)
            return row
        }
    }
}
