package com.infusionset.twiistoff.pump

import com.infusionset.twiistoff.protocol.ProtocolStatus
import com.infusionset.twiistoff.protocol.PumpMessages

/**
 * What the pump's current condition allows, per kind of command.
 *
 * The pump's own `pumpStatus` (via [PumpLink.State]) and the link state are turned into a list of
 * [Condition]s. Each condition blocks some [CommandClass]es and points at the wizard that fixes it
 * ([Recovery]). The Safety gate, the readiness banners, the wizards and the REST bridge all read this one
 * table, so a command is refused for the same stated reason everywhere.
 *
 * Rules of the table:
 * - **Stops are never blocked** by a pump condition (stop basal, stop bolus, stop prime, stop temp basal,
 *   stop cannula fill). Only "not armed", "not connected" or a held command path stops them: nothing can be
 *   sent then, and after a pump restart the old session does not answer until it is re-armed.
 * - **Reads are never blocked** (status, log, verify).
 * - A condition whose pump behaviour is unknown fails closed for delivery and settings writes.
 *
 * Pure Kotlin; unit-tested.
 */
object PumpConditions {

    /** A pump status older than this is stale (the pump pushes status every few seconds). */
    const val STALE_STATUS_MS = 8_000L

    /** Kinds of command, as the matrix sees them. */
    enum class CommandClass(val label: String) {
        STOP("stop"),
        READ("read"),
        ALARM_RESET("alarm reset"),
        SILENCE_ALARM("silence alarm"),
        CLEAR_ALERT("clear alert / notice"),
        SETTINGS_WRITE("settings write"),
        CHANGE_MODE("cassette or battery change"),
        FILL("fill"),
        PRIME("prime"),
        PRIME_COMPLETE("prime complete"),
        START_BASAL("start basal"),
        TEMP_BASAL("temp basal"),
        BOLUS("bolus"),
        CANNULA_FILL("cannula fill"),
    }

    /** The wizard that resolves a condition. */
    enum class Recovery(val title: String) {
        RECONNECT("Connect"),
        NEW_PHONE("New phone / reinstall: enter the key and arm"),
        REARM("Pump restarted: re-arm"),
        ALARM("Alarm recovery"),
        CHANGE_MODE("Cassette-change mode"),
        CASSETTE_SETUP("Cassette set-up"),
        CONFIGURE("Configure pump"),
        LOOP_OFF("Turn the pump's closed loop off"),
    }

    enum class Severity { BLOCKING, WARNING, INFO }

    /** One active condition. */
    data class Active(
        val condition: Condition,
        /** What the condition is, in words, with live values. */
        val text: String,
        /** The next action for the operator (physical or in the app). */
        val action: String,
    ) {
        val severity: Severity get() = condition.severity
        val recovery: Recovery? get() = condition.recovery
    }

