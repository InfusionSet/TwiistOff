package com.infusionset.twiistoff.system

/**
 * The Android permissions and exemptions a pump app needs, and whether each is in place.
 *
 * Pure: [evaluate] takes the facts read from the phone ([PhoneChecks.facts]) and the API level, so it is unit
 * tested without a device. The Permissions page, the Connect page prompt and `GET /permissions` all show
 * the same list.
 *
 * The set follows AndroidAPS: Bluetooth, notifications, the battery-optimisation exemption, exact alarms
 * ("Alarms & reminders"), plus Android's background restriction, which a user can switch on per app and
 * which stops the app in the background whatever the exemption says.
 */
object AppPermissions {

    const val ANDROID_12 = 31
    const val ANDROID_13 = 33

    enum class Id(val title: String, val why: String) {
        BLUETOOTH(
            "Bluetooth",
            "Find the pump, bond with it and keep its link.",
        ),
        NOTIFICATIONS(
            "Notifications",
            "Show pump alarms, alerts and the app's status while it is not in front.",
        ),
        BATTERY_OPTIMISATION(
            "Ignore battery optimisation",
            "Keeps Android from pausing the app in the background, so the pump link and the REST bridge keep " +
                "answering while another app is in front or the screen is off.",
        ),
        BACKGROUND_USE(
            "Background use",
            "Android lets a user restrict an app's background use. A restricted app is stopped in the " +
                "background even when it ignores battery optimisation.",
        ),
        EXACT_ALARMS(
            "Alarms & reminders",
            "Lets the app wake at an exact time for reminders and alarms. Android also allows this while the app " +
                "ignores battery optimisation.",
        ),
    }

    /** How a missing item is fixed. */
    enum class Fix {
        /** The standard runtime-permission dialog. */
        RUNTIME_DIALOG,

        /** A one-tap system dialog ("Let app always run in background?"). */
        SYSTEM_DIALOG,

        /** A system settings page the user changes by hand. */
        SETTINGS_PAGE,

        /** Nothing to do: granted, or not needed on this Android version. */
        NONE,
    }

    /** What the phone reports. The `null`s are "not asked on this API level". */
    data class Facts(
        val sdk: Int,
        val bluetoothGranted: Boolean,
        /** `POST_NOTIFICATIONS` granted; Android 13+ only. */
        val notificationPermissionGranted: Boolean?,
        /** The app's notifications switched on in settings (`areNotificationsEnabled`). */
        val notificationsEnabled: Boolean,
        val ignoringBatteryOptimisations: Boolean,
        val backgroundRestricted: Boolean,
        /** `canScheduleExactAlarms`; Android 12+ only. */
        val canScheduleExactAlarms: Boolean?,
    )

    data class Item(
        val id: Id,
        val granted: Boolean,
        /** False when Android does not ask for it on this version (it then counts as granted). */
        val applies: Boolean,
        val fix: Fix,
        /** The current state in plain words. */
        val state: String,
    )

    fun evaluate(f: Facts): List<Item> = listOf(
        Item(
            Id.BLUETOOTH, f.bluetoothGranted, true,
            if (f.bluetoothGranted) Fix.NONE else Fix.RUNTIME_DIALOG,
            if (f.bluetoothGranted) "allowed" else "not allowed: the app cannot scan or connect",
        ),
        notifications(f),
        Item(
            Id.BATTERY_OPTIMISATION, f.ignoringBatteryOptimisations, true,
            if (f.ignoringBatteryOptimisations) Fix.NONE else Fix.SYSTEM_DIALOG,
            if (f.ignoringBatteryOptimisations) "the app ignores battery optimisation" else "optimised: Android may pause the app in the background",
        ),
        Item(
            Id.BACKGROUND_USE, !f.backgroundRestricted, true,
            if (f.backgroundRestricted) Fix.SETTINGS_PAGE else Fix.NONE,
            if (f.backgroundRestricted) "restricted: set the app's battery use to Unrestricted" else "not restricted",
        ),
        exactAlarms(f),
    )

    private fun notifications(f: Facts): Item {
        if (f.sdk >= ANDROID_13 && f.notificationPermissionGranted != true) {
            return Item(Id.NOTIFICATIONS, false, true, Fix.RUNTIME_DIALOG, "not allowed")
        }
        return if (f.notificationsEnabled) {
            Item(Id.NOTIFICATIONS, true, true, Fix.NONE, "allowed")
        } else {
            Item(Id.NOTIFICATIONS, false, true, Fix.SETTINGS_PAGE, "switched off in the app's notification settings")
        }
    }

    private fun exactAlarms(f: Facts): Item {
        if (f.sdk < ANDROID_12) {
            return Item(Id.EXACT_ALARMS, true, false, Fix.NONE, "not needed before Android 12")
        }
        val ok = f.canScheduleExactAlarms == true
        val state = when {
            !ok -> "not allowed"
            f.ignoringBatteryOptimisations -> "allowed (the battery-optimisation exemption also allows it)"
            else -> "allowed"
        }
        return Item(Id.EXACT_ALARMS, ok, true, if (ok) Fix.NONE else Fix.SETTINGS_PAGE, state)
    }

    fun missing(items: List<Item>): List<Item> = items.filter { !it.granted }
}
