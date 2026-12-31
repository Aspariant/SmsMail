package app.smsmail

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * Keeps the two Android phones connected, on both of them.
 *
 * SIM phone: listens on TCP 8766 for the receiver and answers discovery
 * broadcasts on UDP 8767.
 * Receiver: finds the SIM phone (broadcast, Wi-Fi gateway, last address) and
 * stays connected, reconnecting within seconds after Wi-Fi changes, the
 * hotspot restarts, or either phone moves to another network they share.
 * Both send a heartbeat every 10 s and drop a link that's silent for 35 s.
 */
class PairService : Service() {

    companion object {
        private const val CHANNEL = "pair_link"
        private const val NOTIFICATION_ID = 2
        private const val HEARTBEAT_MS = 10_000L
        private const val SILENT_LIMIT_MS = 35_000L

        @Volatile var state: String = "stopped"
            private set
        /** Receiver: the ESP32 call bridge link, for the status screens. */
        @Volatile var bridgeState: String = "not found"
            private set
        @Volatile private var instance: PairService? = null

        fun start(ctx: Context) {
            try {
                Compat.startForegroundService(ctx, Intent(ctx, PairService::class.java))
            } catch (e: Exception) {
                Store(ctx).fail("Could not start the pairing link (${e.javaClass.simpleName}). Open the app and allow the battery optimization exemption.")
            }
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, PairService::class.java))
        }

        /** Re-draws the status notification (connected / searching). */
        fun refresh(ctx: Context) {
            instance?.let { s -> s.handler.post { s.goForeground() } }
        }

        /** Receiver: try to connect right now instead of waiting for the next retry. */
        fun reconnectNow() {
            instance?.wake()
        }
    }

    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private lateinit var store: Store
    @Volatile private var running = false
    private var server: ServerSocket? = null
    private var responder: Discovery.Responder? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var worker: Thread? = null
    private val wakeLock = Object()
    private var netReceiver: BroadcastReceiver? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        store = Store(this)
        SenderHub.init(this)
        ReceiverHub.init(this)
        BridgeHub.init(this)
        goForeground()
        running = true

        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        @Suppress("DEPRECATION")
        wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "smsmail:pair")
            .apply { setReferenceCounted(false); acquire() }

        if (store.isReceiver()) startReceiver() else startSender(wm)

        // Wi-Fi joined / left, hotspot on / off: look for the other phone again at once.
        netReceiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                if (store.isReceiver()) { ReceiverHub.networkChanged(); BridgeHub.networkChanged() } else refresh(c)
                wake()
            }
        }
        @Suppress("DEPRECATION")
        val filter = IntentFilter(ConnectivityManager.CONNECTIVITY_ACTION).apply {
            addAction(WifiManager.WIFI_STATE_CHANGED_ACTION)
            addAction("android.net.wifi.WIFI_AP_STATE_CHANGED")
        }
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(netReceiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(netReceiver, filter)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!store.isReceiver() && !store.isPairSender()) {
            stopSelf()
            return START_NOT_STICKY
        }
        goForeground()
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        instance = null
        wake()
        try { server?.close() } catch (_: IOException) { }
        responder?.stop()
        netReceiver?.let { try { unregisterReceiver(it) } catch (_: Exception) { } }
        ReceiverHub.disconnect()
        BridgeHub.disconnect()
        wifiLock?.let { if (it.isHeld) it.release() }
        multicastLock?.let { if (it.isHeld) it.release() }
        state = "stopped"
        super.onDestroy()
    }

    private fun wake() = synchronized(wakeLock) { wakeLock.notifyAll() }

    private fun sleep(ms: Long) = synchronized(wakeLock) {
        if (running) try { wakeLock.wait(ms) } catch (_: InterruptedException) { }
    }

    // ---- SIM phone ----

    private fun startSender(wm: WifiManager) {
        val secret = store.pairSecret() ?: return
        // Without this, many phones drop broadcast packets while the screen is off.
        multicastLock = wm.createMulticastLock("smsmail:discovery").apply { setReferenceCounted(false); acquire() }
        responder = Discovery.Responder(secret).also { it.start() }
        state = "waiting for the receiver"
        worker = Thread({ acceptLoop(secret) }, "smsmail-pair-accept").apply { isDaemon = true; start() }
        Thread({ heartbeatLoop() }, "smsmail-pair-heartbeat").apply { isDaemon = true; start() }
    }

    private fun acceptLoop(secret: ByteArray) {
        while (running) {
            val s = try {
                ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(PairCrypto.TCP_PORT), 8) }
            } catch (e: Exception) {
                state = "error: port ${PairCrypto.TCP_PORT} unavailable"
                sleep(5000); continue
            }
            server = s
            while (running && !s.isClosed) {
                val sock = try { s.accept() } catch (_: IOException) { break }
                Thread({ handshake(sock, secret) }, "smsmail-pair-hs").apply { isDaemon = true; start() }
            }
            try { s.close() } catch (_: IOException) { }
        }
    }

    private fun handshake(sock: Socket, secret: ByteArray) {
        try {
            sock.soTimeout = 10_000
            sock.tcpNoDelay = true
            val ch = SecureChannel.asSender(sock, secret)
            sock.soTimeout = SILENT_LIMIT_MS.toInt()
            SenderHub.attach(PairLink(ch, SenderHub))
            state = "connected"
        } catch (_: Exception) {
            try { Thread.sleep(1000) } catch (_: InterruptedException) { } // slows down guessing
            try { sock.close() } catch (_: IOException) { }
        }
    }

    private fun heartbeatLoop() {
        while (running) {
            sleep(HEARTBEAT_MS)
            if (!running) break
            SenderHub.send(org.json.JSONObject().put("t", "ping"))
            state = if (SenderHub.isConnected) "connected" else "waiting for the receiver"
        }
    }

    // ---- receiver ----

    private fun startReceiver() {
        state = if (store.isPaired()) "searching for the SIM phone" else "not paired"
        worker = Thread({ connectLoop() }, "smsmail-pair-connect").apply { isDaemon = true; start() }
        Thread({ bridgeLoop() }, "smsmail-bridge-connect").apply { isDaemon = true; start() }
    }

    /**
     * The ESP32 call bridge, if there is one: same pairing code, its own ports.
     * Looked for quietly in the background; once it has been seen, more often.
     */
    private fun bridgeLoop() {
        var backoff = 3000L
        while (running) {
            if (!store.useBridge()) {
                BridgeHub.disconnect() // in case it was switched off while we were connecting
                bridgeState = "switched off"; backoff = 3000L
                sleep(30_000); continue
            }
            val secret = store.pairSecret()
            if (secret == null || Net.localIpv4() == null) { sleep(30_000); continue }
            val link = connectBridge(secret)
            if (link == null) {
                if (bridgeState != "wrong pairing code") bridgeState = "not found"
                sleep(backoff)
                backoff = minOf(backoff * 2, if (store.bridgeSeen()) 20_000L else 60_000L)
                continue
            }
            backoff = 3000L
            bridgeState = "connected"
            refresh(this)
            while (running && !link.closed) {
                sleep(HEARTBEAT_MS)
                if (!store.useBridge()) { link.close(); break }
                if (System.currentTimeMillis() - link.lastReceived > SILENT_LIMIT_MS) link.close()
                else { link.send(org.json.JSONObject().put("t", "ping")); BridgeHub.keepAlive() }
            }
            if (running) { bridgeState = "reconnecting"; refresh(this) }
        }
    }

    private fun connectBridge(secret: ByteArray): PairLink? {
        for (host in Discovery.bridgeCandidates(secret, store.bridgeLastHost())) {
            if (!running) return null
            val sock = Socket()
            try {
                sock.connect(InetSocketAddress(host, PairCrypto.BRIDGE_TCP_PORT), 3000)
                sock.soTimeout = 10_000
                sock.tcpNoDelay = true
                val ch = SecureChannel.asReceiver(sock, secret, SecureChannel.BRIDGE_MAGIC)
                sock.soTimeout = SILENT_LIMIT_MS.toInt()
                store.setBridgeLastHost(host)
                return BridgeHub.attach(ch)
            } catch (e: IOException) {
                try { sock.close() } catch (_: IOException) { }
                if (e.message?.contains("pairing code") == true) bridgeState = "wrong pairing code"
            }
        }
        return null
    }

    private fun connectLoop() {
        var backoff = 2000L
        while (running) {
            val secret = store.pairSecret()
            if (secret == null) {
                state = "not paired"; refresh(this); sleep(30_000); continue
            }
            if (Net.localIpv4() == null) {
                state = "no Wi-Fi or hotspot"; refresh(this); sleep(15_000); continue
            }
            if (!state.startsWith("wrong")) state = "searching for the SIM phone"
            refresh(this)
            val link = connectOnce(secret)
            if (link == null) {
                sleep(backoff)
                backoff = minOf(backoff * 2, 15_000L)
                continue
            }
            backoff = 2000L
            state = "connected"
            refresh(this)
            // Stay here while the link lives, sending heartbeats.
            while (running && !link.closed) {
                sleep(HEARTBEAT_MS)
                if (System.currentTimeMillis() - link.lastReceived > SILENT_LIMIT_MS) link.close()
                else link.send(org.json.JSONObject().put("t", "ping"))
            }
            if (running) { state = "searching for the SIM phone"; refresh(this) }
        }
    }

    private fun connectOnce(secret: ByteArray): PairLink? {
        for (host in Discovery.candidates(this, secret, store.pairLastHost())) {
            if (!running) return null
            val sock = Socket()
            try {
                sock.connect(InetSocketAddress(host, PairCrypto.TCP_PORT), 3000)
                sock.soTimeout = 10_000
                sock.tcpNoDelay = true
                val ch = SecureChannel.asReceiver(sock, secret)
                sock.soTimeout = SILENT_LIMIT_MS.toInt()
                store.setPairLastHost(host)
                return ReceiverHub.attach(ch)
            } catch (e: IOException) {
                try { sock.close() } catch (_: IOException) { }
                if (e.message?.contains("pairing code") == true) state = "wrong pairing code"
            }
        }
        return null
    }

    // ---- notification ----

    private fun goForeground() {
        val n = buildNotification()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, n)
        }
    }

    private fun buildNotification(): Notification {
        val receiver = store.isReceiver()
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, if (receiver) MessagesActivity::class.java else MainActivity::class.java),
            Compat.immutableFlag() or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val title = if (receiver) {
            if (ReceiverHub.isConnected) "Connected to your SIM phone" else "Not connected to your SIM phone"
        } else {
            if (SenderHub.isConnected) "Forwarding calls and texts to your other phone" else "Waiting for your other phone"
        }
        val text = if (receiver) {
            when {
                ReceiverHub.isConnected && BridgeHub.handlesCalls -> "Texts come through here; calls through the call bridge"
                ReceiverHub.isConnected -> "Calls and texts come through here"
                BridgeHub.handlesCalls -> "Calls come through the call bridge. Texts: ${state}"
                else -> state.replaceFirstChar { it.uppercase() }
            }
        } else {
            Net.localIpv4()?.let { "On the local network at $it" } ?: "Turn on Wi-Fi or the hotspot"
        }
        val builder = Compat.notificationBuilder(this, CHANNEL, "Phone link",
            "Shown while SmsMail keeps your two phones connected")
            .setSmallIcon(android.R.drawable.stat_sys_phone_call_forward)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
        if (Build.VERSION.SDK_INT >= 17) builder.setShowWhen(false)
        return builder.build()
    }
}

