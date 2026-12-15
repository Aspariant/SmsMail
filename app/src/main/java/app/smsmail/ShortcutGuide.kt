package app.smsmail

import org.json.JSONObject

/**
 * The iPhone setup steps. Shown in the app and on the setup page the iPhone
 * opens from the QR code, so both always say the same thing.
 */
object ShortcutGuide {

    /** The address the Bark app uses as its server (LanServer's /bark/… routes). */
    fun barkAddress(base: String, key: String) = "$base/bark/$key"

    /** Opens Bark and adds [address] as its server. */
    fun barkAddLink(address: String) = "bark://addserver?address=" + java.net.URLEncoder.encode(address, "UTF-8")

    val barkSteps = listOf(
        "Install Bark from the App Store (free, open source).",
        "Tap \"Add SmsMail to Bark\". Bark opens and adds this phone as its server. Allow notifications, and " +
            "access to the local network if iOS asks.",
        "Copy the encryption key. In Bark, open Encryption Settings, choose Algorithm AES256 and Mode GCM, " +
            "paste the key and tap Done. Texts and calls are encrypted with this key, so only Bark on your iPhone can read them.",
        "Tap \"Send test notification\".",
    )

    val barkNotes = listOf(
        "Bark notifications arrive through Apple's push service, like any app's, even when the iPhone is locked or " +
            "away from this Wi-Fi. Both phones need internet (mobile data or Wi-Fi) for this.",
        "Calls ring for up to 30 seconds with Bark's call sound. The ring is withdrawn when the call is answered and " +
            "becomes a missed call otherwise. Tap it to open SIM Phone and answer (set up SIM Phone below first).",
        "While the iPhone is switched off or offline, Apple keeps only the latest notification for it. Earlier ones are lost.",
        "If this phone has no internet, texts wait here and the iPhone Shortcut (below, optional) can still fetch them over Wi-Fi.",
    )

    /** Ready-made SmsMail shortcut. On import it asks for the Shortcut URL and the Wi-Fi name. */
    const val ICLOUD_SHORTCUT = "https://www.icloud.com/shortcuts/ffa3ff1e25aa48df8899342de6cf1d65"

    /** The URL the Shortcut polls. Replies with JSON: {"text":…} for a message, {} for nothing. */
    fun shortcutUrl(base: String, key: String) = "$base/next?key=$key"

    fun setupUrl(base: String, key: String) = "$base/setup?key=$key"

    val steps = listOf(
        "Copy the Shortcut URL.",
        "Get the SmsMail shortcut and tap \"Add Shortcut\".",
        "When it asks, paste the Shortcut URL, then type the exact name of the Wi-Fi network both phones use " +
            "(this phone's hotspot name, if the iPhone joins its hotspot).",
        "Run the shortcut once and allow the network and notification prompts.",
    )

    val automationIntro =
        "iOS can't keep a shortcut running forever, so let automations restart it. Starting it while it's " +
            "already running is harmless: the new copy takes over and the old one stops."

    val automations = listOf(
        "Shortcuts → Automation → + → Wi-Fi → the same network (or this phone's hotspot) → Run Immediately → turn off Notify When Run → SmsMail.",
        "+ → App → apps you open often (Messages, WhatsApp, Safari…) → Is Opened → Run Immediately → SmsMail.",
        "+ → Charger → Is Connected → Run Immediately → SmsMail.",
    )

    val notes = listOf(
        "Nothing is lost when iOS stops the shortcut: messages wait on this phone until it runs again.",
        "SmsMail forwards SMS and normal phone calls to this phone's SIM. WhatsApp and other internet calls are not detected.",
        "The Shortcut URL uses this phone's network name (smsmail-….local), so it keeps working when the IP address " +
            "changes. If the setup page had to fall back to an IP address, run the setup again after the IP changes.",
    )

    /** Answering and making calls on the iPhone, through the SIM phone. */
    val callSteps = listOf(
        "Tap \"Install certificate\" and allow the download.",
        "Open Settings → Profile Downloaded (or General → VPN & Device Management), choose the SmsMail certificate and tap Install.",
        "Settings → General → About → Certificate Trust Settings → turn on the SmsMail certificate.",
        "Tap \"Open SIM Phone\", allow the microphone, and keep that Safari tab open. Calls to this phone's SIM ring there, " +
            "and you can dial out from its keypad.",
    )

    val callNotes = listOf(
        "The certificate is made on this phone and only works for names ending in .local and local network addresses, " +
            "so it can't vouch for any real website.",
        "iOS doesn't let a web page ring while Safari is closed or the iPhone is locked. The Shortcut still notifies you " +
            "of the call; open SIM Phone to answer. Tick \"Keep the screen on\" on the page while you wait for a call.",
        "The page says how call audio reaches you. If this phone can't pass call audio on, you can still answer and hang up " +
            "from the iPhone and talk on this phone.",
    )

