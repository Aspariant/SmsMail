package app.smsmail

import android.annotation.TargetApi
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper

/**
 * Calls [onChange] on the main thread, at most once per burst, when this
 * phone's local addresses may have changed: Wi-Fi joined or left, a new DHCP
 * lease, hotspot or USB tethering switched on or off.
 *
 * Android has no single event for "my IP changed", so this listens to the
 * broadcasts, to network callbacks on Android 5+, and also compares the
 * addresses every 30 s to catch anything the others miss.
 */
class NetWatch(private val ctx: Context, private val onChange: () -> Unit) {

    companion object {
        private const val SETTLE_MS = 1_500L
        private const val POLL_MS = 30_000L
    }

    private val main = Handler(Looper.getMainLooper())
    private var receiver: BroadcastReceiver? = null
    private var callback: Any? = null
    @Volatile private var lastSignature = ""
    private var started = false

    private val fire = Runnable {
        lastSignature = Net.signature()
        onChange()
    }

    private val poll = object : Runnable {
        override fun run() {
            if (!started) return
            Thread({
                if (Net.signature() != lastSignature) changed()
            }, "smsmail-netpoll").apply { isDaemon = true }.start()
            main.postDelayed(this, POLL_MS)
        }
    }

    fun start() {
        if (started) return
        started = true
        lastSignature = Net.signature()

        receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) = changed()
        }
        @Suppress("DEPRECATION")
        val filter = IntentFilter(ConnectivityManager.CONNECTIVITY_ACTION).apply {
            addAction(WifiManager.WIFI_STATE_CHANGED_ACTION)
            addAction(WifiManager.NETWORK_STATE_CHANGED_ACTION)
            addAction("android.net.wifi.WIFI_AP_STATE_CHANGED")
            addAction("android.net.conn.TETHER_STATE_CHANGED")
        }
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                ctx.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                ctx.registerReceiver(receiver, filter)
            }
        } catch (_: Exception) { receiver = null }

        if (Build.VERSION.SDK_INT >= 21) registerCallback()
        main.postDelayed(poll, POLL_MS)
    }

    fun stop() {
        started = false
        main.removeCallbacks(fire)
        main.removeCallbacks(poll)
        receiver?.let { try { ctx.unregisterReceiver(it) } catch (_: Exception) { } }
        receiver = null
        if (Build.VERSION.SDK_INT >= 21) unregisterCallback()
    }

    /** Waits for the network to settle (a switch fires several events). */
    private fun changed() {
        main.removeCallbacks(fire)
        if (started) main.postDelayed(fire, SETTLE_MS)
    }

    @TargetApi(21)
    private fun registerCallback() {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        // Local networks often have no internet (a phone hotspot without data,
        // a travel router): don't require it.
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = changed()
            override fun onLost(network: Network) = changed()
            override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) = changed()
        }
        try {
            cm.registerNetworkCallback(request, cb)
            callback = cb
        } catch (_: Exception) { }
    }

    @TargetApi(21)
    private fun unregisterCallback() {
        val cb = callback as? ConnectivityManager.NetworkCallback ?: return
        callback = null
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        try { cm.unregisterNetworkCallback(cb) } catch (_: Exception) { }
    }
}
