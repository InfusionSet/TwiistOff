package com.infusionset.twiistoff.ble

import android.Manifest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class BlePermissionsTest {
    @Test
    fun `a reconnect to the bonded pump needs no location permission before Android 12`() {
        assertEquals(emptyList<String>(), BlePermissions.forConnect(30))
        assertEquals(emptyList<String>(), BlePermissions.forConnect(26))
        assertFalse(Manifest.permission.ACCESS_FINE_LOCATION in BlePermissions.forConnect(30))
    }

    @Test
    fun `from Android 12 a connect needs BLUETOOTH_CONNECT only`() {
        assertEquals(listOf(Manifest.permission.BLUETOOTH_CONNECT), BlePermissions.forConnect(31))
        assertEquals(listOf(Manifest.permission.BLUETOOTH_CONNECT), BlePermissions.forConnect(35))
    }

    @Test
    fun `a scan needs location before Android 12 and BLUETOOTH_SCAN from 12`() {
        assertEquals(listOf(Manifest.permission.ACCESS_FINE_LOCATION), BlePermissions.forScan(30))
        assertEquals(
            listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT),
            BlePermissions.forScan(31),
        )
    }
}
