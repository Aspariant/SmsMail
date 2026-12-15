package app.smsmail

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONObject

/**
 * Receiver side of the link to the ESP32 call bridge (bridge-firmware/).
 *
 * The bridge is paired with the SIM phone over Bluetooth as a hands-free
 * unit, like a car kit, so the SIM phone itself answers, rejects, dials and
 * carries the call audio on any Android version. It speaks the same encrypted
 * protocol and call messages as the SIM phone's app.
 *
 * While the bridge is connected and has the SIM phone, calls go through it and
 * the SIM phone app's call messages are ignored, so nothing rings twice. Texts
 * always go through the SIM phone app (ReceiverHub).
 */
object BridgeHub : PairLink.Listener, BridgeAudio.Listener {

    private lateinit var app: Context
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var link: PairLink? = null
    /** Call audio over UDP; until the bridge answers on it, audio uses the link. */
    @Volatile var audio: BridgeAudio? = null
        private set
    private val pending = ByteArray(BridgeAudio.PCM_BYTES)
    private var pendingLen = 0

    /** The audio test (AudioTestActivity) takes the bridge's audio while it runs. */
    @Volatile var testSink: ((kind: Int, pcm: ByteArray, lost: Int) -> Unit)? = null
    /** Answers to {"t":"stats"}, for the audio test. */
    @Volatile var statsListener: ((JSONObject) -> Unit)? = null

    /** A firmware update in progress (BridgeUpdateActivity): the image, and who hears how it goes. */
    private var otaImage: ByteArray? = null
    @Volatile var otaListener: ((JSONObject) -> Unit)? = null
    private const val TYPE_FIRMWARE = 3
    private const val OTA_CHUNK = 4096

    /**
     * Sends new firmware to the bridge (bridge-firmware/main/ota.c). The bridge
     * answers {"t":"ota","state":"ready|progress|done|error"} through [otaListener].
     */
    fun updateFirmware(image: ByteArray): String? {
        val l = link ?: return "The call bridge isn't connected"
        if (CallManager.state != CallManager.State.IDLE && CallManager.state != CallManager.State.ENDED) {
            return "Update the bridge after the call"
        }
        val sha = java.security.MessageDigest.getInstance("SHA-256").digest(image)
        otaImage = image
        l.send(JSONObject().put("t", "ota").put("size", image.size).put("sha256", sha.joinToString("") { "%02x".format(it) }))
        return null
    }

    /** The bridge's last status: "phone" (connected / connecting / disconnected), signal, battery… */
    @Volatile var status: JSONObject = JSONObject()
        private set

    val isConnected: Boolean get() = link?.closed == false

    /** Connected, and the SIM phone is connected to it over Bluetooth: calls go this way. */
    val handlesCalls: Boolean get() = isConnected && status.optString("phone") == "connected"

    fun init(ctx: Context) {
        if (!::app.isInitialized) app = ctx.applicationContext
    }

    fun attach(ch: SecureChannel): PairLink {
        val l = PairLink(ch, this)
        link?.close()
        audio?.close()
        audio = null
        status = JSONObject()
        link = l
        val host = ch.remoteHost
        if (ch.audioSendKey != null && ch.audioRecvKey != null && host != null) {
            audio = try {
                BridgeAudio(host, ch.audioSendKey, ch.audioRecvKey, this).also { it.start() }
            } catch (_: Exception) { null }
        }
        l.start()
        l.send(JSONObject().put("t", "status"))
        changed()
        return l
    }

    fun disconnect() {
        link?.close()
    }

    /** Wi-Fi changed: drop a link whose local address is gone, so we reconnect at once. */
    fun networkChanged() {
        val l = link ?: return
        val local = l.localAddress ?: return
        val stillHere = try {
            java.net.NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                .any { nif -> nif.inetAddresses.toList().any { it.hostAddress == local } }
        } catch (_: Exception) { true }
        if (!stillHere) l.close()
    }

    fun send(msg: JSONObject): Boolean = link?.send(msg) ?: false

    /** 20 ms frames from the microphone; sent over UDP in pairs once the bridge has answered there. */
    fun sendAudio(pcm: ByteArray) {
        val a = audio
        if (a == null || !a.working) { link?.sendAudio(pcm); return }
        var full: ByteArray? = null
        synchronized(pending) {
            System.arraycopy(pcm, 0, pending, pendingLen, minOf(pcm.size, pending.size - pendingLen))
            pendingLen += pcm.size
            if (pendingLen >= pending.size) { full = pending.copyOf(); pendingLen = 0 }
        }
        full?.let { a.send(BridgeAudio.KIND_AUDIO, it) }
    }

