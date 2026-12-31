package app.smsmail

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import app.smsmail.Kit.B
import app.smsmail.Kit.Mood
import app.smsmail.Kit.T

/** Settings screen for delivery method, accounts, preferences, and permissions. */
class SettingsActivity : Activity() {

    private class Grant(val row: Kit.Row, val perms: List<String>)

    private lateinit var store: Store
    private lateinit var ui: Kit
    private lateinit var role: Kit.Choices
    private lateinit var delivery: Kit.Choices
    private lateinit var theme: Kit.Segmented
    private lateinit var themeValues: List<String>
    private lateinit var receiverSeg: Kit.Segmented
    private lateinit var etSender: Kit.Field
    private lateinit var etPassword: Kit.Field
    private lateinit var etRecipient: Kit.Field
    private lateinit var cbCallAlerts: CheckBox
    private lateinit var lanSection: LinearLayout
    private lateinit var emailSection: LinearLayout
    private lateinit var pairSection: LinearLayout
    private lateinit var pairCodeView: TextView
    private lateinit var pairStatus: Kit.Row
    private lateinit var senderOnly: LinearLayout
    private lateinit var receiverSection: LinearLayout
    private lateinit var etPairCode: Kit.Field
    private lateinit var receiverStatus: Kit.Row
    private lateinit var lanNoNet: View
    private lateinit var lanQrBox: View
    private lateinit var lanUrls: View
    private lateinit var lanUrl: TextView
    private lateinit var lanIpUrl: TextView
    private lateinit var lanPhoneView: TextView
    private lateinit var lanCallStatus: Kit.Row
    private lateinit var barkStatus: Kit.Row
    private lateinit var barkKeyView: TextView
    private lateinit var cbCriticalCalls: CheckBox
    private lateinit var qrView: ImageView
    private var etLinUser: Kit.Field? = null
    private lateinit var etLinPassword: Kit.Field
    private lateinit var etLinIphone: Kit.Field
    private lateinit var linStatus: Kit.Row
    private lateinit var senderOptions: LinearLayout
    private val grants = ArrayList<Grant>()
    private var qrSize = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        store = Store(this)
        ui = Kit.install(this)
        super.onCreate(savedInstanceState)
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        title = "Settings"
        val p = ui.p

        val bar = ui.TopBar("Settings", back = true)
        val page = ui.scrollPage(bar, largeTitle = "Settings", bottomPad = 112)
        val outer = page.column

        // ---- This phone's role ----
        outer.addView(ui.header("This phone"))
        val roleGroup = ui.group()
        role = ui.Choices(roleGroup, listOf(
            Kit.Option("Has the SIM card", "Forwards its texts and calls", Icons.SIM),
            Kit.Option("Is the phone I carry", "Gets texts and calls from my Android SIM phone", Icons.PHONE),
        ), if (store.isReceiver()) 1 else 0) { showSectionForMode(true) }
        outer.addView(roleGroup, ui.lp())

        receiverSection = section(outer)
        buildReceiverSection(receiverSection)

        senderOnly = section(outer) // everything below belongs to the SIM phone

        // ---- Delivery method ----
        senderOnly.addView(ui.header("Delivery method"))
        val deliveryGroup = ui.group()
        delivery = ui.Choices(deliveryGroup, listOf(
            Kit.Option("iPhone", if (LinphoneHub.supported(this)) "Real calls and texts in the free Linphone app, or notifications in Bark"
                else "Notifications through the free Bark app, calls in Safari. No email account needed.", Icons.WIFI, badge = "Recommended"),
            Kit.Option("Paired Android phone", "Texts, replies and calls", Icons.LINK),
            Kit.Option("Email", "Through iCloud or Gmail", Icons.MAIL),
        ), when (store.delivery()) {
            Store.DELIVERY_PAIR -> 1
            Store.DELIVERY_EMAIL -> 2
            else -> 0
        }) { showSectionForMode(true) }
        senderOnly.addView(deliveryGroup, ui.lp())

        pairSection = section(senderOnly)
        buildPairSection(pairSection)

        lanSection = section(senderOnly)
        buildLanSection(lanSection)

        emailSection = section(senderOnly)
        buildEmailSection(emailSection)

        // ---- Appearance ----
        outer.addView(ui.header("Appearance"))
        val looks = ui.group()
        val themeBlock = looks.block(ui.col())
        themeBlock.addView(ui.text("Theme", T.TITLE_M, p.onSurface), ui.lp())
        val system = Build.VERSION.SDK_INT >= 29
        themeValues = if (system) listOf("system", "light", "dark") else listOf("light", "dark")
        val labels = if (system) listOf("System", "Light", "Dark") else listOf("Light", "Dark")
        val current = store.theme()
        theme = ui.Segmented(labels, themeValues.indexOf(current).takeIf { it >= 0 } ?: if (current == "dark") 1 else 0) {}
        themeBlock.addView(theme, ui.lp(t = 12))
        val themeNote = listOfNotNull(
            if (system) "System follows your phone's dark theme." else null,
            if (p.dynamic) "Colours come from your wallpaper." else null,
        ).joinToString(" ")
        if (themeNote.isNotEmpty()) themeBlock.addView(ui.note(themeNote), ui.lp(t = 12))
        outer.addView(looks, ui.lp())

