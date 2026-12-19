package app.dash.home

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import java.net.Inet4Address

/**
 * The phone as the car sees it over Wi-Fi. On the phone's hotspot the phone is the network's gateway,
 * so the gateway's address is where Android Auto's head unit server listens.
 */
object PhoneWifi {
    private fun cm(ctx: Context) = ctx.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private fun wm(ctx: Context) = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager

    @Suppress("DEPRECATION")
    private fun wifiNetwork(ctx: Context): Network? {
        val cm = cm(ctx)
        return cm.allNetworks.firstOrNull { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true }
    }

    /** The gateway of the Wi-Fi network the car is on, or null when it is on none. */
    fun phoneIp(ctx: Context): String? {
        val net = wifiNetwork(ctx) ?: return null
        cm(ctx).getLinkProperties(net)?.routes
            ?.firstOrNull { it.isDefaultRoute && it.gateway is Inet4Address }
            ?.gateway?.hostAddress
            ?.let { return it }
        @Suppress("DEPRECATION")
        val g = wm(ctx).dhcpInfo?.gateway ?: 0
        if (g == 0) return null
        return "${g and 0xff}.${g shr 8 and 0xff}.${g shr 16 and 0xff}.${g ushr 24 and 0xff}"
    }

    /** The Wi-Fi network's name, or null when Android hides it. */
    fun ssid(ctx: Context): String? {
        @Suppress("DEPRECATION")
        val s = wm(ctx).connectionInfo?.ssid?.trim('"') ?: return null
        return s.takeIf { it.isNotEmpty() && it != "<unknown ssid>" }
    }

    /** Calls [onJoin] on a binder thread each time the car joins a Wi-Fi network. */
    fun watch(ctx: Context, onJoin: () -> Unit) {
        val request = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()
        cm(ctx).registerNetworkCallback(request, object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = onJoin()
        })
    }
}
