package app.smsmail

import android.app.Activity
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.WindowManager
import android.view.View
import android.widget.TextView
import org.json.JSONObject
import java.io.File

/**
 * Sends new firmware to the ESP32 call bridge over Wi-Fi (bridge-firmware/main/ota.c),
 * so it can stay by the router. Choose the .bin the firmware build makes
 * (build/smsmail-bridge.bin). The bridge checks it, restarts into it, and goes
 * back to the old firmware by itself if the new one doesn't come up.
 *
 * From adb (debug builds): push the file to this app's files folder and pass its name:
 *   adb push smsmail-bridge.bin /sdcard/Android/data/app.smsmail/files/
 *   adb shell am start -n app.smsmail/.BridgeUpdateActivity --es file smsmail-bridge.bin
 */
class BridgeUpdateActivity : Activity() {

    companion object {
        const val EXTRA_FILE = "file"
        private const val PICK = 51
        private const val MAX_SIZE = 0x1E0000 // one app slot
    }

    private lateinit var ui: Kit
    private lateinit var out: TextView
    private lateinit var bar: LinearProgress
    private lateinit var bridgeRow: Kit.Row
    private lateinit var chooseBtn: android.widget.Button
    private var size = 0
    private var busy = false
        set(v) { field = v; if (::chooseBtn.isInitialized) chooseBtn.isEnabled = !v }

    override fun onCreate(savedInstanceState: Bundle?) {
        ui = Kit.install(this)
        super.onCreate(savedInstanceState)
        title = "Call bridge firmware"
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val top = ui.TopBar("Call bridge firmware", back = true)
        val page = ui.scrollPage(top, largeTitle = "Call bridge firmware")
        val col = page.column
        col.addView(ui.note("Installs new firmware on the call bridge over Wi-Fi. Choose the " +
            "smsmail-bridge.bin file from the firmware build. Calls through the bridge stop for about half a " +
            "minute while it restarts. If the new firmware doesn't start properly, the bridge goes back to the old one."),
            ui.lp(l = 4, r = 4, b = 16))

        val g = ui.group()
        bridgeRow = ui.row("Call bridge", "", Icons.ROUTER)
        g.addView(bridgeRow, ui.lp())
        val status = g.block(ui.col())
        out = ui.text("Choose the firmware file to start.", Kit.T.BODY_M, ui.p.onSurface).apply { setTextIsSelectable(true) }
        status.addView(out, ui.lp())
        bar = ui.progress().apply { visibility = View.GONE }
        status.addView(bar, ui.lp(t = 16))
        col.addView(g, ui.lp())

        chooseBtn = ui.button("Choose firmware file", Kit.B.FILLED, Icons.UPLOAD) {
            if (busy) return@button
            // The document picker arrived in Android 4.4; before that, any file manager will do.
            val action = if (Build.VERSION.SDK_INT >= 19) Intent.ACTION_OPEN_DOCUMENT else Intent.ACTION_GET_CONTENT
            try {
                startActivityForResult(Intent(action).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                }, PICK)
            } catch (_: Exception) {
                ui.snack("No app to choose files with")
            }
        }
        col.addView(chooseBtn, ui.lp(t = 16))
        ui.setContent(page.view)
        ui.enter(col)
        showVersion()

        val debuggable = applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
        val name = intent?.getStringExtra(EXTRA_FILE)
        if (debuggable && name != null) {
            val f = File(getExternalFilesDir(null), File(name).name)
            if (f.isFile) send(f.readBytes()) else say("No file $name in ${f.parent}")
        }
    }

    override fun onDestroy() {
        BridgeHub.otaListener = null
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data
        if (requestCode != PICK || resultCode != RESULT_OK || uri == null) return
        val bytes = try {
            contentResolver.openInputStream(uri)?.use { it.readBytes() }
        } catch (_: Exception) { null }
        if (bytes == null) say("Couldn't read that file") else send(bytes)
    }

    private fun showVersion() {
        val v = BridgeHub.status.optString("version")
        val p = ui.p
        val s = if (!BridgeHub.isConnected) "The call bridge isn't connected right now."
            else "The bridge runs firmware ${v.ifEmpty { "?" }}."
        bridgeRow.setSub(s)
        if (BridgeHub.isConnected) {
            bridgeRow.setIcon(Icons.ROUTER, p.successContainer, p.onSuccessContainer)
            bridgeRow.setTrailing(ui.statusIcon(true))
        } else {
            bridgeRow.setIcon(Icons.ROUTER, p.warningContainer, p.onWarningContainer)
            bridgeRow.setTrailing(ui.statusIcon(false))
        }
        Log.i(CallBridge.TAG, "bridge update: $s")
    }

    private fun send(image: ByteArray) {
        // An ESP32 app image starts with 0xE9.
        if (image.size < 1024 || image.size > MAX_SIZE || image[0] != 0xE9.toByte()) {
            say("That isn't call bridge firmware (choose build/smsmail-bridge.bin)")
            return
        }
        size = image.size
        BridgeHub.otaListener = { msg -> onReply(msg) }
        val err = BridgeHub.updateFirmware(image)
        if (err != null) { say(err); return }
        busy = true
        progress(0f)
        say("Sending ${size / 1024} KB to the bridge…")
    }

    private fun onReply(msg: JSONObject) {
        when (msg.optString("state")) {
            "ready" -> { progress(0f); say("Sending ${size / 1024} KB to the bridge…") }
            "progress" -> {
                if (size > 0) progress(msg.optInt("got").toFloat() / size)
                say("Sent ${msg.optInt("got") / 1024} of ${size / 1024} KB…")
            }
            "done" -> {
                busy = false
                progress(1f)
                say("Done. The bridge is restarting into the new firmware and reconnects in about half a minute.")
            }
            "error" -> {
                busy = false
                bar.visibility = View.GONE
                say("The update didn't go through: ${msg.optString("message")}. The bridge keeps its current firmware.")
            }
        }
    }

    private fun progress(f: Float) {
        bar.visibility = View.VISIBLE
        bar.progress = f
    }

    private fun say(s: String) {
        out.text = s
        Log.i(CallBridge.TAG, "bridge update: $s")
    }
}