/**
 * Foreground service that exists only during a relayed call, so Android lets
 * SmsMail use the microphone while the screen is off (type "microphone").
 */
class CallAudioService : Service() {
    companion object {
        private const val CHANNEL = "call_audio"
        private const val NOTIFICATION_ID = 3
        private const val EXTRA_TEXT = "text"

        private val lock = Any()
        /** Asked to start, not in the foreground yet. */
        private var pending = false
        private var stopWhenStarted = false

        fun start(ctx: Context, text: String) {
            synchronized(lock) { pending = true; stopWhenStarted = false }
            try {
                Compat.startForegroundService(ctx, Intent(ctx, CallAudioService::class.java).putExtra(EXTRA_TEXT, text))
            } catch (_: Exception) {
                synchronized(lock) { pending = false }
            }
        }

        fun stop(ctx: Context) {
            // Stopping a service started with startForegroundService() before it has
            // called startForeground() crashes the app on Android 8+. That happens when
            // call audio fails to open right after start(): let the service stop itself.
            synchronized(lock) {
                if (pending) { stopWhenStarted = true; return }
            }
            ctx.stopService(Intent(ctx, CallAudioService::class.java))
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val receiver = Store(this).isReceiver()
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, if (receiver) CallActivity::class.java else MainActivity::class.java),
            Compat.immutableFlag() or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val n = Compat.notificationBuilder(this, CHANNEL, "Call in progress", "Shown during a relayed call")
            .setSmallIcon(android.R.drawable.stat_sys_phone_call)
            .setContentTitle(intent?.getStringExtra(EXTRA_TEXT) ?: "Call in progress")
            .setContentIntent(open)
            .setOngoing(true)
            .build()
        try {
            when {
                Build.VERSION.SDK_INT >= 34 -> startForeground(NOTIFICATION_ID, n,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
                Build.VERSION.SDK_INT >= 30 -> startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
                else -> startForeground(NOTIFICATION_ID, n)
            }
        } catch (e: Exception) {
            // Android refused microphone use from the background; keep going without the type.
            try {
                if (Build.VERSION.SDK_INT >= 34) startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
                else startForeground(NOTIFICATION_ID, n)
            } catch (_: Exception) { stopSelf() }
            // With root the call's audio doesn't come from the microphone, so nothing is lost.
            if (receiver || CallBridge.mode(this) != CallBridge.MODE_SYSTEM) {
                Store(this).fail("Microphone blocked during a call: ${e.javaClass.simpleName}")
            }
        }
        synchronized(lock) {
            pending = false
            if (stopWhenStarted) { stopWhenStarted = false; stopSelf() }
        }
        return START_NOT_STICKY
    }
}
