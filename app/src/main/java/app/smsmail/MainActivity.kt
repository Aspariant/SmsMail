package app.smsmail

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import app.smsmail.Kit.B
import app.smsmail.Kit.Mood
import app.smsmail.Kit.T
import java.text.DateFormat
import java.util.Date

/** Main dashboard for daily use: what this phone is doing, quick actions, and the way to Settings. */
class MainActivity : Activity() {

    private lateinit var store: Store
    private lateinit var ui: Kit
    private var currentTheme: String = "system"

    private lateinit var heroIcon: android.widget.ImageView
    private lateinit var heroPill: LinearLayout
    private lateinit var heroTitle: TextView
    private lateinit var heroText: TextView
    private lateinit var sections: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        store = Store(this)
        currentTheme = store.theme()
        ui = Kit.install(this)

        super.onCreate(savedInstanceState)
        // On the phone you carry, the app opens on the conversations; ⚙ there leads back here.
        if (store.isReceiver() && savedInstanceState == null && intent?.action == Intent.ACTION_MAIN) {
            startActivity(Intent(this, MessagesActivity::class.java))
            finish()
            return
        }
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        title = "SmsMail"

        val bar = ui.TopBar("SmsMail", back = !isTaskRoot)
        bar.action(Icons.REFRESH, "Refresh status") { refresh(); ui.snack("Status refreshed") }
        bar.action(Icons.SETTINGS, "Settings") { startActivity(Intent(this, SettingsActivity::class.java)) }
        val page = ui.scrollPage(bar, largeTitle = "SmsMail")
        val col = page.column

        // Hero: what this phone does, in one glance.
        val hero = ui.card(ui.p.primaryContainer, radius = 28f, pad = 24)
        val top = ui.line()
        val badge = android.widget.FrameLayout(this).apply {
            @Suppress("DEPRECATION")
            setBackgroundDrawable(ui.oval(ui.p.primary))
        }
        heroIcon = ui.icon(Icons.WIFI, ui.p.onPrimary)
        badge.addView(heroIcon, android.widget.FrameLayout.LayoutParams(ui.dp(24), ui.dp(24), android.view.Gravity.CENTER))
        top.addView(badge, ui.lp(ui.dp(48), ui.dp(48)))
        top.addView(android.view.View(this), ui.lp(0, 1, 1f))
        heroPill = ui.line()
        top.addView(heroPill, ui.lp(Kit.WRAP, Kit.WRAP))
        hero.addView(top, ui.lp())
        heroTitle = ui.text("", T.HEADLINE_S, ui.p.onPrimaryContainer)
        hero.addView(heroTitle, ui.lp(t = 20))
        heroText = ui.text("", T.BODY_M, Tone.alpha(ui.p.onPrimaryContainer, 0.8f))
        hero.addView(heroText, ui.lp(t = 6))
        col.addView(hero, ui.lp())

        // Quick actions
        val actions = ui.line()
        if (store.isReceiver()) {
            actions.addView(ui.button("Messages", B.FILLED, Icons.CHAT) {
                startActivity(Intent(this, MessagesActivity::class.java))
            }, ui.lp(0, Kit.WRAP, 1f, r = 6))
            actions.addView(ui.button("Phone", B.TONAL, Icons.DIALPAD) {
                startActivity(DialerActivity.intent(this, ""))
            }, ui.lp(0, Kit.WRAP, 1f, l = 6))
            col.addView(actions, ui.lp(t = 16))
            col.addView(ui.button("Reconnect now", B.OUTLINED, Icons.REFRESH) {
                PairService.start(this); PairService.reconnectNow(); refresh()
                ui.snack("Reconnecting to your SIM phone…")
            }, ui.lp(t = 4))
        } else {
            actions.addView(ui.button("Send test", B.FILLED, Icons.SEND) { sendTest() }, ui.lp(0, Kit.WRAP, 1f, r = 6))
            actions.addView(ui.button("Retry queued", B.TONAL, Icons.REFRESH) {
                Queue.resume(this); refresh(); ui.snack("Retrying queued messages")
            }, ui.lp(0, Kit.WRAP, 1f, l = 6))
            col.addView(actions, ui.lp(t = 16))
        }

