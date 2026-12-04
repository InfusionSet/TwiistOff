package io.github.infusionset.twiistoff.protocol

/**
 * User-facing text for pump alarms, alerts and notices, keyed by the pump's own bit numbers.
 *
 * Every entry has a display id (`NNN-NNNN`) and a notification key (`pump_<family>_<case>`):
 * - alarm  `10<bit>-<infoCode>` (info code = `pumpStatus` `firstReportedAlarmInfoCode`, or the log record's)
 * - alert  `409-<bit>`
 * - notice `509-<bit>`
 *
 * Text is selected from the bit, never from the display id. Bits with no entry are unknown to the pump
 * protocol as documented (alarm >= 9, alert 7-9 and >= 11, notice 2 and >= 15).
 */
object PumpMessages {

    enum class Family(val key: String) { ALARM("alarm"), ALERT("alert"), NOTICE("notice") }

    data class Entry(
        val family: Family,
        val bit: Int,
        /** Case name of the bit (`baseDetached`, `pumpIdle`, ...). */
        val case: String,
        val title: String,
        val message: String?,
    ) {
        /** Notification key, e.g. `pump_alert_pumpIdle`. */
        val key: String get() = "pump_${family.key}_$case"

        /** Display id; for an alarm pass the info code (`106-9411`), without it only the prefix (`106`). */
        fun displayId(infoCode: Int? = null): String = when (family) {
            Family.ALARM -> if (infoCode != null && infoCode in 1..9999) "10$bit-%04d".format(infoCode) else "10$bit"
            Family.ALERT -> "409-%04d".format(bit)
            Family.NOTICE -> "509-%04d".format(bit)
        }

        /** `106-9411 Cassette Not Attached`. */
        fun label(infoCode: Int? = null): String = displayId(infoCode) + " " + title
    }

    /** The body every pump alarm shows. */
    const val ALARM_MESSAGE: String =
        "Disconnect the tubing from your infusion site.\n\n" +
            "Insulin delivery has been suspended.\n\n" +
            "Follow on-screen instructions for alarm recovery."

    private const val APP_NAME = "twiist"
    private const val LOOP_NAME = "Loop"

    private fun alarm(bit: Int, case: String, title: String) = bit to Entry(Family.ALARM, bit, case, title, ALARM_MESSAGE)
    private fun alert(bit: Int, case: String, title: String, message: String?) = bit to Entry(Family.ALERT, bit, case, title, message)
    private fun notice(bit: Int, case: String, title: String, message: String?) = bit to Entry(Family.NOTICE, bit, case, title, message)

    /** `alarmNotificationBits` (pumpStatus bytes 2-3). */
    val ALARMS: Map<Int, Entry> = mapOf(
        alarm(0, "batteryDepleted", "Pump Battery Empty"),
        alarm(1, "pumpFaultPossibleVolumeEffect", "Pump Error"),
        alarm(2, "baseFaultPossibleVolumeEffect", "Cassette Error"),
        alarm(3, "spuriousReset", "Pump Error"),
        alarm(4, "pumpFaultVolumeUnaffected", "Pump Error"),
        alarm(5, "baseFaultVolumeUnaffected", "Cassette Error"),
        alarm(6, "baseDetached", "Cassette Not Attached"),
        alarm(7, "noInsulin", "Cassette Empty"),
        alarm(8, "occlusion", "Line Blocked"),
    )

    /** Pump-idle message; the minutes are the pump's idle-alert duration. */
    fun pumpIdleMessage(minutes: Int): String = "Pump has been suspended for at least $minutes minutes."

    /** `alertNotificationBits` (pumpStatus bytes 4-5). [PUMP_IDLE] has no fixed message: see [pumpIdleMessage]. */
    val ALERTS: Map<Int, Entry> = mapOf(
        alert(0, "reattachCassette", "Reattach Cassette", "Remove cassette and reattach to continue."),
        alert(
            1, "lowInsulin", "Cassette Low",
            "Cassette is low on Insulin. You may need to replace the cassette soon.",
        ),
        alert(2, "lowBattery", "Pump Battery Low", "Pump battery is below 10%"),
        alert(3, "bolusStopped", "Interrupted Bolus", "Bolus delivery has been interrupted."),
        alert(
            4, "noRemoteInterface", "Communication Restored",
            "Communication between the $APP_NAME app and pump was lost and has been restored.",
        ),
        alert(
            5, "checkPumpAndCassette", "Check Pump and Cassette",
            "Keep your pump away from magnets.\n\nMake sure your cassette is properly attached.",
        ),
        alert(6, "pumpIdle", "Pump Inactive", null),
        alert(10, "openLoopTempBasalStopped", "Temporary Basal Stopped", "Temporary Basal exceeds allowable limits."),
    )