    fun plainText(shortcutUrl: String?, phoneUrl: String? = null, barkKey: String? = null): String = buildString {
        appendLine("Easiest: scan the QR code in Settings with the iPhone camera. It opens a page that does the setup with you.")
        appendLine()
        appendLine("NOTIFICATIONS WITH BARK (recommended)")
        appendLine("On the setup page (QR code), under \"Notifications with Bark\":")
        barkSteps.forEachIndexed { i, s -> appendLine("${i + 1}. $s") }
        if (barkKey != null) {
            appendLine()
            appendLine("Encryption key:")
            appendLine(barkKey)
        }
        appendLine()
        barkNotes.forEach { appendLine("• $it") }
        appendLine()
        appendLine("IPHONE SHORTCUT (optional backup)")
        appendLine("Shortcut URL:")
        appendLine(shortcutUrl ?: "(connect this phone to Wi-Fi or turn on its hotspot first)")
        appendLine()
        appendLine("SmsMail shortcut:")
        appendLine(ICLOUD_SHORTCUT)
        appendLine()
        steps.forEachIndexed { i, s -> appendLine("${i + 1}. $s") }
        appendLine()
        appendLine("RUN IT AUTOMATICALLY")
        appendLine(automationIntro)
        automations.forEach { appendLine("• $it") }
        appendLine()
        notes.forEach { appendLine("• $it") }
        appendLine()
        appendLine("CALLS ON THE IPHONE (optional)")
        appendLine("On the setup page (QR code), under \"Calls on this iPhone\":")
        callSteps.forEachIndexed { i, s -> appendLine("${i + 1}. $s") }
        if (phoneUrl != null) {
            appendLine()
            appendLine("SIM Phone page:")
            appendLine(phoneUrl)
        }
        appendLine()
        callNotes.forEach { appendLine("• $it") }
    }

