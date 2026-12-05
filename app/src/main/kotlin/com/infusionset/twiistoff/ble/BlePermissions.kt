package com.infusionset.twiistoff.ble

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat

/**
 * The runtime permissions each kind of Bluetooth work needs, by Android API level.
 *
 * A direct connect to the bonded pump (what a reconnect does first) needs no location permission: before
 * Android 12 the install-time `BLUETOOTH` permission covers it, and from Android 12 `BLUETOOTH_CONNECT` does.
 * Only a scan needs location (before Android 12) or `BLUETOOTH_SCAN` (from 12). Measured on the bench: on
 * Android 11 with location not granted, a direct connect to the bonded address came up in about a second.
 */
object BlePermissions {
    const val ANDROID_12 = 31

    /** Permissions for a direct connect to a known (bonded) address. Empty before Android 12. */
    fun forConnect(sdk: Int): List<String> =
        if (sdk >= ANDROID_12) listOf(Manifest.permission.BLUETOOTH_CONNECT) else emptyList()

    /** Permissions for scanning (pairing, or the reconnect's scan fallback) and connecting. */
    fun forScan(sdk: Int): List<String> =
        if (sdk >= ANDROID_12) {
            listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

    fun granted(ctx: Context, perms: List<String>): Boolean =
        perms.all { ContextCompat.checkSelfPermission(ctx, it) == PackageManager.PERMISSION_GRANTED }
}