    const val PUMP_IDLE: Int = 6

    private const val OBB_TITLE = "Bolus Programming Canceled"
    private const val OBB_PREFIX = "One-button Bolus Programming was canceled because "
    private const val SYSTEM_TIME_MESSAGE =
        "Your System time has been automatically changed.\n\nYour therapy will always follow the System time."

    /** `noticeBitfield` (pumpStatus bytes 82-83). */
    val NOTICES: Map<Int, Entry> = mapOf(
        notice(0, "batteryLow", "Pump Battery Low", "Pump battery is below 20%."),
        notice(1, "timeOffsetChanged", "System Time Updated", SYSTEM_TIME_MESSAGE),
        notice(3, "primeMaxVolumeReached", "Prime Stopped", "Do you see droplets at the end of the infusion set?"),
        notice(4, "utcTimeChanged", "System Time Updated", SYSTEM_TIME_MESSAGE),
        notice(
            5, "obbProgramTimeout", OBB_TITLE,
            OBB_PREFIX + "the pump button was not pressed within the last 10 seconds.",
        ),
        notice(
            6, "obbProgramLimitExceeded", OBB_TITLE,
            OBB_PREFIX + "the request is larger than the maximum one-button bolus that can be delivered.",
        ),
        notice(
            7, "obbButtonPressedDuringPlayback", OBB_TITLE,
            OBB_PREFIX + "the pump button was pressed during confirmation.",
        ),
        notice(
            8, "obbConfirmationTimeout", OBB_TITLE,
            OBB_PREFIX + "the pump button was not pressed within the last 10 seconds.",
        ),
        notice(9, "obbCanceled", OBB_TITLE, OBB_PREFIX + "One-button Bolus has been disabled."),
        notice(
            10, "loopDisabledSensorWarmup", "$LOOP_NAME is Waiting",
            "$LOOP_NAME is waiting for your Sensor Warmup to complete.\n" +
                "$LOOP_NAME will be enabled once CGM readings are available.",
        ),
        notice(
            11, "loopIsOff", "$LOOP_NAME is Off",
            "$LOOP_NAME is disabled because CGM readings are not available.\n" +
                "$LOOP_NAME will be enabled once CGM readings are available.",
        ),
        notice(12, "cassetteChangeReminder", "Cassette Change Reminder", "Reminder to prepare for a cassette change."),
        notice(13, "checkGlucoseReminder", "Timer Expired", "Check Glucose"),
        notice(14, "primeTubingStopped", "Prime Stopped", "Have you cleared the air from the tubing?"),
    )

    /** An active bit, with what to show for it. [entry] is null for a bit with no known meaning. */
    data class Active(val family: Family, val bit: Int, val entry: Entry?, val infoCode: Int? = null) {
        /** `106-9411 Cassette Not Attached`; an unknown bit shows its id and number only. */
        val label: String
            get() = entry?.label(infoCode) ?: when (family) {
                Family.ALARM -> "Alarm bit $bit" + (infoCode?.takeIf { it != 0 }?.let { " (info $it)" } ?: "")
                Family.ALERT -> "409-%04d Alert bit $bit".format(bit)
                Family.NOTICE -> "509-%04d Notice bit $bit".format(bit)
            }

        /** Case name for logs (`baseDetached`), or `bit N`. */
        val caseName: String get() = entry?.case ?: "bit $bit"
    }

    /**
     * Active alarms. [infoCode] (`firstReportedAlarmInfoCode`) is attached when exactly one alarm bit is
     * set, since the status reports only the first alarm's code.
     */
    fun alarms(bits: Int?, infoCode: Int? = null): List<Active> {
        val set = setBits(bits ?: 0)
        val code = infoCode?.takeIf { set.size == 1 && it != 0 }
        return set.map { Active(Family.ALARM, it, ALARMS[it], code) }
    }

    fun alerts(bits: Int?): List<Active> = setBits(bits ?: 0).map { Active(Family.ALERT, it, ALERTS[it]) }
    fun notices(bits: Int?): List<Active> = setBits(bits ?: 0).map { Active(Family.NOTICE, it, NOTICES[it]) }

    /** "106-9411 Cassette Not Attached; 108 Line Blocked", or "none". */
    fun labels(list: List<Active>): String = if (list.isEmpty()) "none" else list.joinToString("; ") { it.label }

    /** Label of the first active alarm, or null when none. */
    fun alarmTitle(bits: Int?, infoCode: Int? = null): String? = alarms(bits, infoCode).firstOrNull()?.label

    /** Label of the first active alert, or null when none. */
    fun alertTitle(bits: Int?): String? = alerts(bits).firstOrNull()?.label

    private fun setBits(bits: Int): List<Int> = (0 until 16).filter { bits and (1 shl it) != 0 }
}