    /** With each heartbeat: keeps the bridge sure of our UDP address. */
    fun keepAlive() { audio?.hello() }

    /** One line for the status screens. */
    fun describe(): String {
        if (!isConnected) return "not connected"
        val s = status
        return when (s.optString("phone")) {
            "connected" -> buildString {
                append("connected to ").append(s.optString("phoneName").ifEmpty { "the SIM phone" })
                val op = s.optString("operator")
                if (op.isNotEmpty()) append(", ").append(op)
                if (s.has("signal")) append(", signal ").append(s.optInt("signal")).append("/5")
                if (s.has("battery")) append(", battery ").append(s.optInt("battery")).append("/5")
            }
            "connecting" -> "connected, looking for the SIM phone over Bluetooth"
            else -> "connected, but the SIM phone isn't connected to it over Bluetooth"
        }
    }

    private fun changed() {
        main.post { ReceiverHub.notifyListeners("bridge", status) }
        PairService.refresh(app)
    }

    override fun onJson(link: PairLink, msg: JSONObject) {
        if (link !== this.link) return
        when (msg.optString("t")) {
            "ping" -> link.send(JSONObject().put("t", "pong"))
            "status" -> {
                val wasHandling = handlesCalls
                status = msg
                changed()
                // The SIM phone dropped off Bluetooth in the middle of a bridge call.
                if (wasHandling && !handlesCalls) main.post { CallManager.linkLost(app, CallManager.Via.BRIDGE) }
                main.post { CallManager.bridgeStatus(msg) }
            }
            "stats" -> main.post { statsListener?.invoke(msg) }
            "ota" -> {
                if (msg.optString("state") == "ready") {
                    // Queue the whole image now, in order; the link sends it as fast as the bridge writes it.
                    val img = otaImage
                    otaImage = null
                    if (img != null) {
                        var off = 0
                        while (off < img.size) {
                            link.sendFrame(TYPE_FIRMWARE, img.copyOfRange(off, minOf(off + OTA_CHUNK, img.size)))
                            off += OTA_CHUNK
                        }
                    }
                }
                main.post { otaListener?.invoke(msg) }
            }
            "item" -> {
                if (msg.optString("kind") != "call") return
                val q = msg.optString("q")
                // "time" is 0 when the bridge's clock isn't set; "ago" is always right.
                val time = if (msg.has("ago")) System.currentTimeMillis() - msg.optLong("ago") else msg.optLong("time")
                main.post {
                    try {
                        ReceiverNotify.missedCall(app, msg.optString("number"), msg.optString("name"), time)
                    } catch (_: Exception) { }
                    link.send(JSONObject().put("t", "ack").put("q", q))
                }
            }
            "call" -> main.post { CallManager.onRemote(app, msg, CallManager.Via.BRIDGE) }
            "callError" -> main.post { CallManager.onRemoteError(app, msg.optString("message"), CallManager.Via.BRIDGE) }
        }
    }

    /** Call audio over the link (the bridge's fallback before UDP works). */
    override fun onAudio(link: PairLink, pcm: ByteArray) {
        if (link !== this.link) return
        val t = testSink
        if (t != null) t(BridgeAudio.KIND_AUDIO, pcm, 0) else CallManager.audioFrom(CallManager.Via.BRIDGE, pcm)
    }

    /** Call audio over UDP: 40 ms, played as two 20 ms frames. */
    override fun onPacket(kind: Int, pcm: ByteArray, lost: Int) {
        val t = testSink
        if (t != null) { t(kind, pcm, lost); return }
        if (kind != BridgeAudio.KIND_AUDIO) return
        if (lost > 0) CallManager.audioLost(CallManager.Via.BRIDGE, lost * 2)
        val half = pcm.size / 2
        CallManager.audioFrom(CallManager.Via.BRIDGE, pcm.copyOfRange(0, half))
        CallManager.audioFrom(CallManager.Via.BRIDGE, pcm.copyOfRange(half, pcm.size))
    }

    override fun onClosed(link: PairLink) {
        if (link !== this.link) return
        this.link = null
        audio?.close()
        audio = null
        status = JSONObject()
        // Usually a Wi-Fi blip: the bridge holds the call a moment for us to reconnect.
        main.post { CallManager.linkLost(app, CallManager.Via.BRIDGE, mayReturn = true) }
        changed()
        PairService.reconnectNow()
    }
}
