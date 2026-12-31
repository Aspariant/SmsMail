package app.smsmail

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import java.util.concurrent.Executors

/**
 * Keeps the LAN server running in the background. Android requires a visible
 * notification for this; it shows the address the iPhone connects to.
 * Runs only while the delivery method is LAN.
 *
 * Also runs, while in LAN mode:
 *  - an mDNS responder, so the iPhone finds this phone as smsmail-xxxx.local
 *    even after its IP address changes;
 *  - the HTTPS phone page (PhoneServer) for answering and making calls on the iPhone;
 *  - the link to the Linphone app on the iPhone (LinphoneHub), if it is set up.
 */
class LanService : Service() {

    companion object {
        const val PORT = 8765
        private const val CHANNEL = "lan_server"
        private const val NOTIFICATION_ID = 1

        /** Shown on the status screen. */
        @Volatile var state: String = "stopped"
            private set

        /** "answering as smsmail-xxxx.local", or why not. */
        @Volatile var nameState: String = "stopped"
            private set

        fun start(ctx: Context) {
            try {
                Compat.startForegroundService(ctx, Intent(ctx, LanService::class.java))
                if (state == "stopped") state = "starting"
            } catch (e: Exception) {
                // Android blocks starting it from the background unless the app is
                // exempt from battery optimization.
                Store(ctx).fail("Could not start LAN server (${e.javaClass.simpleName}). Open the app and allow battery optimization exemption.")
            }
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, LanService::class.java))
        }
    }

    private var server: LanServer? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    // Used on [worker] only.
    private var mdns: MdnsResponder? = null
    private var phone: PhoneServer? = null
    @Volatile private var alive = true
    private var netWatch: NetWatch? = null
    /** Private IPs the phone page's certificate was made for. */
    private var certIps: Set<String> = emptySet()
    /** mDNS and the phone page set up sockets and certificates: keep that off the main thread. */
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "smsmail-lan").apply { isDaemon = true } }
    private val main = Handler(Looper.getMainLooper())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        goForeground()

        // Keeps Wi-Fi from sleeping, so the iPhone can always reach this phone.
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        @Suppress("DEPRECATION")
        wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "smsmail:lan")
            .apply { setReferenceCounted(false); acquire() }
        // Many phones drop multicast packets (mDNS questions) while the screen is off without this.
        multicastLock = try {
            wm.createMulticastLock("smsmail:mdns").apply { setReferenceCounted(false); acquire() }
        } catch (_: Exception) { null }

        server = try {
            LanServer(applicationContext, PORT).also { it.start() }
        } catch (e: Exception) {
            state = "error: port $PORT unavailable (${e.javaClass.simpleName})"
            Store(this).fail("LAN server could not listen on port $PORT: ${e.javaClass.simpleName}")
            null
        }
        if (server != null) state = "running"

        nameState = "starting"
        networkChanged()
        netWatch = NetWatch(applicationContext) { networkChanged() }.also { it.start() }
        BarkPush.watchInternet(applicationContext)
        LinphoneHub.sync(applicationContext)
    }

    /** Runs on [worker]. */
    private fun refreshName(host: String) {
        val m = mdns ?: MdnsResponder(host).also { mdns = it }
        m.restart()
        nameState = if (m.running) "answering as ${m.hostName}" else "waiting for Wi-Fi or hotspot"
    }

    /** (Re)starts the phone page with a certificate for the current addresses. Runs on [worker]. */
    private fun startPhone(host: String) {
        val ips = Net.lanAddresses().map { it.addr }.filter { CertMaker.isPrivate(it) }
        val ipSet = ips.mapNotNull { it.hostAddress }.toSet()
        if (phone != null && ipSet == certIps) return
        try {
            val ssl = LocalCa.sslContext(applicationContext, "$host.local", ips)
            // Open calls keep their connection; only the listening socket changes.
            phone?.stop(closePages = false)
            phone = PhoneServer(applicationContext).also { it.start(ssl) }
            certIps = ipSet
        } catch (e: Exception) {
            phone = null
            Store(this).fail("Phone page could not start on port ${PhoneServer.PORT}: ${e.javaClass.simpleName}")
        }
    }

    /** At start, and when Wi-Fi changes: announce the new address and update the certificate. */
    private fun networkChanged() {
        if (!alive) return
        val host = Store(this).lanHost()
        try {
            worker.execute {
                if (!alive) return@execute
                refreshName(host)
                startPhone(host)
                BarkPush.flush(applicationContext)
                // The notification shows the address.
                main.post { if (alive) goForeground() }
            }
        } catch (_: Exception) { } // shutting down
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!Store(this).isLan()) {
            stopSelf()
            return START_NOT_STICKY
        }
        // The IP may have changed since the service started.
        goForeground()
        return START_STICKY
    }

    override fun onDestroy() {
        alive = false
        state = "stopped"
        netWatch?.stop()
        netWatch = null
        BarkPush.unwatchInternet()
        LinphoneHub.stop()
        server?.stop()
        server = null
        // After anything already queued, so nothing is started again behind our back.
        worker.execute {
            mdns?.stop()
            phone?.stop(closePages = true)
            mdns = null
            phone = null
        }
        worker.shutdown()
        nameState = "stopped"
        wifiLock?.let { if (it.isHeld) it.release() }
        multicastLock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }

    private fun goForeground() {
        val n = buildNotification()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, n)
        }
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            Compat.immutableFlag() or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val where = if (Net.baseUrl() == null) "Waiting for Wi-Fi or hotspot"
            else "Listening on ${Net.nameBaseUrl(Store(this).lanHost())} (${Net.localIpv4()})"
        val builder = Compat.notificationBuilder(
            this, CHANNEL, "LAN server",
            "Shown while SmsMail waits for your iPhone on the local network"
        )
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle("Forwarding to iPhone over local network")
            .setContentText(where)
            .setContentIntent(open)
            .setOngoing(true)
        if (Build.VERSION.SDK_INT >= 17) builder.setShowWhen(false)
        return builder.build()
    }
}