    enum class Condition(
        val severity: Severity,
        val recovery: Recovery?,
        val blocks: Set<CommandClass>,
    ) {
        NOT_CONNECTED(Severity.BLOCKING, Recovery.RECONNECT, CommandClass.entries.toSet()),
        NO_KEY(Severity.BLOCKING, Recovery.NEW_PHONE, CommandClass.entries.toSet()),
        NOT_ARMED(Severity.BLOCKING, Recovery.RECONNECT, CommandClass.entries.toSet()),
        NO_STATUS(Severity.BLOCKING, null, CommandClass.entries.toSet() - setOf(CommandClass.STOP, CommandClass.READ)),
        STATUS_STALE(Severity.BLOCKING, null, CommandClass.entries.toSet() - setOf(CommandClass.STOP, CommandClass.READ)),
        COMMAND_PATH_HELD(Severity.BLOCKING, Recovery.REARM, CommandClass.entries.toSet() - setOf(CommandClass.READ)),
        ALARM(
            Severity.BLOCKING, Recovery.ALARM,
            DELIVERY + setOf(CommandClass.FILL, CommandClass.PRIME, CommandClass.PRIME_COMPLETE, CommandClass.SETTINGS_WRITE),
        ),
        CHANGE_MODE(
            Severity.BLOCKING, Recovery.CHANGE_MODE,
            DELIVERY + setOf(CommandClass.FILL, CommandClass.PRIME, CommandClass.PRIME_COMPLETE, CommandClass.SETTINGS_WRITE),
        ),
        NO_CASSETTE(Severity.BLOCKING, Recovery.CASSETTE_SETUP, DELIVERY + setOf(CommandClass.FILL, CommandClass.PRIME, CommandClass.PRIME_COMPLETE)),
        REATTACH_CASSETTE(Severity.BLOCKING, Recovery.CASSETTE_SETUP, DELIVERY + setOf(CommandClass.FILL, CommandClass.PRIME)),
        SELF_TEST_RUNNING(Severity.BLOCKING, null, DELIVERY + setOf(CommandClass.FILL, CommandClass.PRIME, CommandClass.PRIME_COMPLETE)),
        PRIMING(
            Severity.BLOCKING, Recovery.CASSETTE_SETUP,
            DELIVERY + setOf(CommandClass.FILL, CommandClass.PRIME, CommandClass.SETTINGS_WRITE, CommandClass.CHANGE_MODE),
        ),
        NOT_PRIMED(Severity.BLOCKING, Recovery.CASSETTE_SETUP, DELIVERY),
        UNCONFIGURED(Severity.BLOCKING, Recovery.CONFIGURE, DELIVERY),
        CLOSED_LOOP_ON(Severity.BLOCKING, Recovery.LOOP_OFF, DELIVERY),
        BOLUS_RUNNING(Severity.WARNING, null, setOf(CommandClass.BOLUS, CommandClass.CANNULA_FILL, CommandClass.PRIME, CommandClass.CHANGE_MODE)),
        TEMP_BASAL_RUNNING(Severity.INFO, null, setOf(CommandClass.TEMP_BASAL)),
        ALARM_SOUNDING(Severity.WARNING, Recovery.ALARM, emptySet()),
        ALERT(Severity.WARNING, null, emptySet()),
        NOTICE(Severity.INFO, null, emptySet()),
        /** The pump refuses a bolus and a temp basal (`0x13ED`) while basal is stopped; startBasal first. */
        BASAL_STOPPED(Severity.WARNING, null, setOf(CommandClass.BOLUS, CommandClass.TEMP_BASAL)),
        ZERO_TEMP_BASAL(Severity.WARNING, null, emptySet()),
        BATTERY_LOW(Severity.WARNING, null, emptySet()),
        RESERVOIR_LOW(Severity.WARNING, null, emptySet()),
        /** The pump reports firmware TwiistOff is not tested on. Warns; blocks nothing (reading status stays open). */
        UNTESTED_FIRMWARE(Severity.WARNING, null, emptySet()),
    }

    /** Everything [evaluate] needs. */
    data class Input(
        val connected: Boolean,
        val ltssStored: Boolean,
        val state: PumpLink.State,
        val nowMs: Long = System.currentTimeMillis(),
        /** The app's low-insulin threshold (0.01 U); 0 = off. Used for the reservoir warning only. */
        val lowInsulinUe2: Int = 0,
    )

    data class Result(val active: List<Active>) {
        val blocking: List<Active> get() = active.filter { it.severity == Severity.BLOCKING }

        /** Conditions that block [command], in priority order. */
        fun blockersFor(command: CommandClass): List<Active> = active.filter { command in it.condition.blocks }

        fun allows(command: CommandClass): Boolean = blockersFor(command).isEmpty()

        /** "BOLUS refused: <first reason>. <action>" or null when allowed. */
        fun refusal(command: CommandClass): String? = blockersFor(command).firstOrNull()?.let {
            "${command.label} refused: ${it.text}. ${it.action}"
        }

        fun has(c: Condition): Boolean = active.any { it.condition == c }

        /** The wizard to offer first (the highest-priority blocking condition that has one). */
        val primaryRecovery: Recovery?
            get() = blocking.firstNotNullOfOrNull { it.recovery } ?: active.firstNotNullOfOrNull { it.recovery }
    }

