package org.rtspmic.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import org.rtspmic.core.util.Logger
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * Tracks whether a LAN-capable network (Wi-Fi / Ethernet / USB tethering) is present and what our
 * IPv4 address is. Uses ConnectivityManager callbacks (ACCESS_NETWORK_STATE) and reads the address
 * from NetworkInterface, which needs no extra permission.
 */
class NetworkMonitor(
    context: Context,
    private val logger: Logger,
    private val onChange: (up: Boolean, ip: String?, ipChanged: Boolean) -> Unit
) {
    private val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val active = LinkedHashSet<Network>()
    private var registered = false

    @Volatile var isUp = false; private set
    @Volatile var ip: String? = null; private set
    @Volatile var lastChangeMillis = 0L; private set

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) { synchronized(active) { active.add(network) }; refresh("network available") }
        override fun onLost(network: Network) { synchronized(active) { active.remove(network) }; refresh("network lost") }
        override fun onLinkPropertiesChanged(network: Network, lp: android.net.LinkProperties) { refresh("link properties changed") }
    }

    @Synchronized
    fun start() {
        if (registered) return
        for (transport in intArrayOf(NetworkCapabilities.TRANSPORT_WIFI, NetworkCapabilities.TRANSPORT_ETHERNET)) {
            // Note: no INTERNET capability required, a LAN without internet access is fine for us.
            val req = NetworkRequest.Builder().addTransportType(transport).build()
            cm.registerNetworkCallback(req, callback)
        }
        registered = true
        refresh("monitor started")
    }

    @Synchronized
    fun stop() {
        if (!registered) return
        runCatching { cm.unregisterNetworkCallback(callback) }
        registered = false
    }

    /** Re-evaluates immediately (also used by the periodic health check). */
    fun refresh(reason: String) {
        val newIp = findLanAddress()
        val up = newIp != null
        val changedIp = newIp != ip
        val changedUp = up != isUp
        ip = newIp; isUp = up
        if (changedIp || changedUp) {
            lastChangeMillis = System.currentTimeMillis()
            logger.i(TAG, "Network ${if (up) "up" else "down"}, address ${newIp ?: "none"} ($reason)")
            onChange(up, newIp, changedIp)
        }
    }

    companion object {
        private const val TAG = "Network"

        /** Best IPv4 address of a non-mobile interface (wlan*, eth*, ap* for hotspot), or null. */
        fun findLanAddress(): String? {
            val candidates = ArrayList<Pair<Int, String>>()
            try {
                for (nif in NetworkInterface.getNetworkInterfaces() ?: return null) {
                    if (!nif.isUp || nif.isLoopback || nif.isVirtual) continue
                    val name = nif.name.lowercase()
                    val rank = when {
                        name.startsWith("wlan") -> 0
                        name.startsWith("eth") -> 1
                        name.startsWith("ap") || name.startsWith("swlan") -> 2
                        name.startsWith("rndis") || name.startsWith("usb") -> 3
                        else -> continue // rmnet*/ccmni*/dummy*/tun*: mobile data or VPN, not our LAN
                    }
                    for (a in nif.inetAddresses) {
                        if (a is Inet4Address && !a.isLoopbackAddress && !a.isLinkLocalAddress) candidates += rank to a.hostAddress!!
                    }
                }
            } catch (e: Exception) {
                return null
            }
            return candidates.minByOrNull { it.first }?.second
        }
    }
}