        // ---- SIM phone: alerts and permissions ----
        senderOptions = section(outer)
        senderOptions.addView(ui.header("Alerts and permissions"))
        val alerts = ui.group()
        val (alertRow, cb) = ui.switchRow(
            "Incoming call alerts", "Notify the other phone when this one rings", Icons.BELL,
            store.isCallAlertsEnabled(),
        ) { checked ->
            if (checked && !hasCallPermissions() && Compat.hasRuntimePermissions) requestPermissions(CALL_PERMISSIONS, 2)
        }
        cbCallAlerts = cb
        alerts.addView(alertRow, ui.lp())
        if (Compat.hasRuntimePermissions) {
            alerts.grant(Icons.CHAT, "Allow SMS", "Read incoming texts", listOf(Manifest.permission.RECEIVE_SMS), 1)
            alerts.grant(Icons.CALL, "Allow calls", "See who is calling", CALL_PERMISSIONS.toList(), 2)
            alerts.grant(Icons.CONTACTS, "Allow contacts", "Caller names in alerts", listOf(Manifest.permission.READ_CONTACTS), 4)
        } else {
            alerts.addView(ui.row("Permissions", "SMS, call and contacts permissions were granted when the app was installed.", Icons.INFO), ui.lp())
        }
        senderOptions.addView(alerts, ui.lp())

        if (Compat.hasBatteryOptimization) {
            outer.addView(ui.header("Background"))
            val bg = ui.group()
            bg.action(Icons.BATTERY, "Battery optimization", "Let SmsMail keep running in the background", opens = true) {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
            outer.addView(bg, ui.lp())
        }

        ui.setContent(page.view, ui.fab(Icons.CHECK, "Save") { save() })
        showSectionForMode(false)
        ui.enter(outer)
    }

    override fun onResume() {
        super.onResume()
        updateLanInfo() // Wi-Fi may have changed while we were away
        updatePairInfo()
        refreshGrants()
        if (etLinUser != null) ticker.post(tick)
    }

    override fun onPause() {
        super.onPause()
        ticker.removeCallbacks(tick)
    }

