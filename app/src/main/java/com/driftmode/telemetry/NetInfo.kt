package com.driftmode.telemetry

import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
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
 *
 * If Android hides the hotspot interface from the app (some versions / vendors do), [candidates] falls
 * back to probing the usual hotspot gateway addresses: an address only binds when it really belongs to
 * this phone, so a successful bind proves the phone owns it.
 */
object NetInfo {
    enum class Kind(val label: String) { HOTSPOT("hotspot"), WIFI("Wi-Fi"), OTHER("network") }

    /** [broadcast] is the subnet broadcast address (e.g. 192.168.43.255) when it could be worked out. */
    data class Candidate(val iface: String, val ip: String, val kind: Kind, val broadcast: String? = null)

    /** Addresses a phone hotspot commonly uses, probed only when enumeration finds no hotspot. */
    private val PROBE_FIXED = listOf("172.20.10.1", "10.0.0.1", "192.168.49.1")

    /** Interface kind by name, or null for interfaces that must never be offered. */
    fun classify(name: String): Kind? {
        val n = name.lowercase()
        if (n == "lo" || n.startsWith("rmnet") || n.startsWith("ccmni") || n.startsWith("v4-") ||
            n.startsWith("clat") || n.startsWith("tun") || n.startsWith("ppp") || n.startsWith("pdp") ||
            n.startsWith("dummy") || n.startsWith("p2p") || n.startsWith("ifb") || n.startsWith("sit")
        ) return null
        if (Regex("""ap\d*""").matches(n) || n.startsWith("swlan") || n.startsWith("softap") ||
            n.startsWith("ap_br") || n.startsWith("wigig")
        ) return Kind.HOTSPOT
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

    /** Subnet broadcast address for [ip] with a /[prefixLen] mask, or null for nonsense input. */
    fun broadcastOf(ip: String, prefixLen: Int): String? {
        if (prefixLen !in 1..30) return null
        val parts = ip.split('.')
        if (parts.size != 4) return null
        var v = 0L
        for (p in parts) {
            val b = p.toIntOrNull() ?: return null
            if (b !in 0..255) return null
            v = (v shl 8) or b.toLong()
        }
        val hostMask = (1L shl (32 - prefixLen)) - 1L
        val bc = v or hostMask
        return "${(bc shr 24) and 255}.${(bc shr 16) and 255}.${(bc shr 8) and 255}.${bc and 255}"
    }

    /** (interface name, address, broadcast) for every up, non-loopback private IPv4 address. */
    private fun rawAddresses(): List<Triple<String, String, String?>> {
        val raw = ArrayList<Triple<String, String, String?>>()
        val ifaces = NetworkInterface.getNetworkInterfaces() ?: return raw
        for (ni in ifaces) {
            if (!ni.isUp || ni.isLoopback) continue
            for (ia in ni.interfaceAddresses) {
                val addr = ia.address
                if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress &&
                    addr.isSiteLocalAddress
                ) {
                    val text = addr.hostAddress ?: continue
                    val bc = ia.broadcast?.hostAddress ?: broadcastOf(text, ia.networkPrefixLength.toInt())
                    raw.add(Triple(ni.name, text, bc))
                }
            }
        }
        return raw
    }

    /** True when [ip] is an address of this phone: only then does a bind succeed. */
    private fun isOwnAddress(ip: String): Boolean = try {
        DatagramSocket(0, InetAddress.getByName(ip)).use { true }
    } catch (_: Exception) {
        false
    }

    /** Hotspot gateway addresses that really belong to this phone but were not in the interface list. */
    private fun probeHotspotAddresses(known: Set<String>): List<Candidate> {
        val out = ArrayList<Candidate>()
        val tries = ArrayList<String>()
        for (n in 0..255) tries.add("192.168.$n.1")
        tries.addAll(PROBE_FIXED)
        for (ip in tries) {
            if (ip in known) continue
            if (isOwnAddress(ip)) out.add(Candidate("(probed)", ip, Kind.HOTSPOT, broadcastOf(ip, 24)))
        }
        return out
    }

    /** All usable private IPv4 addresses of this phone, best first. Empty when none. */
    fun candidates(): List<Candidate> {
        return try {
            val raw = rawAddresses()
            val bcByKey = HashMap<String, String?>()
            for ((n, ip, bc) in raw) bcByKey["$n/$ip"] = bc
            val ranked = rank(raw.map { it.first to it.second })
                .map { it.copy(broadcast = bcByKey["${it.iface}/${it.ip}"]) }
            if (ranked.any { it.kind == Kind.HOTSPOT }) {
                ranked
            } else {
                val probed = try {
                    probeHotspotAddresses(raw.map { it.second }.toSet())
                } catch (_: Exception) {
                    emptyList()
                }
                probed + ranked
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    /**
     * Cheap fingerprint of the phone's addresses (no probing), used to notice the hotspot being switched
     * on/off or changing address so the UDP listener can be restarted.
     */
    fun signature(): String {
        return try {
            rawAddresses().map { "${it.first}=${it.second}" }.sorted().joinToString(",")
        } catch (_: Exception) {
            ""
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