    /**
     * The setup page. It first offers addresses with this phone's .local name
     * and checks, from the iPhone, that the name resolves; if it doesn't, it
     * switches to IP addresses.
     */
    fun html(
        nameUrl: String,
        ipUrl: String,
        pingUrl: String,
        certUrl: String,
        phoneUrl: String,
        host: String,
        fingerprint: String,
        waiting: Int,
        barkNameAddress: String,
        barkIpAddress: String,
        barkKey: String,
        /** Same-origin paths for the page's script. */
        barkStatusPath: String,
        barkTestPath: String,
    ): String {
        fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
        fun list(tag: String, items: List<String>) =
            "<$tag>" + items.joinToString("") { "<li>${esc(it)}</li>" } + "</$tag>"
        fun js(s: String) = JSONObject.quote(s).replace("<", "\\u003c")
        val h = esc(host)
        val copy = "var u=this.previousElementSibling;u.focus();u.setSelectionRange(0,u.value.length);" +
            "document.execCommand('copy');this.textContent='Copied ✓'"
        return """<!doctype html>
<html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>SmsMail setup</title>
<style>
:root{color-scheme:light dark}
body{font:17px/1.45 -apple-system,system-ui,sans-serif;margin:0 auto;padding:20px;max-width:640px}
.ok,.warn,.info{padding:10px 12px;border-radius:10px}
.ok{background:#e7f6ec;color:#14532d}.warn{background:#fff4e0;color:#5b3a00}.info{background:#eef2f7;color:#334}
@media (prefers-color-scheme:dark){.ok{background:#173a24;color:#c9f0d6}.warn{background:#3d2c0a;color:#fde3b0}.info{background:#22262d;color:#cdd}}
input{width:100%;box-sizing:border-box;font:15px ui-monospace,Menlo,monospace;padding:12px;border-radius:10px;border:1px solid #888}
.btn{display:inline-block;margin-top:8px;font:inherit;padding:12px 18px;border-radius:12px;border:0;background:#0a84ff;color:#fff;text-decoration:none}
.green{background:#34c759}.grey{background:#8e8e93}
li{margin:8px 0} h2{margin-top:28px} h3{margin-top:20px}
code{font:13px ui-monospace,Menlo,monospace;word-break:break-all}
</style></head><body>
<h1>SmsMail → iPhone</h1>
<p class="ok">✅ This iPhone can reach SmsMail. Messages waiting: $waiting</p>
<p id="note" class="info">Checking that this iPhone can find $h…</p>

<h2>1. Notifications with Bark</h2>
<p>Texts and calls from this phone's SIM appear as notifications from the free Bark app, even when the iPhone is locked.</p>
<ol>
<li>${esc(barkSteps[0])}<br><a class="btn" href="${esc(Bark.APP_STORE)}">Get Bark</a></li>
<li>${esc(barkSteps[1])}<br><a id="bl" class="btn" href="${esc(barkAddLink(barkNameAddress))}">Add SmsMail to Bark</a></li>
<li>${esc(barkSteps[2])}<br><input id="bk" readonly value="${esc(barkKey)}" onclick="this.setSelectionRange(0,this.value.length)">
<button class="btn" onclick="$copy">Copy key</button></li>
<li>${esc(barkSteps[3])}<br><button id="bt" class="btn green">Send test notification</button></li>
</ol>
<p id="bs" class="info">Bark: checking…</p>
${list("ul", barkNotes)}
<p>Bark server address, if Bark asks for it: <code id="ba">${esc(barkNameAddress)}</code></p>

<h2>2. Calls on this iPhone (optional)</h2>
<p>Answer, decline and make calls with this phone's SIM from a Safari page. Safari only allows the microphone on a
secure page, so the iPhone first needs to trust a certificate made by this phone. Do this once:</p>
<a class="btn" href="${esc(certUrl)}">Install certificate</a>
${list("ol", callSteps)}
<a class="btn green" href="${esc(phoneUrl)}">Open SIM Phone</a>
${list("ul", callNotes)}
<p>Certificate fingerprint (SHA-256), shown under the profile's More Details:<br><code>${esc(fingerprint)}</code></p>

<h2>3. iPhone Shortcut (optional backup)</h2>
<p>Without Bark, or when this phone has no internet, a shortcut can fetch texts over Wi-Fi instead.</p>
<h3>Copy the Shortcut URL</h3>
<input id="u" readonly value="${esc(nameUrl)}" onclick="this.setSelectionRange(0,this.value.length)">
<button class="btn" onclick="$copy">Copy URL</button>
<h3>Add the shortcut</h3>
<a class="btn" href="$ICLOUD_SHORTCUT">Get the SmsMail shortcut</a>
${list("ol", steps.drop(1))}
<h3>Run it automatically</h3>
<p>${esc(automationIntro)}</p>
${list("ul", automations)}
<h3>Good to know</h3>
${list("ul", notes)}
<script>
(function () {
  var ipUrl = ${js(ipUrl)}, ping = ${js(pingUrl)}, host = ${js(host)};
  var barkIp = ${js(barkIpAddress)}, barkLinkIp = ${js(barkAddLink(barkIpAddress))};
  var u = document.getElementById('u'), note = document.getElementById('note');
  var done = false;
  function good() {
    if (done) return; done = true;
    note.className = 'ok';
    note.textContent = '✓ The addresses below use ' + host + ', so they keep working when this phone’s IP address changes.';
  }
  function fallback() {
    if (done) return; done = true;
    u.value = ipUrl;
    document.getElementById('bl').href = barkLinkIp;
    document.getElementById('ba').textContent = barkIp;
    note.className = 'warn';
    note.textContent = 'This iPhone couldn’t find ' + host + ' on this network, so the addresses below use the IP address. ' +
      'Run the setup again if the IP address changes.';
  }
  if (location.hostname === host) good(); else {
    setTimeout(fallback, 5000);
    try {
      fetch(ping, { cache: 'no-store' }).then(function (r) { return r.json(); })
        .then(function (j) { if (j && j.ok) good(); else fallback(); }, fallback);
    } catch (e) { fallback(); }
  }

  var bs = document.getElementById('bs'), bt = document.getElementById('bt'), holdUntil = 0;
  function status() {
    if (Date.now() < holdUntil) return; // keep the test result on screen for a while
    fetch(${js(barkStatusPath)}, { cache: 'no-store' }).then(function (r) { return r.json(); }).then(function (j) {
      if (!j.devices) { bs.className = 'info'; bs.textContent = 'Bark: not added yet. Do steps 1 and 2.'; }
      else if (j.error) { bs.className = 'warn'; bs.textContent = 'Bark added. Last problem: ' + j.error; }
      else { bs.className = 'ok'; bs.textContent = '✓ Bark added' + (j.lastOk ? ', last notification sent ' + j.lastOk : '') + '.'; }
    }, function () {});
  }
  status(); setInterval(status, 3000);
  bt.onclick = function () {
    bt.disabled = true; bt.textContent = 'Sending…'; holdUntil = Date.now() + 70000;
    fetch(${js(barkTestPath)}, { cache: 'no-store' }).then(function (r) { return r.json(); }).then(function (j) {
      bs.className = j.ok ? 'ok' : 'warn'; bs.textContent = j.message;
    }, function () { bs.className = 'warn'; bs.textContent = 'Couldn’t reach SmsMail.'; })
      .then(function () { holdUntil = Date.now() + 15000; bt.disabled = false; bt.textContent = 'Send test notification'; });
  };
})();
</script>
</body></html>"""
    }
}
