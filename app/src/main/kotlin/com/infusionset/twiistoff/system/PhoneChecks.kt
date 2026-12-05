package com.infusionset.twiistoff.system

import android.Manifest
import android.app.ActivityManager
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.infusionset.twiistoff.MainActivity
import com.infusionset.twiistoff.ble.BlePermissions
import timber.log.Timber

/**
 * Reads the permission facts from the phone and opens the screen that fixes each one. The decisions are in
 * [AppPermissions]; this file only talks to Android.
 */
object PhoneChecks {

    fun facts(ctx: Context): AppPermissions.Facts {
        val sdk = Build.VERSION.SDK_INT
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
        val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        return AppPermissions.Facts(
            sdk = sdk,
            bluetoothGranted = BlePermissions.granted(ctx, BlePermissions.forScan(sdk)),
            notificationPermissionGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
            } else {
                null
            },
            notificationsEnabled = NotificationManagerCompat.from(ctx).areNotificationsEnabled(),
            ignoringBatteryOptimisations = pm.isIgnoringBatteryOptimizations(ctx.packageName),
            backgroundRestricted = am.isBackgroundRestricted,
            canScheduleExactAlarms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager).canScheduleExactAlarms()
            } else {
                null
            },
        )
    }

    fun items(ctx: Context): List<AppPermissions.Item> = AppPermissions.evaluate(facts(ctx))

    /** The runtime permissions behind an item that has a [AppPermissions.Fix.RUNTIME_DIALOG]. */
    fun runtimePermissions(id: AppPermissions.Id): Array<String> = when (id) {
        AppPermissions.Id.BLUETOOTH -> BlePermissions.forScan(Build.VERSION.SDK_INT).toTypedArray()
        AppPermissions.Id.NOTIFICATIONS ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) arrayOf(Manifest.permission.POST_NOTIFICATIONS) else emptyArray()
        else -> emptyArray()
    }

    /**
     * Opens the system dialog or settings page that fixes [id]. A phone without that page gets the app's own
     * settings page instead. Returns false if nothing could be opened.
     */
    fun openFix(ctx: Context, id: AppPermissions.Id): Boolean {
        val pkg = Uri.parse("package:${ctx.packageName}")
        val primary = when (id) {
            AppPermissions.Id.BATTERY_OPTIMISATION ->
                // Needs REQUEST_IGNORE_BATTERY_OPTIMIZATIONS in the manifest; shows "Let app always run in background?".
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, pkg)
            AppPermissions.Id.EXACT_ALARMS ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, pkg)
                } else {
                    null
                }
            AppPermissions.Id.NOTIFICATIONS ->
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName)
            AppPermissions.Id.BACKGROUND_USE, AppPermissions.Id.BLUETOOTH -> null
        }
        val fallback = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkg)
        for (intent in listOfNotNull(primary, fallback)) {
            try {
                ctx.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                return true
            } catch (e: ActivityNotFoundException) {
                Timber.tag(TAG).w("no screen for ${intent.action}: ${e.message}")
            } catch (e: SecurityException) {
                Timber.tag(TAG).w("refused ${intent.action}: ${e.message}")
            }
        }
        return false
    }

    /** The app's own page in system settings (permissions, battery use, notifications). */
    fun openAppSettings(ctx: Context) {
        runCatching {
            ctx.startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${ctx.packageName}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }

    // ---- Notifications ---------------------------------------------------------------------------

    const val CHANNEL_PUMP = "pump"

    /** Creates the app's notification channel (safe to call more than once). */
    fun ensureChannels(ctx: Context) {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_PUMP, "Pump", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Pump alarms, alerts and status"
            },
        )
    }

    /** Posts a test notification. Returns why it could not, or null when posted. */
    fun postTestNotification(ctx: Context): String? {
        ensureChannels(ctx)
        val missing = AppPermissions.evaluate(facts(ctx)).first { it.id == AppPermissions.Id.NOTIFICATIONS }
        if (!missing.granted) return "notifications are ${missing.state}"
        val open = android.app.PendingIntent.getActivity(
            ctx, 0,
            Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            android.app.PendingIntent.FLAG_IMMUTABLE,
        )
        val n = NotificationCompat.Builder(ctx, CHANNEL_PUMP)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("TwiistOff test notification")
            .setContentText("Notifications work. Pump alarms and alerts can reach you here.")
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        return try {
            NotificationManagerCompat.from(ctx).notify(TEST_NOTIFICATION_ID, n)
            Timber.tag(TAG).i("test notification posted")
            null
        } catch (e: SecurityException) {
            "refused: ${e.message}"
        }
    }

    private const val TEST_NOTIFICATION_ID = 1001
    private const val TAG = "Permissions"
}
