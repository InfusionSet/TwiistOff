package com.infusionset.twiistoff.system

import com.infusionset.twiistoff.system.AppPermissions.Fix
import com.infusionset.twiistoff.system.AppPermissions.Id
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppPermissionsTest {

    private val allGranted = AppPermissions.Facts(
        sdk = 35,
        bluetoothGranted = true,
        notificationPermissionGranted = true,
        notificationsEnabled = true,
        ignoringBatteryOptimisations = true,
        backgroundRestricted = false,
        canScheduleExactAlarms = true,
    )

    private fun item(f: AppPermissions.Facts, id: Id) = AppPermissions.evaluate(f).first { it.id == id }

    @Test
    fun `every item is listed once in a fixed order`() {
        assertEquals(Id.entries.toList(), AppPermissions.evaluate(allGranted).map { it.id })
    }

    @Test
    fun `all granted means nothing missing and nothing to fix`() {
        val items = AppPermissions.evaluate(allGranted)
        assertTrue(AppPermissions.missing(items).isEmpty())
        assertTrue(items.all { it.fix == Fix.NONE })
    }

    @Test
    fun `a fresh install on Android 15 misses notifications, battery and exact alarms`() {
        val fresh = allGranted.copy(
            notificationPermissionGranted = false,
            notificationsEnabled = false,
            ignoringBatteryOptimisations = false,
            canScheduleExactAlarms = false,
        )
        val missing = AppPermissions.missing(AppPermissions.evaluate(fresh)).map { it.id }
        assertEquals(listOf(Id.NOTIFICATIONS, Id.BATTERY_OPTIMISATION, Id.EXACT_ALARMS), missing)
        assertEquals(Fix.RUNTIME_DIALOG, item(fresh, Id.NOTIFICATIONS).fix)
        assertEquals(Fix.SYSTEM_DIALOG, item(fresh, Id.BATTERY_OPTIMISATION).fix)
        assertEquals(Fix.SETTINGS_PAGE, item(fresh, Id.EXACT_ALARMS).fix)
    }

    @Test
    fun `before Android 13 notifications need no runtime permission, only the app switch`() {
        val on = allGranted.copy(sdk = 30, notificationPermissionGranted = null, canScheduleExactAlarms = null)
        assertTrue(item(on, Id.NOTIFICATIONS).granted)
        val off = on.copy(notificationsEnabled = false)
        assertFalse(item(off, Id.NOTIFICATIONS).granted)
        assertEquals(Fix.SETTINGS_PAGE, item(off, Id.NOTIFICATIONS).fix)
    }

    @Test
    fun `notifications allowed but switched off in settings opens the settings page`() {
        val f = allGranted.copy(notificationsEnabled = false)
        assertFalse(item(f, Id.NOTIFICATIONS).granted)
        assertEquals(Fix.SETTINGS_PAGE, item(f, Id.NOTIFICATIONS).fix)
    }

    @Test
    fun `exact alarms do not apply before Android 12`() {
        val f = allGranted.copy(sdk = 30, notificationPermissionGranted = null, canScheduleExactAlarms = null)
        val i = item(f, Id.EXACT_ALARMS)
        assertTrue(i.granted)
        assertFalse(i.applies)
        assertEquals(Fix.NONE, i.fix)
    }

    @Test
    fun `exact alarms granted through the battery exemption say so`() {
        val i = item(allGranted, Id.EXACT_ALARMS)
        assertTrue(i.granted)
        assertTrue(i.state.contains("battery-optimisation exemption"))
    }

    @Test
    fun `a background-restricted app is missing background use even with the battery exemption`() {
        val f = allGranted.copy(backgroundRestricted = true)
        assertEquals(listOf(Id.BACKGROUND_USE), AppPermissions.missing(AppPermissions.evaluate(f)).map { it.id })
        assertEquals(Fix.SETTINGS_PAGE, item(f, Id.BACKGROUND_USE).fix)
    }

    @Test
    fun `missing bluetooth asks with the runtime dialog`() {
        val f = allGranted.copy(bluetoothGranted = false)
        assertEquals(Fix.RUNTIME_DIALOG, item(f, Id.BLUETOOTH).fix)
    }
}
