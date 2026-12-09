package com.driftmode.telemetry

import java.net.Inet4Address
import java.net.NetworkInterface

object NetInfo {
    /**
     * The phone's Wi-Fi IPv4 address for the Xbox "Data Out IP Address" setting, or null when it
     * cannot be found. Prefers a wlan interface, falls back to any other up, non-loopback IPv4.
     */
    fun wifiIpv4(): String? {
        return try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return null
            var fallback: String? = null
            for (ni in ifaces) {
                if (!ni.isUp || ni.isLoopback) continue
                val isWlan = ni.name.startsWith("wlan")
                for (addr in ni.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                        val text = addr.hostAddress ?: continue
                        if (isWlan) return text
                        if (fallback == null) fallback = text
                    }
                }
            }
            fallback
        } catch (_: Exception) {
            null
        }
    }
}
