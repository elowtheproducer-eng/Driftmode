package com.driftmode.telemetry

import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * Finds the address the Xbox must use for "Data Out IP Address".
 *
 * Two setups matter:
 *  - the phone runs the hotspot and the Xbox is connected to it: the phone's own address on the
 *    hotspot (access point) interface, usually 192.168.x.1. That address is fixed, so no DHCP
 *    reservation is needed.
 *  - phone and Xbox on the same router / extender: the phone's Wi-Fi (wlan0) address.
 * Mobile-data interfaces (rmnet, ccmni, ...) are never offered: the Xbox cannot reach them.
 */
object NetInfo {
    enum class Kind(val label: String) { HOTSPOT("hotspot"), WIFI("Wi-Fi"), OTHER("network") }

    data class Candidate(val iface: String, val ip: String, val kind: Kind)

    /** Interface kind by name, or null for interfaces that must never be offered. */
    fun classify(name: String): Kind? {
        val n = name.lowercase()
        if (n == "lo" || n.startsWith("rmnet") || n.startsWith("ccmni") || n.startsWith("v4-") ||
            n.startsWith("clat") || n.startsWith("tun") || n.startsWith("ppp") || n.startsWith("pdp") ||
            n.startsWith("dummy") || n.startsWith("p2p") || n.startsWith("ifb") || n.startsWith("sit")
        ) return null
        if (Regex("""ap\d*""").matches(n) || n.startsWith("swlan") || n.startsWith("softap")) return Kind.HOTSPOT
        if (Regex("""wlan[1-9]\d*""").matches(n)) return Kind.HOTSPOT // second Wi-Fi interface = hotspot on many phones
        if (n == "wlan0") return Kind.WIFI
        return Kind.OTHER
    }

    /** Pure ranking step (unit tested): hotspot first, then Wi-Fi, then others; unusable ones dropped. */
    fun rank(raw: List<Pair<String, String>>): List<Candidate> =
        raw.mapNotNull { (name, ip) ->
            val kind = classify(name) ?: return@mapNotNull null
            Candidate(name, ip, kind)
        }.sortedWith(compareBy<Candidate>({ it.kind.ordinal }, { it.iface }))

    /** All usable private IPv4 addresses of this phone, best first. Empty when none. */
    fun candidates(): List<Candidate> {
        return try {
            val raw = ArrayList<Pair<String, String>>()
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            for (ni in ifaces) {
                if (!ni.isUp || ni.isLoopback) continue
                for (addr in ni.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress &&
                        addr.isSiteLocalAddress
                    ) {
                        val text = addr.hostAddress ?: continue
                        raw.add(ni.name to text)
                    }
                }
            }
            rank(raw)
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun best(): Candidate? = candidates().firstOrNull()

    /** One line per network interface (name, up/down, every address) for the debug screen. */
    fun describeAll(): List<String> {
        return try {
            val out = ArrayList<String>()
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return listOf("no interfaces")
            for (ni in ifaces) {
                val addrs = ni.inetAddresses.toList().joinToString(" ") { (it.hostAddress ?: "?").substringBefore('%') }
                out.add("${ni.name} ${if (ni.isUp) "UP" else "down"}${if (ni.isLoopback) " lo" else ""}  $addrs")
            }
            out.sorted()
        } catch (e: Exception) {
            listOf("error: ${e.message}")
        }
    }

    /** The address to type into the Xbox, or null when none was found. */
    fun wifiIpv4(): String? = best()?.ip
}