    /** Linphone connects while the screen is open, so its status is kept up to date. */
    private val ticker = android.os.Handler(android.os.Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() { updateLinphoneInfo(); ticker.postDelayed(this, 1000) }
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, perms, results)
        refreshGrants()
        if (code == 2) {
            if (!hasCallPermissions()) {
                cbCallAlerts.isChecked = false
                ui.snack("Call & Phone permissions are needed for call alerts")
            } else {
                cbCallAlerts.isChecked = true
                ui.snack("Call permissions granted. Tap Save to turn alerts on.")
            }
        } else if (code == 3) {
            finish()
        } else if (code == 4) {
            ui.snack(
                if (Compat.hasPermission(this, Manifest.permission.READ_CONTACTS)) "Contacts permission granted"
                else "Without Contacts, call alerts show the number only"
            )
        } else if (code == 1) {
            val smsOk = Compat.hasPermission(this, Manifest.permission.RECEIVE_SMS)
            if (smsOk) ui.snack("SMS permission granted")
        }
    }

    private fun isReceiverChosen() = role.selected == 1
    private fun isLan() = delivery.selected == 0
    private fun isPair() = delivery.selected == 1
    private fun isEmail() = delivery.selected == 2

    private fun showSectionForMode(animate: Boolean) {
        if (!::senderOptions.isInitialized) return
        val receiver = isReceiverChosen()
        show(receiverSection, receiver, animate)
        show(senderOnly, !receiver, animate)
        show(senderOptions, !receiver, animate)
        show(lanSection, isLan(), animate)
        show(pairSection, isPair(), animate)
        show(emailSection, isEmail(), animate)
        if (isLan()) updateLanInfo()
        updatePairInfo()
    }

    /** Sections fade in where they open, instead of popping. */
    private fun show(v: View, visible: Boolean, animate: Boolean) {
        val was = v.visibility == View.VISIBLE
        v.visibility = if (visible) View.VISIBLE else View.GONE
        if (!animate || !visible || was) return
        v.alpha = 0f
        v.translationY = ui.dpf(16f)
        v.animate().alpha(1f).translationY(0f).setDuration(Motion.MEDIUM + 100).setInterpolator(Motion.enter).start()
    }

    // ---- Local network → iPhone ----

    private fun buildLanSection(sec: LinearLayout) {
        val p = ui.p
        if (LinphoneHub.supported(this)) buildLinphone(sec)
        sec.addView(ui.header("Set up the iPhone for Bark"))
        hint(sec, "Texts and call alerts appear on the iPhone as notifications from the free Bark app, end-to-end " +
            "encrypted. For the setup, both phones must be on the same Wi-Fi, or the iPhone joins this phone's hotspot.")
        val setup = ui.group()
        val top = setup.block(ui.col())
        lanNoNet = ui.banner(Mood.WARN, Icons.WIFI, "No local network. Connect this phone to the same Wi-Fi as your " +
            "iPhone, or turn on its hotspot and join it from the iPhone.")
        top.addView(lanNoNet, ui.lp())
        val qrBox = ui.col().apply { gravity = Gravity.CENTER_HORIZONTAL }
        qrBox.addView(ui.text("Scan with the iPhone camera to open the setup guide there", T.BODY_M, p.onSurfaceVariant).apply {
            gravity = Gravity.CENTER
        }, ui.lp(b = 16))
        qrSize = ui.dp(200)
        val tile = FrameLayout(this).apply {
            @Suppress("DEPRECATION")
            setBackgroundDrawable(ui.round(Color.WHITE, 20f))
            setPadding(ui.dp(12), ui.dp(12), ui.dp(12), ui.dp(12))
        }
        qrView = ImageView(this).apply { contentDescription = "Setup QR code" }
        tile.addView(qrView, FrameLayout.LayoutParams(qrSize, qrSize))
        qrBox.addView(tile, ui.lp(Kit.WRAP, Kit.WRAP))
        lanQrBox = qrBox
        top.addView(qrBox, ui.lp())
        sec.addView(setup, ui.lp())

        sec.addView(ui.header("Bark notifications"))
        val bark = ui.group()
        barkStatus = ui.row("Status", "", Icons.BELL)
        bark.addView(barkStatus, ui.lp())
        val keyBlock = bark.block(ui.col())
        keyBlock.addView(ui.text("Encryption key", T.TITLE_M, p.onSurface), ui.lp())
        keyBlock.addView(ui.note("In Bark: Encryption Settings → AES256, GCM, paste this key."), ui.lp(t = 4))
        barkKeyView = ui.code()
        keyBlock.addView(barkKeyView, ui.lp(t = 8, b = 8))
        keyBlock.addView(ui.button("Copy key", B.TONAL, Icons.COPY) { copyBarkKey() }, ui.lp(Kit.WRAP, Kit.WRAP))
        val (critRow, crit) = ui.switchRow(
            "Calls ring in silent mode", "Uses Bark's critical alerts. Bark asks to allow them the first time.",
            Icons.CALL, store.barkCriticalCalls,
        ) { }
        cbCriticalCalls = crit
        bark.addView(critRow, ui.lp())
        bark.action(Icons.SEND, "Send test notification") { barkTest() }
        bark.action(Icons.DELETE, "Disconnect Bark", "Forgets the iPhone and makes a new encryption key", danger = true) {
            confirmBarkReset()
        }
        sec.addView(bark, ui.lp())

        sec.addView(ui.header("iPhone Shortcut (optional backup)"))
        hint(sec, "Fetches texts over Wi-Fi without Bark, or when this phone has no internet.")
        val g = ui.group()
        val urlBlock = g.block(ui.col())
        val urls = ui.col()
        urls.addView(ui.text("Shortcut URL", T.TITLE_M, p.onSurface), ui.lp())
        lanUrl = ui.code()
        urls.addView(lanUrl, ui.lp(t = 8))
        urls.addView(ui.note("Keeps working when this phone's IP address changes. If the iPhone can't open it, " +
            "use the IP address instead (redo the setup when it changes):"), ui.lp(t = 12))
        lanIpUrl = ui.code()
        urls.addView(lanIpUrl, ui.lp(t = 8))
        lanUrls = urls
        urlBlock.addView(urls, ui.lp(b = 8))
        val btns = ui.line()
        btns.addView(ui.button("Copy URL", B.TONAL, Icons.COPY) { copyUrl() }, ui.lp(Kit.WRAP, Kit.WRAP, r = 8))
        btns.addView(ui.button("Setup guide", B.TEXT, Icons.HELP) { showGuide() }, ui.lp(Kit.WRAP, Kit.WRAP))
        urlBlock.addView(btns, ui.lp())

        g.action(Icons.KEY, "New access key", "Changes the Shortcut, Bark and SIM Phone links", danger = true) { confirmNewKey() }
        sec.addView(g, ui.lp())

        sec.addView(ui.header("Calls on the iPhone"))
        hint(sec, "Answer, decline and make calls with this phone's SIM from a page in Safari on the iPhone. " +
            "Set it up from the QR code page (step 2): the iPhone installs a certificate made by this phone, then " +
            "opens SIM Phone. Calls ring on the iPhone while that page is open.")
        val calls = ui.group()
        val link = calls.block(ui.col())
        link.addView(ui.text("SIM Phone page", T.TITLE_M, p.onSurface), ui.lp())
        lanPhoneView = ui.code()
        link.addView(lanPhoneView, ui.lp(t = 8, b = 8))
        link.addView(ui.button("Copy link", B.TONAL, Icons.COPY) { copyPhoneUrl() }, ui.lp(Kit.WRAP, Kit.WRAP))
        lanCallStatus = ui.row("Status", "", Icons.PHONE)
        calls.addView(lanCallStatus, ui.lp())
        callControls(calls)
        sec.addView(calls, ui.lp())
    }

    // ---- iPhone: Linphone ----

    private fun buildLinphone(sec: LinearLayout) {
        sec.addView(ui.header("Calls and texts in Linphone"))
        hint(sec, "The iPhone rings like for any call, even when locked, and every contact gets a chat you can answer in. " +
            "Needs the free Linphone app on the iPhone and two free accounts from linphone.org: one for the iPhone, and " +
            "one for SmsMail. Works anywhere both phones have internet. Keep this phone on its charger.")
        val g = ui.group()
        val b = g.block(ui.col(), pad = 16)
        val a = store.linphone()
        val plain = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
        fun shown(user: String, domain: String) = if (domain == LinphoneText.DOMAIN) user else "$user@$domain"
        val user = ui.Field("SmsMail's Linphone username", plain).apply {
            setSupporting("An account only SmsMail uses. Don't sign in to it anywhere else.")
            text = a?.let { shown(it.user, it.domain) } ?: ""
        }
        etLinUser = user
        b.addView(user, ui.lp())
        etLinPassword = ui.Field("Its password", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        b.addView(etLinPassword, ui.lp(t = 8))
        etLinIphone = ui.Field("The iPhone's Linphone username", plain).apply {
            setSupporting("The account Linphone on the iPhone is signed in with. Only it can text and call through this phone.")
            text = a?.let { LinphoneText.address(it.iphone) }?.let { shown(it.first, it.second) } ?: ""
        }
        b.addView(etLinIphone, ui.lp(t = 8))
        b.addView(ui.button("Connect", B.FILLED, Icons.LINK) { connectLinphone() }, ui.lp(Kit.WRAP, Kit.WRAP, t = 12, g = Gravity.RIGHT))
        linStatus = ui.row("Status", "", Icons.LINK)
        g.addView(linStatus, ui.lp())
        g.action(Icons.CALL, "Test call", "Rings the iPhone and plays a soft sound for ten seconds") {
            linphoneTest("Ringing the iPhone…", LinphoneHub::testCall)
        }
        g.action(Icons.SEND, "Send test message") { linphoneTest("Sending…", LinphoneHub::testMessage) }
        sec.addView(g, ui.lp())

        val access = ui.group()
        access.grant(Icons.CHAT, "Allow text messages", "Receive and send, with contact names", listOf(
            Manifest.permission.RECEIVE_SMS, Manifest.permission.READ_SMS,
            Manifest.permission.SEND_SMS, Manifest.permission.READ_CONTACTS), 5)
        callControls(access)
        access.action(Icons.DELETE, "Disconnect Linphone", "Signs out and deletes its chats from this phone", danger = true) {
            ui.dialog("Disconnect Linphone?", "Calls and texts go to Bark or the SIM Phone page again. The chats on the iPhone stay there, " +
                "but new ones are made if you connect again.", Icons.DELETE, confirm = "Disconnect", cancel = "Cancel", danger = true,
                onConfirm = {
                    LinphoneHub.forget(this)
                    listOfNotNull(etLinUser, etLinPassword, etLinIphone).forEach { it.text = "" }
                    updateLinphoneInfo()
                    ui.snack("Linphone disconnected")
                })
        }
        sec.addView(access, ui.lp(t = 12))
        updateLinphoneInfo()
    }

    /** Saves the account if what was typed is complete; false (with a message) if it isn't. */
    private fun saveLinphone(): Boolean {
        val user = etLinUser ?: return true
        if (user.text.isBlank() && etLinIphone.text.isBlank()) return true // not used
        val me = LinphoneText.address(user.text)
        val iphone = LinphoneText.address(etLinIphone.text)
        val old = store.linphone()
        val password = etLinPassword.text.ifEmpty {
            old?.takeIf { me != null && it.user == me.first && it.domain == me.second }?.password ?: ""
        }
        val wrong = when {
            me == null -> "Enter SmsMail's Linphone username"
            iphone == null -> "Enter the iPhone's Linphone username"
            me.first.equals(iphone.first, ignoreCase = true) && me.second == iphone.second ->
                "SmsMail and the iPhone need an account each"
            password.isEmpty() -> "Enter the password of SmsMail's Linphone account"
            else -> null
        }
        if (wrong != null) { ui.snack(wrong); return false }
        store.setLinphone(Store.LinphoneAccount(me!!.first, me.second, password, "${iphone!!.first}@${iphone.second}"))
        etLinPassword.text = ""
        return true
    }

    private fun connectLinphone() {
        if (etLinUser?.text.isNullOrBlank()) return ui.snack("Enter SmsMail's Linphone username")
        if (!saveLinphone()) return
        if (!store.isLan()) return ui.snack("Tap Save to switch to iPhone mode and connect")
        LanService.start(this)
        LinphoneHub.reconnect(this)
        updateLinphoneInfo()
        ui.snack("Connecting…")
    }

    private fun linphoneTest(started: String, test: ((String) -> Unit) -> Unit) {
        if (!LinphoneHub.isActive(this)) return ui.snack("Connect Linphone first")
        ui.snack(started)
        test { msg -> runOnUiThread { if (!isFinishing) ui.snack(msg) } }
    }

    private fun updateLinphoneInfo() {
        if (etLinUser == null) return
        val p = ui.p
        etLinPassword.setSupporting(if (store.hasLinphone()) "Saved. Leave empty to keep it." else null)
        val on = LinphoneHub.isActive(this)
        val ok = on && LinphoneHub.isConnected
        linStatus.setSub(when {
            !store.hasLinphone() -> "Not set up"
            !store.isLan() -> "Not in use (choose iPhone and save)"
            else -> LinphoneHub.state
        } + (LinphoneHub.problem?.takeIf { on }?.let { "\n$it" } ?: "") +
            "\nCall audio: ${CallBridge.describe(this)}" + CallControl.answerLimit(this))
        if (ok) linStatus.setIcon(Icons.LINK, p.successContainer, p.onSuccessContainer)
        else linStatus.setIcon(Icons.LINK, p.secondaryContainer, p.onSecondaryContainer)
    }

    /** By name (survives IP changes); null without a local network. */
    private fun shortcutUrl(): String? =
        Net.baseUrl()?.let { ShortcutGuide.shortcutUrl(Net.nameBaseUrl(store.lanHost()), store.lanKey()) }

    private fun phoneUrl() = Net.phoneUrl(store.lanHost(), store.lanKey())

    private fun updateLanInfo() {
        if (!::lanUrl.isInitialized) return
        val base = Net.baseUrl()
        if (base == null) {
            lanNoNet.visibility = View.VISIBLE
            lanQrBox.visibility = View.GONE
            lanUrls.visibility = View.GONE
            qrView.setImageDrawable(null)
            updateLanCallInfo()
            updateBarkInfo()
            return
        }
        lanNoNet.visibility = View.GONE
        lanQrBox.visibility = View.VISIBLE
        lanUrls.visibility = View.VISIBLE
        val key = store.lanKey()
        lanUrl.text = ShortcutGuide.shortcutUrl(Net.nameBaseUrl(store.lanHost()), key)
        lanIpUrl.text = ShortcutGuide.shortcutUrl(base, key)
        // The QR code uses the IP address: it works even before the iPhone has seen the name.
        qrView.setImageBitmap(Qr.bitmap(ShortcutGuide.setupUrl(base, key), qrSize))
        updateLanCallInfo()
        updateBarkInfo()
    }

    private fun updateBarkInfo() {
        if (!::barkStatus.isInitialized) return
        barkKeyView.text = store.barkCryptoKey()
        val devices = store.barkDevices()
        val ok = store.barkLastOk()
        val err = store.barkLastError()
        val fmt = java.text.SimpleDateFormat("HH:mm, d MMM", java.util.Locale.getDefault())
        val p = ui.p
        when {
            devices.isEmpty() -> {
                barkStatus.setSub("Not set up. Scan the QR code above with the iPhone and follow the Bark steps.")
                barkStatus.setIcon(Icons.BELL, p.secondaryContainer, p.onSecondaryContainer)
            }
            err != null -> {
                barkStatus.setSub("iPhones: ${devices.size}. Problem: $err")
                barkStatus.setIcon(Icons.WARNING, p.errorContainer, p.onErrorContainer)
            }
            else -> {
                barkStatus.setSub("iPhones: ${devices.size}. " +
                    if (ok > 0) "Last notification: ${fmt.format(java.util.Date(ok))}" else "Nothing sent yet")
                barkStatus.setIcon(Icons.BELL, p.successContainer, p.onSuccessContainer)
            }
        }
    }

    private fun copyBarkKey() {
        (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager)
            .setPrimaryClip(ClipData.newPlainText("Bark key", store.barkCryptoKey()))
        ui.snack("Copied. The setup page on the iPhone has a Copy button too.")
    }

    private fun barkTest() {
        ui.snack("Sending…")
        Thread {
            val msg = try { BarkPush.test(this) } catch (e: Exception) { "Not sent: ${e.javaClass.simpleName}" }
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                ui.snack(msg)
                updateBarkInfo()
            }
        }.start()
    }

    private fun confirmBarkReset() {
        ui.dialog(
            "Disconnect Bark?",
            "SmsMail forgets the iPhone and makes a new encryption key. To use Bark again, scan the QR code and " +
                "do the Bark steps again, including pasting the new key.",
            Icons.DELETE, confirm = "Disconnect", cancel = "Cancel", danger = true,
            onConfirm = {
                store.resetBark()
                updateBarkInfo()
                ui.snack("Bark disconnected")
            },
        )
    }

    private fun updateLanCallInfo() {
        if (!::lanPhoneView.isInitialized) return
        lanPhoneView.text = phoneUrl()
        val pages = WebHub.count
        lanCallStatus.setSub("SIM Phone pages open: $pages (${PhoneServer.state})\nCall audio: ${CallBridge.describe(this)}" +
            CallControl.answerLimit(this))
        val p = ui.p
        if (pages > 0) lanCallStatus.setIcon(Icons.PHONE, p.successContainer, p.onSuccessContainer)
        else lanCallStatus.setIcon(Icons.PHONE, p.secondaryContainer, p.onSecondaryContainer)
    }

    private fun copyPhoneUrl() {
        (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager)
            .setPrimaryClip(ClipData.newPlainText("SIM Phone", phoneUrl()))
        ui.snack("Copied. Open it in Safari on the iPhone after installing the certificate.")
    }

    private fun copyUrl() {
        val url = shortcutUrl() ?: return ui.snack("Connect to Wi-Fi or turn on the hotspot first")
        (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager)
            .setPrimaryClip(ClipData.newPlainText("Shortcut URL", url))
        ui.snack("Copied")
    }

    private fun showGuide() {
        ui.dialog("iPhone setup", ShortcutGuide.plainText(shortcutUrl(), phoneUrl(), store.barkCryptoKey()), Icons.HELP, selectable = true)
    }

    private fun confirmNewKey() {
        ui.dialog(
            "Create a new access key?",
            "The current Shortcut URL and SIM Phone link stop working, and Bark can no longer re-register with " +
                "this phone. Bark notifications keep arriving. Scan the QR code again to update the iPhone.",
            Icons.KEY, confirm = "New key", cancel = "Cancel", danger = true,
            onConfirm = {
                store.regenerateLanKey()
                updateLanInfo()
                ui.snack("New key created")
            },
        )
    }

    // ---- Email ----

    private fun buildEmailSection(sec: LinearLayout) {
        sec.addView(ui.header("Email"))
        hint(sec, "Forwards each SMS and call alert as an email through iCloud or Gmail. Needs an app-specific password.")
        val g = ui.group()
        val b = g.block(ui.col(), pad = 16)
        val email = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
        etSender = ui.Field("Sender email", email).apply {
            setSupporting("The iCloud or Gmail account that sends")
            text = store.sender() ?: ""
        }
        b.addView(etSender, ui.lp())
        etPassword = ui.Field("App-specific password", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        passwordHint()
        b.addView(etPassword, ui.lp(t = 8))
        etRecipient = ui.Field("Recipient email", email).apply {
            setSupporting("The iPhone or Android mailbox that receives")
            text = store.recipient() ?: ""
        }
        b.addView(etRecipient, ui.lp(t = 8))
        b.addView(ui.text("Receiver", T.TITLE_M, ui.p.onSurface), ui.lp(t = 20, l = 4))
        receiverSeg = ui.Segmented(listOf("iPhone (iCloud)", "Android (Gmail)"), if (store.receiver() == "android") 1 else 0) {}
        b.addView(receiverSeg, ui.lp(t = 12, b = 4))
        sec.addView(g, ui.lp())
    }

    private fun passwordHint() {
        etPassword.setSupporting(if (store.hasPassword()) "Saved. Leave empty to keep it." else null)
    }

    // ---- Saving ----

    /** Contacts is optional: it only adds the caller's name. Call alerts work without it. */
    private val CALL_PERMISSIONS = arrayOf(
        Manifest.permission.READ_PHONE_STATE,
        Manifest.permission.READ_CALL_LOG,
        Manifest.permission.READ_CONTACTS
    )

    private fun hasCallPermissions(): Boolean {
        val phoneOk = Compat.hasPermission(this, Manifest.permission.READ_PHONE_STATE)
        val logOk = Compat.hasPermission(this, Manifest.permission.READ_CALL_LOG)
        return phoneOk && logOk
    }

    private fun themeValue() = themeValues[theme.selected]

    private fun save() {
        if (isReceiverChosen()) {
            val previous = store.theme()
            store.setRole(Store.ROLE_RECEIVER)
            store.savePreferences(store.delivery(), themeValue(), store.receiver(), store.isCallAlertsEnabled())
            Queue.resume(this)
            toast("Saved")
            if (store.theme() != previous) recreate() else finish()
            return
        }
        store.setRole(Store.ROLE_SENDER)
        val lan = isLan()
        val s = etSender.text.trim()
        val r = etRecipient.text.trim()
        val p = etPassword.text
        val emailValid = s.contains("@") && r.contains("@") && (p.isNotEmpty() || store.hasPassword())

        if (isEmail()) {
            if (!s.contains("@") || !r.contains("@")) {
                ui.snack("Enter valid sender and recipient addresses"); return
            }
            if (p.isEmpty() && !store.hasPassword()) {
                ui.snack("Enter the app-specific password"); return
            }
        }

        if (lan && !saveLinphone()) return

        val previousTheme = store.theme()
        val themeValue = themeValue()
        val receiverValue = if (receiverSeg.selected == 1) "android" else "iphone"

        try {
            // On LAN the email account is optional: keep it only if it's complete.
            if (emailValid) store.saveEmail(s, p, r)
            store.savePreferences(
                when {
                    lan -> Store.DELIVERY_LAN
                    isPair() -> Store.DELIVERY_PAIR
                    else -> Store.DELIVERY_EMAIL
                },
                themeValue, receiverValue, cbCallAlerts.isChecked
            )
            store.barkCriticalCalls = cbCriticalCalls.isChecked
        } catch (e: Exception) {
            ui.snack("Could not save: ${e.javaClass.simpleName}"); return
        }
        etPassword.text = ""
        passwordHint()

        Queue.resume(this) // start/stop the LAN server and re-run anything that was stuck

        // Android 13+: the LAN server's status notification needs this permission.
        // Close the screen once the user has answered.
        if (!isEmail() && Build.VERSION.SDK_INT >= 33 &&
            !Compat.hasPermission(this, Manifest.permission.POST_NOTIFICATIONS)
        ) {
            toast("Saved")
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 3)
            return
        }
        toast("Saved")
        if (store.theme() != previousTheme) {
            recreate()
        } else {
            finish()
        }
    }

    // ---- Paired Android: SIM phone ----

    private fun buildPairSection(sec: LinearLayout) {
        val p = ui.p
        sec.addView(ui.header("Paired Android phone"))
        hint(sec, "Install SmsMail on the phone you carry too, choose \"Is the phone I carry\" there, and type " +
            "this code. Both phones must be on the same Wi-Fi, or the other phone on this phone's hotspot. " +
            "You can then read and send texts, and take and make calls, from the other phone.")
        val g = ui.group()
        val code = g.block(ui.col())
        code.addView(ui.text("Pairing code", T.TITLE_M, p.onSurface), ui.lp())
        pairCodeView = ui.text("", T.HEADLINE_S, p.primary).apply {
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
        }
        code.addView(pairCodeView, ui.lp(t = 8))
        code.addView(ui.note("Type it on the phone you carry."), ui.lp(t = 4))
        pairStatus = ui.row("Status", "", Icons.LINK)
        g.addView(pairStatus, ui.lp())
        sec.addView(g, ui.lp())

        val actions = ui.group()
        actions.action(Icons.WAVES, "Test call audio", "Call bridge", opens = true) {
            startActivity(Intent(this, AudioTestActivity::class.java))
        }
        actions.action(Icons.REFRESH, "New pairing code", "Unpairs the other phone", danger = true) {
            ui.dialog(
                "Create a new pairing code?", "The other phone will disconnect until you type the new code there.",
                Icons.REFRESH, confirm = "New code", cancel = "Cancel", danger = true,
                onConfirm = {
                    store.regeneratePairCode()
                    if (store.isPairSender()) { PairService.stop(this); PairService.start(this) }
                    updatePairInfo()
                },
            )
        }
        if (Compat.hasRuntimePermissions) {
            actions.grant(Icons.CHAT, "Allow text messages", "Read and send", listOf(
                Manifest.permission.RECEIVE_SMS, Manifest.permission.READ_SMS,
                Manifest.permission.SEND_SMS, Manifest.permission.READ_CONTACTS,
            ), 5)
        }
        callControls(actions)
        sec.addView(actions, ui.lp(t = 12))
    }

    /** Permission and call-audio rows for relaying calls (paired Android or iPhone page). */
    private fun callControls(g: Kit.Group) {
        if (Compat.hasRuntimePermissions) {
            val perms = mutableListOf(Manifest.permission.READ_PHONE_STATE, Manifest.permission.READ_CALL_LOG,
                Manifest.permission.CALL_PHONE)
            if (Build.VERSION.SDK_INT >= 26) perms += Manifest.permission.ANSWER_PHONE_CALLS
            g.grant(Icons.CALL, "Allow phone", "Ring, answer and make calls", perms, 5)
            g.grant(Icons.MIC, "Allow microphone", "Call audio", listOf(Manifest.permission.RECORD_AUDIO), 5)
        }
        rootRows += g.action(Icons.SHIELD, "Call audio with root", "", opens = true) { rootDialog() }
        refreshRoot()
        g.action(Icons.ACCESSIBILITY, "Call audio without root", "Accessibility → SmsMail call audio (speakerphone)", opens = true) {
            ui.dialog(
                "Call audio on the SIM phone",
                "Android only lets an app use the microphone during a phone call if it is an " +
                    "accessibility service. SmsMail's reads nothing on your screen.\n\nWith it on, a call you " +
                    "take on the other phone or the iPhone is put on this phone's speaker: this phone's microphone hears the " +
                    "caller and its speaker plays your voice. Keep this phone out of a closed bag during calls.\n\n" +
                    "On Android 13+, if the switch is greyed out: App info → ⋮ → Allow restricted settings.",
                Icons.ACCESSIBILITY, confirm = "Open Accessibility", cancel = "Cancel",
                onConfirm = { try { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) } catch (_: Exception) { } },
            )
        }
    }

    /** Rows that show whether this phone uses root for call audio (one per delivery method). */
    private val rootRows = ArrayList<Kit.Row>()

    private fun refreshRoot() {
        if (RootPipe.supported(this)) {
            for (r in rootRows) r.setSub(if (RootPipe.isOn(this)) "On"
                else "Tap to turn on: carries the call's own sound, and answers calls. For a rooted phone")
            return
        }
        val s = RootSetup.state(this)
        for (r in rootRows) {
            r.setSub(when (s) {
                RootSetup.State.ON -> "On"
                RootSetup.State.RESTART_TO_FINISH -> "Restart this phone to finish"
                RootSetup.State.RESTART_TO_REMOVE -> "Restart this phone to finish removing it"
                RootSetup.State.NO_EFFECT -> "Installed, but Android didn't accept it"
                RootSetup.State.OFF -> "Clearest sound. For a rooted phone; not needed with a call bridge"
            })
        }
    }

    /** Phones where root access is enough: no module and no restart. */
    private fun rootPipeDialog() {
        if (RootPipe.isOn(this)) return ui.dialog(
            "Call audio with root is on", "SmsMail uses root during calls you take on the iPhone, to join the call's sound " +
                "and to answer.\n\nNow: ${CallBridge.describe(this)}.",
            Icons.SHIELD, confirm = "Turn off", cancel = "Close", danger = true,
            onConfirm = { RootPipe.turnOff(this); refreshRoot() },
        )
        ui.dialog(
            "Call audio with root", "For this phone's audio chip, root access is all SmsMail needs: nothing is installed and " +
                "no restart. During a call you take on the iPhone, a small program joins the call's own sound to it and " +
                "silences this phone's microphone. It puts everything back when the call ends.\n\nYour root app will ask to " +
                "allow SmsMail. Allow it for good, or calls can't be answered while this phone is locked.",
            Icons.SHIELD, confirm = "Turn on", cancel = "Cancel",
            onConfirm = {
                ui.snack("Asking for root…")
                Thread {
                    val err = RootPipe.turnOn(this)
                    runOnUiThread { if (!isFinishing) { refreshRoot(); ui.snack(err ?: "Call audio with root is on") } }
                }.start()
            },
        )
    }

    private fun rootDialog() {
        if (RootPipe.supported(this)) return rootPipeDialog()
        val undo = "\n\nTo undo it, tap here again or remove \"SmsMail call audio\" in your root app."
        when (RootSetup.state(this)) {
            RootSetup.State.OFF -> ui.dialog(
                "Call audio with root",
                "For a phone that is already rooted with Magisk, KernelSU or APatch. SmsMail adds a small module that " +
                    "makes it a system app, so it can carry the call's own sound instead of using the speaker and " +
                    "microphone.\n\nYour root app will ask to allow SmsMail, and the phone has to restart once. " +
                    "How well it works depends on the phone's audio hardware. If you use an ESP32 call bridge, you don't need this." + undo,
                Icons.SHIELD, confirm = "Install", cancel = "Cancel", onConfirm = { runRoot { RootSetup.install(this) } },
            )
            RootSetup.State.NO_EFFECT -> ui.dialog(
                "Android didn't accept it",
                "The module is installed, but SmsMail still isn't a system app. Check that \"SmsMail call audio\" is " +
                    "switched on in your root app's modules. It switches itself off if the phone didn't start properly " +
                    "with it. KernelSU also needs a module that mounts system files.\n\nYou can install it again here.",
                Icons.WARNING, confirm = "Install again", cancel = "Cancel", onConfirm = { runRoot { RootSetup.install(this) } },
            )
            RootSetup.State.ON -> ui.dialog(
                "Call audio with root is on",
                "SmsMail is a system app on this phone.\n\nNow: ${CallBridge.describe(this)}.",
                Icons.SHIELD, confirm = "Remove", cancel = "Close", danger = true,
                onConfirm = { runRoot { RootSetup.remove(this) } },
            )
            RootSetup.State.RESTART_TO_FINISH, RootSetup.State.RESTART_TO_REMOVE -> restartDialog()
        }
    }

    private fun restartDialog() = ui.dialog(
        "Restart this phone?", "The change takes effect after a restart.",
        Icons.REFRESH, confirm = "Restart now", cancel = "Later",
        onConfirm = {
            Thread {
                val err = RootSetup.restartPhone()
                if (err != null) runOnUiThread { if (!isFinishing) ui.snack(err) }
            }.start()
        },
    )

    /** Root work off the main thread: the root app may be asking the user. */
    private fun runRoot(work: () -> String?) {
        ui.snack("Asking for root…")
        Thread {
            val err = work()
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                refreshRoot()
                if (err != null) ui.snack(err) else restartDialog()
            }
        }.start()
    }

    private fun updatePairInfo() {
        val p = ui.p
        refreshRoot()
        if (::pairCodeView.isInitialized) {
            pairCodeView.text = PairCrypto.format(store.pairCode())
            val link = when {
                SenderHub.isConnected -> "connected (${SenderHub.receiverAddress})"
                store.isPairSender() -> PairService.state
                else -> "not in use (choose Paired Android phone and save)"
            }
            pairStatus.setSub("Other phone: $link\nCall audio: ${CallBridge.describe(this)}" +
                CallControl.answerLimit(this))
            if (SenderHub.isConnected) pairStatus.setIcon(Icons.LINK, p.successContainer, p.onSuccessContainer)
            else pairStatus.setIcon(Icons.LINK, p.secondaryContainer, p.onSecondaryContainer)
        }
        if (::receiverStatus.isInitialized) {
            val paired = store.isReceiver() && store.isPaired()
            receiverStatus.setSub(when {
                !paired -> "Not paired"
                ReceiverHub.isConnected -> "Paired and connected to your SIM phone"
                else -> "Paired. ${PairService.state.replaceFirstChar { it.uppercase() }}"
            } + if (BridgeHub.isConnected || store.bridgeSeen()) {
                "\nCall bridge: " + if (BridgeHub.isConnected) BridgeHub.describe() else PairService.bridgeState
            } else "")
            when {
                !paired -> receiverStatus.setIcon(Icons.LINK, p.warningContainer, p.onWarningContainer)
                ReceiverHub.isConnected -> receiverStatus.setIcon(Icons.LINK, p.successContainer, p.onSuccessContainer)
                else -> receiverStatus.setIcon(Icons.LINK, p.secondaryContainer, p.onSecondaryContainer)
            }
        }
    }

    // ---- Paired Android: the phone you carry ----

    private fun buildReceiverSection(sec: LinearLayout) {
        sec.addView(ui.header("Pair with your SIM phone"))
        hint(sec, "On the phone with the SIM: Settings → Delivery method → Paired Android phone. " +
            "Type the pairing code it shows here. Both phones need the same Wi-Fi, or this phone on the " +
            "SIM phone's hotspot; they find each other again whenever the network changes.")
        val g = ui.group()
        val b = g.block(ui.col(), pad = 16)
        etPairCode = ui.Field(
            "Pairing code",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS,
            monospace = true,
        ).apply { setSupporting("XXXX-XXXX-XXXX-XXXX, shown on the SIM phone") }
        b.addView(etPairCode, ui.lp())
        b.addView(ui.button("Pair", B.FILLED, Icons.LINK) { pairReceiver() }, ui.lp(Kit.WRAP, Kit.WRAP, t = 12, g = Gravity.RIGHT))
        receiverStatus = ui.row("Status", "", Icons.LINK)
        g.addView(receiverStatus, ui.lp())
        sec.addView(g, ui.lp())

        sec.addView(ui.header("Call bridge"))
        hint(sec, "An ESP32 that carries calls between the phones over Bluetooth. You don't need one if the SIM phone " +
            "is rooted and has \"Call audio with root\" on.")
        val actions = ui.group()
        actions.addView(ui.switchRow("Take calls through the call bridge",
            "When one is connected. Off: calls come straight from the SIM phone", Icons.ROUTER, store.useBridge()) { on ->
            store.setUseBridge(on)
            if (!on) BridgeHub.disconnect()
            PairService.reconnectNow()
            updatePairInfo()
        }.first, ui.lp())
        actions.action(Icons.WAVES, "Test call audio", "Through the call bridge", opens = true) {
            startActivity(Intent(this, AudioTestActivity::class.java))
        }
        actions.action(Icons.ROUTER, "Update call bridge firmware", "Over Wi-Fi from a file", opens = true) {
            startActivity(Intent(this, BridgeUpdateActivity::class.java))
        }
        if (Compat.hasRuntimePermissions) {
            val perms = mutableListOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.READ_CONTACTS)
            if (Build.VERSION.SDK_INT >= 33) perms += Manifest.permission.POST_NOTIFICATIONS
            actions.grant(Icons.MIC, "Allow microphone, contacts and notifications", "Talk, see names and get alerts", perms, 6)
        }
        actions.action(Icons.DELETE, "Unpair", "Forget the SIM phone", danger = true) {
            store.setReceiverCode(null)
            ReceiverHub.disconnect()
            updatePairInfo()
            ui.snack("Unpaired")
        }
        sec.addView(actions, ui.lp())
    }

    private fun pairReceiver() {
        val code = PairCrypto.normalize(etPairCode.text)
            ?: return ui.snack("That code isn't complete: it has 16 letters and digits")
        store.setRole(Store.ROLE_RECEIVER)
        store.setReceiverCode(code)
        etPairCode.text = ""
        PairService.stop(this)
        Queue.resume(this) // stops SIM-phone services, starts the receiver link
        ui.snack("Paired. Looking for your SIM phone…")
        updatePairInfo()
        if (Compat.hasRuntimePermissions && !Compat.hasPermission(this, Manifest.permission.RECORD_AUDIO)) {
            val perms = mutableListOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.READ_CONTACTS)
            if (Build.VERSION.SDK_INT >= 33) perms += Manifest.permission.POST_NOTIFICATIONS
            requestPermissions(perms.toTypedArray(), 6)
        }
    }

    // ---- Building blocks ----

    private fun section(parent: LinearLayout) = ui.col().also { parent.addView(it, ui.lp()) }

    private fun hint(parent: LinearLayout, label: String) {
        parent.addView(ui.note(label), ui.lp(l = 16, r = 16, b = 12))
    }

    /** Action row; [opens] adds a chevron for rows that lead to another screen. */
    private fun Kit.Group.action(
        icon: String, title: String, sub: String? = null, danger: Boolean = false, opens: Boolean = false, onClick: () -> Unit,
    ): Kit.Row {
        val p = ui.p
        val r = if (danger) ui.Row(title, sub, icon, onClick, p.errorContainer, p.onErrorContainer).apply { this.title.setTextColor(p.error) }
        else ui.row(title, sub, icon, onClick)
        if (opens) r.chevron()
        addView(r, ui.lp())
        return r
    }

    /** Row that asks for [perms]; shows a check once they are all granted. */
    private fun Kit.Group.grant(icon: String, title: String, sub: String, perms: List<String>, code: Int) {
        val r = action(icon, title, sub) { if (Build.VERSION.SDK_INT >= 23) requestPermissions(perms.toTypedArray(), code) }
        grants += Grant(r, perms)
    }

    private fun refreshGrants() {
        for (g in grants) {
            val ok = g.perms.all { Compat.hasPermission(this, it) }
            g.row.setTrailing(if (ok) ui.statusIcon(true) else null)
        }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
