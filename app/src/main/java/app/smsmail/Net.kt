package app.smsmail

import java.net.Inet4Address
import java.net.NetworkInterface

object Net {
    /**
     * This phone's address that the iPhone can reach, e.g. "192.168.1.23".
     *
     * Order: this phone's own hotspot first (the iPhone usually joins it when the
     * two phones are carried together), then the Wi-Fi network it is connected
     * to. Mobile-data interfaces are ignored: their private 10.x addresses are
     * not reachable from the iPhone.
     */
    fun localIpv4(): String? {
        val candidates = try {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { nif ->
                    nif.inetAddresses.toList()
                        .filterIsInstance<Inet4Address>()
                        .filter { it.isSiteLocalAddress }
                        .mapNotNull { addr -> addr.hostAddress?.let { nif.name to it } }
                }
        } catch (e: Exception) {
            emptyList()
        }
        return candidates
            .mapNotNull { (name, ip) -> rank(name, ip)?.let { it to ip } }
            .minByOrNull { it.first }?.second
    }

    /** Lower is better; null = not reachable from another device on the LAN. */
    private fun rank(name: String, ip: String): Int? = when {
        // Hotspot interfaces: ap0, ap_br_wlan2 (Pixel), swlan0 (Samsung), softap0.
        name.startsWith("ap") || name.startsWith("swlan") || name.startsWith("softap") -> 0
        // Some phones run the hotspot on a second Wi-Fi interface (wlan1, wlan2…).
        // As the hotspot owner this phone is the gateway, so its address ends in .1.
        name.startsWith("wlan") && name != "wlan0" && ip.endsWith(".1") -> 0
        name.startsWith("wlan") -> 1
        name.startsWith("eth") || name.startsWith("en") -> 2
        else -> null // rmnet/ccmni (mobile data), tun (VPN), dummy, …
    }

    fun baseUrl(): String? = localIpv4()?.let { "http://$it:${LanService.PORT}" }

    /** "http://smsmail-xxxx.local:8765": keeps working when the IP address changes. */
    fun nameBaseUrl(host: String) = "http://$host.local:${LanService.PORT}"

    /** The phone page for iPhone calls (HTTPS). */
    fun phoneUrl(host: String, key: String) = "https://$host.local:${PhoneServer.PORT}/phone?key=$key"

    /** One reachable IPv4 address of this phone, with its interface and network prefix. */
    class LanAddr(val nif: NetworkInterface, val addr: Inet4Address, val prefix: Int)

    /** Every address another device on the Wi-Fi or hotspot could reach, best first. */
    fun lanAddresses(): List<LanAddr> = try {
        NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { nif ->
                nif.interfaceAddresses.orEmpty().mapNotNull { ia ->
                    val a = ia.address as? Inet4Address ?: return@mapNotNull null
                    if (!a.isSiteLocalAddress) return@mapNotNull null
                    val r = rank(nif.name, a.hostAddress ?: "") ?: return@mapNotNull null
                    r to LanAddr(nif, a, ia.networkPrefixLength.toInt())
                }
            }
            .sortedBy { it.first }.map { it.second }
    } catch (_: Exception) {
        emptyList()
    }

    /** True when [other] is on the same subnet as [mine]. */
    fun sameSubnet(mine: LanAddr, other: java.net.InetAddress): Boolean {
        val b = (other as? Inet4Address)?.address ?: return false
        val a = mine.addr.address
        val bits = mine.prefix.coerceIn(0, 32)
        for (i in 0 until 4) {
            val maskBits = (bits - 8 * i).coerceIn(0, 8)
            val mask = (0xFF shl (8 - maskBits)) and 0xFF
            if ((a[i].toInt() and mask) != (b[i].toInt() and mask)) return false
        }
        return true
    }

    /** Changes whenever this phone's LAN addresses change. */
    fun signature(): String = lanAddresses().joinToString(",") { "${it.nif.name}=${it.addr.hostAddress}" }
}
