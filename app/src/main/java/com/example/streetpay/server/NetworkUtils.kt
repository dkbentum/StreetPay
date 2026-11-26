package com.example.streetpay.server

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Log
import java.net.Inet4Address
import java.net.NetworkInterface

object NetworkUtils {
    private const val TAG = "NetworkUtils"

    fun dashboardUrl(context: Context, port: Int): String? =
        wifiIpAddress(context)?.let { "http://$it:$port" }

    /**
     * IPv4 address of the Wi-Fi network the phone is joined to. Falls back to the phone's own
     * hotspot interface (when the phone *is* the access point), then null.
     */
    fun wifiIpAddress(context: Context): String? {
        try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            @Suppress("DEPRECATION")
            val networks = cm.allNetworks
            for (network in networks) {
                val caps = cm.getNetworkCapabilities(network) ?: continue
                if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                    !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                ) continue
                val address = cm.getLinkProperties(network)?.linkAddresses
                    ?.map { it.address }
                    ?.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
                if (address != null) return address.hostAddress
            }
        } catch (e: Exception) {
            Log.e(TAG, "Could not read Wi-Fi link properties", e)
        }
        return hotspotAddress()
    }

    private fun hotspotAddress(): String? = try {
        NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            .filter { it.isUp && !it.isLoopback }
            .filter { iface -> HOTSPOT_PREFIXES.any { iface.name.startsWith(it) } }
            .flatMap { it.inetAddresses.toList() }
            .firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
            ?.hostAddress
    } catch (e: Exception) {
        Log.e(TAG, "Could not read network interfaces", e)
        null
    }

    private val HOTSPOT_PREFIXES = listOf("ap", "swlan", "wlan", "softap")
}
