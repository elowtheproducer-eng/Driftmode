package com.driftmode.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PermissionGateTest {
    @Test
    fun noRuntimePermissionsBeforeAndroid13() {
        assertTrue(PermissionGate.requiredFor(31).isEmpty())
        assertTrue(PermissionGate.requiredFor(32).isEmpty())
    }

    @Test
    fun nearbyWifiDevicesFromAndroid13() {
        assertEquals(listOf(PermissionGate.NEARBY_WIFI_DEVICES), PermissionGate.requiredFor(33))
        assertEquals(listOf(PermissionGate.NEARBY_WIFI_DEVICES), PermissionGate.requiredFor(36))
    }

    @Test
    fun grantedPermissionsAreNotAskedAgain() {
        assertTrue(PermissionGate.missing(34) { true }.isEmpty())
        assertEquals(listOf(PermissionGate.NEARBY_WIFI_DEVICES), PermissionGate.missing(34) { false })
    }
}
