package com.driftmode.telemetry

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NetInfoTest {
    @Test
    fun classify_knownInterfaceNames() {
        assertEquals(NetInfo.Kind.HOTSPOT, NetInfo.classify("ap0"))
        assertEquals(NetInfo.Kind.HOTSPOT, NetInfo.classify("swlan0"))
        assertEquals(NetInfo.Kind.HOTSPOT, NetInfo.classify("softap0"))
        assertEquals(NetInfo.Kind.HOTSPOT, NetInfo.classify("wlan1"))
        assertEquals(NetInfo.Kind.WIFI, NetInfo.classify("wlan0"))
        assertEquals(NetInfo.Kind.OTHER, NetInfo.classify("eth0"))
        assertNull(NetInfo.classify("rmnet_data1"))
        assertNull(NetInfo.classify("ccmni1"))
        assertNull(NetInfo.classify("v4-rmnet_data2"))
        assertNull(NetInfo.classify("lo"))
        assertNull(NetInfo.classify("tun0"))
    }

    @Test
    fun rank_hotspotBeatsWifiAndMobileDataIsNeverOffered() {
        val ranked = NetInfo.rank(
            listOf(
                "rmnet_data1" to "10.64.22.5",
                "wlan0" to "192.168.1.50",
                "swlan0" to "192.168.43.1"
            )
        )
        assertEquals(listOf("192.168.43.1", "192.168.1.50"), ranked.map { it.ip })
        assertEquals(NetInfo.Kind.HOTSPOT, ranked.first().kind)
    }

    @Test
    fun rank_onlyMobileData_givesNothing() {
        assertEquals(emptyList<NetInfo.Candidate>(), NetInfo.rank(listOf("rmnet_data0" to "10.1.2.3")))
    }

    @Test
    fun classify_bridgedHotspotNames() {
        assertEquals(NetInfo.Kind.HOTSPOT, NetInfo.classify("ap_br_swlan0"))
        assertEquals(NetInfo.Kind.HOTSPOT, NetInfo.classify("ap_br_wlan1"))
    }

    @Test
    fun broadcastOf_worksOutTheSubnetBroadcast() {
        assertEquals("192.168.43.255", NetInfo.broadcastOf("192.168.43.1", 24))
        assertEquals("10.1.255.255", NetInfo.broadcastOf("10.1.2.1", 16))
        assertNull(NetInfo.broadcastOf("192.168.43.1", 0))
        assertNull(NetInfo.broadcastOf("not-an-ip", 24))
    }
}