        sections = ui.col()
        col.addView(sections, ui.lp())
        ui.setContent(page.view)
        ui.enter(col)
    }

    override fun onResume() {
        super.onResume()
        if (store.theme() != currentTheme) {
            recreate()
        } else {
            // Opening the app is a good moment to make sure the LAN server is up.
            if (store.isLan()) LanService.start(this)
            if (store.isReceiver() || store.isPairSender()) PairService.start(this)
            refresh()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        refresh()
    }

    private fun sendTest() {
        try {
            Queue.add(
                this, "SMS", "SmsMail test", System.currentTimeMillis(),
                "If you can read this, forwarding works."
            )
            ui.snack("Test message queued")
        } catch (e: Exception) {
            ui.snack("Could not queue: ${e.javaClass.simpleName}")
        }
        refresh()
    }

    private fun hero(iconPath: String, title: String, text: String, pill: String, mood: Mood) {
        heroIcon.setImageDrawable(IconDrawable(iconPath, ui.dp(24), ui.p.onPrimary))
        heroTitle.text = title
        heroText.text = text
        heroPill.removeAllViews()
        heroPill.addView(ui.pill(pill, mood))
    }

    private fun has(permission: String) = Compat.hasPermission(this, permission)

    private fun ask(vararg permissions: String) {
        if (Compat.hasRuntimePermissions) requestPermissions(arrayOf(*permissions), 1)
    }

    /** One line of status: icon, label, value and a check or warning when it matters. */
    private fun Kit.Group.info(icon: String, label: String, value: String, ok: Boolean? = null, onClick: (() -> Unit)? = null) {
        val r = ui.row(label, value, icon, onClick)
        r.setTrailing(ui.statusIcon(ok))
        if (ok == false) r.setIcon(icon, ui.p.warningContainer, ui.p.onWarningContainer)
        addView(r, ui.lp())
    }

    private fun section(title: String): Kit.Group {
        sections.addView(ui.header(title))
        return ui.group().also { sections.addView(it, ui.lp()) }
    }

    private fun refresh() {
        sections.removeAllViews()
        val fmt = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
        val runtime = Compat.hasRuntimePermissions
        val tapToAllow = if (runtime) " · Tap to allow" else ""

        if (store.isReceiver()) {
            val s = ReceiverHub.senderStatus
            val paired = store.isPaired()
            val connected = ReceiverHub.isConnected
            hero(
                Icons.LINK,
                when {
                    !paired -> "Not paired yet"
                    connected -> "Connected to your SIM phone"
                    else -> "Looking for your SIM phone"
                },
                if (!paired) "Enter the SIM phone's pairing code in Settings to get its texts and calls here."
                else "This phone gets texts and calls from your SIM phone. Link: " +
                    (if (connected) "connected" else PairService.state),
                when { !paired -> "Not paired"; connected -> "Connected"; else -> "Offline" },
                when { !paired -> Mood.BAD; connected -> Mood.GOOD; else -> Mood.WARN },
            )
            val c = section("Connection")
            c.info(Icons.KEY, "Paired", if (paired) "Yes" else "No: enter the code in Settings", paired,
                if (paired) null else { { startActivity(Intent(this, SettingsActivity::class.java)) } })
            c.info(Icons.LINK, "Link", if (connected) "Connected" else PairService.state, connected)
            store.pairLastHost()?.let { c.info(Icons.WIFI, "SIM phone last seen at", it) }
            c.info(
                Icons.ROUTER, "Call bridge",
                (if (BridgeHub.isConnected) BridgeHub.describe() else PairService.bridgeState) +
                    (store.bridgeLastHost()?.let { " (last seen at $it)" } ?: "") +
                    (if (BridgeHub.handlesCalls) "\nCalls go through the call bridge" else ""),
            )
            if (s.length() > 0) {
                c.info(Icons.MIC, "SIM phone call audio", s.optString("audio"))
                c.info(Icons.CALL, "SIM phone can answer calls", if (s.optBoolean("canAnswer")) "Yes" else "No", s.optBoolean("canAnswer"))
                val read = s.optBoolean("canReadSms"); val send = s.optBoolean("canSendSms")
                c.info(Icons.CHAT, "SIM phone can read / send texts",
                    "${if (read) "Yes" else "No"} / ${if (send) "Yes" else "No"}", read && send)
            }
            val me = section("This phone")
            val mic = has(Manifest.permission.RECORD_AUDIO)
            me.info(Icons.MIC, "Microphone", if (mic) "Granted" else "Not granted$tapToAllow", mic,
                if (mic) null else { { ask(Manifest.permission.RECORD_AUDIO) } })
            batteryRow(me)
            return
        }

        val smsPerm = has(Manifest.permission.RECEIVE_SMS)
        val callPerm = has(Manifest.permission.READ_PHONE_STATE) && has(Manifest.permission.READ_CALL_LOG)
        val contactsOk = has(Manifest.permission.READ_CONTACTS)
        val ok = store.lastSuccess()
        val failTime = store.lastFailureTime()
        val lan = store.isLan()
        val waiting = Queue.names(this).size

        val c = section("Connection")
        when {
            store.isPairSender() -> {
                val connected = SenderHub.isConnected
                hero(
                    Icons.PHONE, "Paired Android phone",
                    "Texts and calls go to the phone you carry. Other phone: " +
                        if (connected) "connected (${SenderHub.receiverAddress})" else PairService.state,
                    if (connected) "Connected" else "Offline", if (connected) Mood.GOOD else Mood.WARN,
                )
                c.info(Icons.KEY, "Pairing code", PairCrypto.format(store.pairCode()))
                c.info(Icons.PHONE, "Other phone",
                    if (connected) "Connected (${SenderHub.receiverAddress})" else PairService.state, connected)
                c.info(Icons.MIC, "Call audio", CallBridge.describe(this).replaceFirstChar { it.uppercase() })
                c.info(Icons.WIFI, "This phone's address", Net.localIpv4() ?: "No Wi-Fi or hotspot")
            }
            lan -> {
                val barkDevices = store.barkDevices().size
                val barkError = store.barkLastError()
                val linphone = LinphoneHub.isActive(this)
                val linphoneOk = linphone && LinphoneHub.isConnected
                hero(
                    Icons.WIFI, "Forwarding to your iPhone",
                    if (linphoneOk) "Calls and texts go to Linphone on the iPhone." +
                        (if (barkDevices > 0) " Bark is the backup." else "")
                    else if (linphone) "Linphone: ${LinphoneHub.state}." +
                        (if (barkDevices > 0) " Until it connects, Bark takes over." else " Texts wait here until it connects.")
                    else if (barkDevices > 0) "As Bark notifications, end-to-end encrypted. LAN server: ${LanService.state}"
                    else "Set up Bark on the iPhone: Settings → scan the QR code. LAN server: ${LanService.state}",
                    if (waiting > 0) "$waiting waiting" else "Nothing waiting",
                    if (waiting > 0) Mood.ACCENT else Mood.GOOD,
                )
                if (LinphoneHub.supported(this)) c.info(Icons.CALL, "Linphone (calls and texts)", when {
                    !linphone -> "Not set up · Tap to set up"
                    else -> LinphoneHub.state + (LinphoneHub.problem?.let { "\n$it" } ?: "")
                }, if (linphone) linphoneOk && LinphoneHub.problem == null else null,
                    if (linphone) null else { { startActivity(Intent(this, SettingsActivity::class.java)) } })
                if (linphone) c.info(Icons.MIC, "Call audio", CallBridge.describe(this).replaceFirstChar { it.uppercase() },
                    CallBridge.mode(this) != CallBridge.MODE_NONE)
                c.info(Icons.BELL, "Bark notifications", when {
                    barkDevices == 0 -> "Not set up · Tap to set up"
                    barkError != null -> "Problem: $barkError"
                    else -> "Working (iPhones: $barkDevices)" + store.barkLastOk().let {
                        if (it > 0) "\nLast sent ${fmt.format(Date(it))}" else ""
                    }
                }, if (barkDevices == 0) null else barkError == null,
                    if (barkDevices == 0) { { startActivity(Intent(this, SettingsActivity::class.java)) } } else null)
                c.info(Icons.ROUTER, "LAN server", LanService.state)
                c.info(Icons.LINK, "Network name", LanService.nameState)
                c.info(Icons.WIFI, "Address",
                    Net.baseUrl()?.let { "${Net.nameBaseUrl(store.lanHost())}\n$it" } ?: "No Wi-Fi or hotspot")
                c.info(Icons.CALL, "SIM Phone page (calls on the iPhone)", "${PhoneServer.state}, ${WebHub.count} open")
                c.addView(ui.row("Set up the iPhone", "Settings → scan the QR code", Icons.QR) {
                    startActivity(Intent(this, SettingsActivity::class.java))
                }.apply { chevron() }, ui.lp())
            }
            else -> {
                val configured = store.config() != null
                hero(
                    Icons.MAIL, "Forwarding by email",
                    "Each text and call alert is sent as an email to " +
                        (if (store.receiver() == "android") "your Android (Gmail)." else "your iPhone (iCloud)."),
                    if (configured) "Set up" else "Not set up", if (configured) Mood.GOOD else Mood.BAD,
                )
                c.info(Icons.MAIL, "Receiver", if (store.receiver() == "android") "Android (Gmail)" else "iPhone (iCloud)")
                c.info(Icons.SETTINGS, "Email account", if (configured) "Configured" else "Not configured: open Settings",
                    configured, if (configured) null else { { startActivity(Intent(this, SettingsActivity::class.java)) } })
            }
        }

        val pg = section("Permissions")
        pg.info(Icons.CHAT, "SMS", if (smsPerm) "Granted" else "Not granted$tapToAllow", smsPerm,
            if (smsPerm) null else { { ask(Manifest.permission.RECEIVE_SMS) } })
        pg.info(Icons.CALL, "Calls", if (callPerm) "Granted" else "Not granted$tapToAllow", callPerm,
            if (callPerm) null else { { ask(Manifest.permission.READ_PHONE_STATE, Manifest.permission.READ_CALL_LOG, Manifest.permission.READ_CONTACTS) } })
        pg.info(Icons.PERSON, "Contacts (caller names)", if (contactsOk) "Granted" else "Not granted$tapToAllow", contactsOk,
            if (contactsOk) null else { { ask(Manifest.permission.READ_CONTACTS) } })
        pg.info(Icons.BELL, "Call alerts", if (store.isCallAlertsEnabled()) "Enabled" else "Disabled", null) {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        batteryRow(pg)

        val act = section("Activity")
        act.info(Icons.CHECK_CIRCLE, "Last delivered", if (ok > 0) fmt.format(Date(ok)) else "Never")
        val fail = store.lastFailure()
        act.info(Icons.WARNING, "Last failure", fail?.let { "${fmt.format(Date(failTime))}\n$it" } ?: "None")
        act.info(Icons.INBOX, if (lan) "Waiting for the iPhone" else "Queued messages", waiting.toString())
    }

    private fun batteryRow(g: Kit.Group) {
        if (!Compat.hasBatteryOptimization) return
        val exempt = Compat.isIgnoringBatteryOptimizations(this)
        g.info(Icons.BATTERY, "Battery optimization", if (exempt) "Exempt" else "Not exempt · Tap to change", exempt,
            if (exempt) null else { {
                try { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) } catch (_: Exception) { }
            } })
    }
}