    /** Turn the live state into active conditions, highest priority first. */
    fun evaluate(input: Input): Result {
        val out = mutableListOf<Active>()
        val s = input.state
        if (!input.connected) {
            out += Active(Condition.NOT_CONNECTED, "Not connected to the pump", "Open Connect: scan, connect and arm.")
            return Result(out)
        }
        if (!s.armed) {
            if (!input.ltssStored) {
                out += Active(
                    Condition.NO_KEY, "No pump key (LTSS) stored in this app",
                    "Use the New phone wizard: enter or import the pump's key, then arm.",
                )
            } else {
                out += Active(Condition.NOT_ARMED, "Connected but not armed", "Arm the session on Connect (uses the stored key).")
            }
            return Result(out)
        }
        s.firmwareWarning?.let { w ->
            out += Active(
                Condition.UNTESTED_FIRMWARE,
                w.replaceFirstChar { it.uppercase() },
                "TwiistOff is tested only on this one firmware. Other firmware may behave differently and could break " +
                    "this app; check every result on the pump. TwiistOff does not update pump firmware.",
            )
        }
        val ps = s.pumpState
        if (ps == null) {
            out += Active(Condition.NO_STATUS, "No pump status yet", "Wait for the pump's first status (a few seconds).")
            return Result(out)
        }
        if (s.commandPath.blocksTherapy) {
            out += Active(
                Condition.COMMAND_PATH_HELD, "Commands held: " + s.commandPath.label,
                when (s.commandPath) {
                    CommandPath.REARM_FAILED -> "Press Reconnect (it re-arms on the same link and checks the pump answers), or use the Re-arm wizard."
                    CommandPath.AWAITING_REBOOT -> "Wait: the pump is restarting; the app re-arms on the same link once it has."
                    else -> "Wait: the app re-arms on the same link by itself."
                },
            )
        }
        val age = s.lastStatusAtMs?.let { input.nowMs - it }
        if (age == null || age > STALE_STATUS_MS) {
            out += Active(
                Condition.STATUS_STALE, "Pump status is stale" + (age?.let { " (${it / 1000} s old)" } ?: ""),
                "Check the Bluetooth link; wait for a fresh status.",
            )
        }
        val alarm = s.alarmBits ?: 0
        if (alarm != 0) {
            out += Active(
                Condition.ALARM, "Pump alarm: " + ProtocolStatus.alarmText(alarm, s.alarmCode),
                if (s.alarmResetSupported == true) {
                    "Open Alarm recovery: fix the cause (reattach the cassette / clear the line), then reset the alarm."
                } else {
                    "Open Alarm recovery. This alarm cannot be reset from the app; it needs a battery change."
                },
            )
        }
        if ((s.notificationAudioBitField ?: 0) and AUDIO_ALARM != 0) {
            out += Active(Condition.ALARM_SOUNDING, "The pump is sounding an alarm", "Silence it in Alarm recovery, or reset the alarm.")
        }
        if (ps and ProtocolStatus.PUMP_STATE_CASSETTE_CHANGE_MODE != 0) {
            out += Active(
                Condition.CHANGE_MODE, "Cassette-change mode (0x0400)",
                "The pump waits for a restart: reset the alarm if one is active, otherwise change the battery.",
            )
        }
        val selfTest = s.selfTestPercent
        if (selfTest != null && selfTest in 1..99) {
            out += Active(Condition.SELF_TEST_RUNNING, "Pump self-test running ($selfTest%)", "Wait for 100%.")
        }
        val reattach = (s.alertBits ?: 0) and REATTACH_ALERT_MASK
        if (reattach != 0) {
            out += Active(
                Condition.REATTACH_CASSETTE, "Pump alert: " + PumpMessages.labels(PumpMessages.alerts(reattach)),
                "Remove the cassette and attach it again, firmly.",
            )
        }
        if (ps and ProtocolStatus.PUMP_STATE_CASSETTE_CHANGE_MODE == 0) {
            if (ps and ProtocolStatus.PUMP_STATE_CASSETTE_ATTACHED == 0) {
                out += Active(Condition.NO_CASSETTE, "No cassette attached", "Attach a cassette (Cassette set-up).")
            } else if (PairingFlow.primingActiveForDisplay(s.primingStatus)) {
                out += Active(
                    Condition.PRIMING, "Priming (%.2f U so far)".format((s.primeVolumeUe2 ?: 0) / 100.0),
                    "Stop the prime when drops form at the cannula.",
                )
            } else if (ps and ProtocolStatus.PUMP_STATE_PRIME_DONE == 0) {
                out += Active(Condition.NOT_PRIMED, "Cassette attached but not primed", "Fill and prime in Cassette set-up.")
            }
        }
        val cfg = s.configurationState
        if (cfg != null && cfg != CONFIGURED) {
            out += Active(
                Condition.UNCONFIGURED, "Pump not configured (configurationState 0x%04X)".format(cfg),
                "Configure pump: write this app's settings (Cassette set-up, or Settings).",
            )
        }
        if (s.closedLoopEnabled == true) {
            out += Active(
                Condition.CLOSED_LOOP_ON, "The pump's closed loop is ON: it doses by itself, even without a CGM",
                "Turn the loop off (Settings > Pump closed loop) before any other delivery.",
            )
        }
        if (bolusRunning(s, input.nowMs)) {
            out += Active(
                Condition.BOLUS_RUNNING,
                "Bolus running (%.2f of %.2f U)".format((s.normalBolusDeliveredUe2 ?: 0) / 100.0, (s.normalBolusRequestedUe2 ?: 0) / 100.0),
                "Let it finish or stop it.",
            )
        }
        if (s.tempBasalActive) {
            if ((s.basalRateUe2 ?: -1) == 0) {
                out += Active(
                    Condition.ZERO_TEMP_BASAL,
                    "Zero temp basal running" + (s.tempBasalDurationRemainingMin?.let { ", $it min left" } ?: ""),
                    "No insulin until it ends; stop the temp basal to return to the pattern.",
                )
            }
            out += Active(
                Condition.TEMP_BASAL_RUNNING,
                "Temp basal %.2f U/h".format((s.basalRateUe2 ?: 0) / 100.0) + (s.tempBasalDurationRemainingMin?.let { ", $it min left" } ?: ""),
                "Stop it before setting another.",
            )
        } else if (!s.basalRunning && out.none { it.severity == Severity.BLOCKING }) {
            out += Active(Condition.BASAL_STOPPED, "Basal stopped: the pump is not delivering", "Resume basal (Pump Menu or Deliver); the pump refuses a bolus or a temp basal until then.")
        }
        val alertsOther = (s.alertBits ?: 0) and REATTACH_ALERT_MASK.inv()
        if (alertsOther != 0) {
            out += Active(Condition.ALERT, "Pump alert: " + PumpMessages.labels(PumpMessages.alerts(alertsOther)), "Read it, then clear it.")
        }
        if ((s.noticeBits ?: 0) != 0) {
            out += Active(Condition.NOTICE, "Pump notice: " + PumpMessages.labels(PumpMessages.notices(s.noticeBits)), "Read it, then clear it.")
        }
        s.batteryPercent?.let { if (it in 0..BATTERY_LOW_PERCENT) out += Active(Condition.BATTERY_LOW, "Battery $it%", "Plan a battery change.") }
        s.cassetteVolumeUe2?.let { v ->
            if (input.lowInsulinUe2 > 0 && v in 1..input.lowInsulinUe2) {
                out += Active(Condition.RESERVOIR_LOW, "Reservoir %.2f U".format(v / 100.0), "Plan a cassette change.")
            }
        }
        return Result(out)
    }

