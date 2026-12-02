package com.pixeleye.silenteye.service

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * Resolves the device's local Wi-Fi (or hotspot/LAN) IPv4 address using [ConnectivityManager]
 * on API 29+ without relying on deprecated `WifiManager.connectionInfo`.
 */
object NetworkUtils {

    fun getLocalWifiIpAddress(context: Context): String? {
        val cm = context.applicationContext
            .getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

        if (cm != null) {
            val activeNetwork = cm.activeNetwork
            val activeCaps = activeNetwork?.let { cm.getNetworkCapabilities(it) }
            if (activeNetwork != null && activeCaps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) {
                extractSiteLocalIpv4(cm.getLinkProperties(activeNetwork))?.let { return it }
            }

            @Suppress("DEPRECATION")
            for (network in cm.allNetworks) {
                val caps = cm.getNetworkCapabilities(network) ?: continue
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                    extractSiteLocalIpv4(cm.getLinkProperties(network))?.let { return it }
                }
            }
        }

        // Fallback via NetworkInterface (covers local Wi-Fi hotspots/ap0 and USB/Ethernet LAN).
        return findInterfaceIpv4()
    }

    fun registerWifiIpObserver(
        context: Context,
        onIpChanged: (String?) -> Unit
    ): ConnectivityManager.NetworkCallback? {
        val cm = context.applicationContext
            .getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return null

        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .build()

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                onIpChanged(getLocalWifiIpAddress(context))
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                onIpChanged(extractSiteLocalIpv4(linkProperties) ?: getLocalWifiIpAddress(context))
            }

            override fun onLost(network: Network) {
                onIpChanged(getLocalWifiIpAddress(context))
            }
        }

        runCatching { cm.registerNetworkCallback(request, callback) }
            .onFailure { return null }
        return callback
    }

    fun unregisterNetworkObserver(
        context: Context,
        callback: ConnectivityManager.NetworkCallback?
    ) {
        if (callback == null) return
        val cm = context.applicationContext
            .getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return
        runCatching { cm.unregisterNetworkCallback(callback) }
    }

    private fun extractSiteLocalIpv4(linkProperties: LinkProperties?): String? {
        if (linkProperties == null) return null
        val addresses = linkProperties.linkAddresses.map { it.address }
        return addresses
            .filterIsInstance<Inet4Address>()
            .firstOrNull { !it.isLoopbackAddress && it.isSiteLocalAddress }
            ?.hostAddress
            ?: addresses
                .filterIsInstance<Inet4Address>()
                .firstOrNull { !it.isLoopbackAddress }
                ?.hostAddress
    }

    private fun findInterfaceIpv4(): String? {
        val interfaces = runCatching { NetworkInterface.getNetworkInterfaces()?.toList() }
            .getOrNull()
            ?: return null

        val preferred = interfaces.filter { iface ->
            iface.isUp && !iface.isLoopback &&
                (iface.name.startsWith("wlan") ||
                    iface.name.startsWith("ap") ||
                    iface.name.startsWith("eth"))
        }

        val candidates = preferred + interfaces.filter { it.isUp && !it.isLoopback }
        for (iface in candidates) {
            val addr = iface.inetAddresses.toList()
                .filterIsInstance<Inet4Address>()
                .firstOrNull { !it.isLoopbackAddress && it.isSiteLocalAddress }
            if (addr != null) return addr.hostAddress
        }
        return null
    }
}