    /**
     * Basal is running (the pattern or a temp basal). The pump refuses `setDeliveryLimits` 0x800A with
     * `0x13ED` while it is, and accepts it once basal is stopped.
     */
    fun basalRunning(s: PumpLink.State): Boolean = s.tempBasalActive || s.basalRunning

    /** A bolus whose delivered volume is still moving (the pump keeps the last values after a stop). */
    fun bolusRunning(s: PumpLink.State, nowMs: Long): Boolean {
        val requested = s.normalBolusRequestedUe2 ?: 0
        val delivered = s.normalBolusDeliveredUe2 ?: 0
        val movedAt = s.bolusDeliveredAtMs ?: 0L
        return requested > delivered && (nowMs - movedAt) < 15_000
    }

    /** `configurationState` of a fully configured pump. */
    const val CONFIGURED = 0x1FFFL

    /** `notificationAudioBitField` (status byte 91): 0x01 alert, 0x02 urgent alert, 0x04 alarm audio playing. */
    const val AUDIO_ALERT = 0x01
    const val AUDIO_URGENT_ALERT = 0x02
    const val AUDIO_ALARM = 0x04

    /** Alert bits 0 `reattachCassette` and 5 `checkPumpAndCassette`: the "reattach the cassette" condition. */
    const val REATTACH_ALERT_MASK = 0x0001 or 0x0020

    const val BATTERY_LOW_PERCENT = 15

    /** "alarm, alert" for byte 91; "none" for 0. */
    fun audioText(bits: Int?): String {
        val b = bits ?: return "unknown"
        if (b == 0) return "none"
        val parts = mutableListOf<String>()
        if (b and AUDIO_ALARM != 0) parts += "alarm"
        if (b and AUDIO_URGENT_ALERT != 0) parts += "urgent alert"
        if (b and AUDIO_ALERT != 0) parts += "alert"
        val rest = b and 0x07.inv()
        if (rest != 0) parts += "bits 0x%02X".format(rest)
        return parts.joinToString(", ")
    }
}

private val DELIVERY: Set<PumpConditions.CommandClass> = setOf(
    PumpConditions.CommandClass.START_BASAL,
    PumpConditions.CommandClass.TEMP_BASAL,
    PumpConditions.CommandClass.BOLUS,
    PumpConditions.CommandClass.CANNULA_FILL,
)
