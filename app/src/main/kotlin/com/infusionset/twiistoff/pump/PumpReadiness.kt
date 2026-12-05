package com.infusionset.twiistoff.pump

import com.infusionset.twiistoff.protocol.ProtocolStatus
import com.infusionset.twiistoff.protocol.PumpMessages

/**
 * Whether the encrypted command path of the armed session is known to work.
 *
 * After a pump reboot (`alarmReset` or battery change) the **status stream keeps decrypting under the
 * old session, but commands are not answered** until the session is re-armed on the existing link
 * (docs/driver/ble-and-session.md §2; seen on the bench). Driver rule: on a status-`seq`
 * restart / `resetCount` change → re-arm on the same link → prove the path with a read-only command →
 * only then send therapy commands.
 */
enum class CommandPath(val blocksTherapy: Boolean, val label: String) {
    /** Armed normally; no command answered yet. Not blocking (pre-step-2 behaviour). */
    UNKNOWN(false, "armed, not yet exercised"),

    /** A command was answered on this session. */
    PROVEN(false, "proven (a command was answered)"),

    /**
     * A command went unanswered: the path is not proven any more, whatever answered before. The app
     * re-arms on the same link once by itself ([RearmGuard]); therapy is held meanwhile.
     */
    UNANSWERED(true, "a command went unanswered - re-arming on the same link"),

    /** `alarmReset` was accepted (or its answer was lost): the pump is restarting; held until it has. */
    AWAITING_REBOOT(true, "alarm reset sent - waiting for the pump to restart"),

    /** A pump reboot was seen on the status stream; the old session no longer answers commands. */
    REBOOTED(true, "pump restarted - commands unanswered until re-armed"),

    /** Automatic same-link re-arm in progress. */
    REARMING(true, "re-arming on the same link"),

    /** Re-armed; therapy commands held until a read-only command is answered. */
    UNPROVEN_AFTER_REARM(true, "re-armed; waiting for a read-only command to be answered"),

    /** Automatic re-arm failed or commands still go unanswered: Reconnect, the Re-arm wizard, or POST /pump/arm. */
    REARM_FAILED(true, "re-arm FAILED: the pump does not answer commands - Reconnect, or re-arm with the stored key");

    /** True for the states entered because of a pump reboot. */
    val afterReboot: Boolean
        get() = this == AWAITING_REBOOT || this == REBOOTED || this == REARMING || this == UNPROVEN_AFTER_REARM || this == REARM_FAILED

    /** True while an automatic re-arm is pending or running (a further re-key trigger is part of it). */
    val rearmUnderway: Boolean
        get() = this == UNANSWERED || this == REBOOTED || this == REARMING || this == UNPROVEN_AFTER_REARM

    /** The state after a command on this session was answered (response or NACK). */
    fun onAnswered(): CommandPath =
        if (this == UNKNOWN || this == UNPROVEN_AFTER_REARM || this == UNANSWERED) PROVEN else this
}

/**
 * Detects a pump reboot from consecutive `pumpStatus` frames: the frame `seq` restarts (to 1) and
 * `resetCount` (bytes 30-31, always equal to `sessionID` 24-25) increments on every reboot
 * (docs/driver/status-fields.md §5). Clear it at each session start —
 * the first status of a session is a baseline, not an event.
 *
 * Either signal alone is enough, and the **first** post-reboot frame carries both: in a 2026-12-02
 * `alarmReset` capture the frame after seq 2560 / resetCount 43 is seq 1 / resetCount 44. PumpLink
 * feeds the detector before it publishes that frame's status, so the rebooted status and
 * `commandPath = REBOOTED` appear in the same state update.
 */
internal class RebootDetector {
    private var lastSeq: Long? = null
    private var lastResetCount: Int? = null

    /** Feed one decoded `pumpStatus`; returns the reason when it shows a reboot, else null. */
    fun onStatus(seq: Long, resetCount: Int?): String? {
        val prevReset = lastResetCount
        val prevSeq = lastSeq
        val seqRestart = prevSeq != null && seq < prevSeq
        val resetChanged = prevReset != null && resetCount != null && resetCount != prevReset
        val reason = when {
            seqRestart && resetChanged -> "status seq restarted ($prevSeq -> $seq), resetCount $prevReset -> $resetCount"
            seqRestart -> "status seq restarted ($prevSeq -> $seq)"
            resetChanged -> "resetCount $prevReset -> $resetCount"
            else -> null
        }
        lastSeq = seq
        if (resetCount != null) lastResetCount = resetCount
        return reason
    }

    fun clear() {
        lastSeq = null
        lastResetCount = null
    }
}

/**
 * Readiness, separating **can deliver** from **is delivering**: after a same-cassette reboot the pump
 * reports `0x007B` with basal **stopped** (docs/driver/setup-and-recovery.md §6.2).
 *
 * - [pumpReady]: the pump says it can deliver — `pumpState` bit `0x0040` therapy-ready and no alarm.
 * - [canDeliver]: [pumpReady] and the command path is usable (not held after a reboot).
 * - [isDelivering]: basal is running, from `therapyState` (a pattern in a 0.00 U/h slot counts; [TherapyState]).
 */
data class PumpReadiness(
    val statusKnown: Boolean,
    val pumpReady: Boolean,
    val canDeliver: Boolean,
    val isDelivering: Boolean,
    val basalRateUe2: Int?,
    /** Why [canDeliver] is false (empty when it is true). */
    val blockers: List<String>,
    /** Informational: active alerts / notices (they do not block delivery). */
    val notes: List<String>,
    val commandPath: CommandPath,
    /** A temp basal is running (a 0 U/h or 0 % temp delivers nothing but is not "basal stopped"). */
    val tempBasalActive: Boolean = false,
    /** Minutes left on the running temp basal. */
    val tempBasalRemainingMin: Int? = null,
) {
    /** One line; starts with "NOT READY" whenever [canDeliver] is false (the UI colours on that prefix). */
    val verdict: String
        get() {
            val head = when {
                !canDeliver -> "NOT READY: " + blockers.joinToString("; ")
                isDelivering -> "CAN DELIVER; delivering basal %.2f U/h".format((basalRateUe2 ?: 0) / 100.0) +
                    if (tempBasalActive) " (temp basal" + (tempBasalRemainingMin?.let { ", $it min left" } ?: "") + ")" else ""
                tempBasalActive -> "CAN DELIVER; zero temp basal running" +
                    (tempBasalRemainingMin?.let { ", $it min left" } ?: "") + " (no insulin until it ends or is stopped)"
                else -> "CAN DELIVER; NOT delivering (basal stopped - startBasal to resume)"
            }
            return if (notes.isEmpty()) head else head + " | " + notes.joinToString("; ")
        }

    companion object {
        fun evaluate(s: PumpLink.State): PumpReadiness {
            val blockers = mutableListOf<String>()
            val notes = mutableListOf<String>()
            val ps = s.pumpState
            if (!s.armed) blockers += "not armed"
            s.firmwareWarning?.let { notes += it }
            if (ps == null) {
                blockers += "no pumpStatus yet"
                return PumpReadiness(false, false, false, false, null, blockers, notes, s.commandPath)
            }
            val therapyReady = ps and ProtocolStatus.PUMP_STATE_THERAPY_READY != 0
            if (!therapyReady) {
                val missing = listOf(
                    ProtocolStatus.PUMP_STATE_CONFIGURED,
                    ProtocolStatus.PUMP_STATE_CASSETTE_ATTACHED,
                    ProtocolStatus.PUMP_STATE_PRIME_DONE,
                    ProtocolStatus.PUMP_STATE_SELF_TEST_PASSED,
                ).filter { ps and it == 0 }.map { ProtocolStatus.PUMP_STATE_BITS[it] }
                blockers += "pumpState %s lacks therapy-ready (0x0040)".format(ProtocolStatus.describePumpState(ps)) +
                    if (missing.isEmpty()) "" else "; missing: " + missing.joinToString(", ")
            }
            if (ps and ProtocolStatus.PUMP_STATE_CASSETTE_CHANGE_MODE != 0) {
                blockers += "cassette-change mode (0x0400) - cleared only by a pump reboot"
            }
            val cfg = s.configurationState
            val configured = cfg == null || cfg == PumpConditions.CONFIGURED
            if (!configured) {
                blockers += "pump not configured (configurationState 0x%04X) - Configure pump writes this app's settings".format(cfg)
            }
            val alarm = s.alarmBits ?: 0
            if (alarm != 0) {
                blockers += "ALARM " + ProtocolStatus.alarmText(alarm, s.alarmCode) +
                    if (s.alarmResetSupported == true) " (alarmReset available)" else ""
            }
            val pumpReady = therapyReady && configured && alarm == 0 && ps and ProtocolStatus.PUMP_STATE_CASSETTE_CHANGE_MODE == 0
            if (s.commandPath.blocksTherapy) blockers += "command path: " + s.commandPath.label
            if ((s.alertBits ?: 0) != 0) notes += "alerts: " + PumpMessages.labels(PumpMessages.alerts(s.alertBits))
            if ((s.noticeBits ?: 0) != 0) notes += "notices: " + PumpMessages.labels(PumpMessages.notices(s.noticeBits))
            val canDeliver = s.armed && pumpReady && !s.commandPath.blocksTherapy
            return PumpReadiness(
                statusKnown = true,
                pumpReady = pumpReady,
                canDeliver = canDeliver,
                isDelivering = s.basalRunning,
                basalRateUe2 = s.basalRateUe2,
                blockers = blockers,
                notes = notes,
                commandPath = s.commandPath,
                tempBasalActive = s.tempBasalActive,
                tempBasalRemainingMin = s.tempBasalDurationRemainingMin,
            )
        }

        /**
         * Why `alarmReset` (0x0D00) must not be sent now, or null when it may. The pump accepts it only
         * while status byte 90 `alarmResetSupported` = 1; at 0 it is refused `0x13ED` and nothing
         * reboots (docs/driver/setup-and-recovery.md §6.2). Its effect when accepted is a pump
         * **reboot** (alarm cleared, `resetCount` +1).
         */
        fun alarmResetRefusal(s: PumpLink.State): String? = when {
            !s.armed -> "not armed - POST /pump/arm first"
            s.alarmResetSupported == null ->
                "no pumpStatus carrying byte 90 (alarmResetSupported) yet - wait for a status"
            s.alarmResetSupported == false ->
                "alarmReset (0x0D00) is accepted only while pumpStatus byte 90 alarmResetSupported = 1 " +
                    "(an alarm the pump can reset is active); it is 0 now, so the pump would refuse it with 0x13ED"
            s.commandPath.blocksTherapy -> "command path: " + s.commandPath.label
            else -> null
        }

        /**
         * The LTSS an arm should use: the request's value when given, else the stored one. Returns the
         * hex and where it came from, or an error message.
         */
        fun resolveArmLtss(provided: String?, stored: String?): Result<Pair<String, String>> {
            val p = provided?.trim()?.takeIf { it.isNotBlank() }
            if (p != null) {
                PairingFlow.ltssHexProblem(p)?.let { return Result.failure(IllegalArgumentException(it)) }
                return Result.success(p to "request")
            }
            val st = stored?.trim().orEmpty()
            if (st.isBlank()) {
                return Result.failure(IllegalArgumentException("ltss required: none in the request and none stored"))
            }
            if (!PairingFlow.ltssHexValid(st)) {
                return Result.failure(IllegalArgumentException("stored LTSS is not valid hex of 16/32 bytes - pass ltss=<hex>"))
            }
            return Result.success(st to "stored")
        }
    }
}

/**
 * When an `e5332023` notification means the pump re-keyed the session (so the app must re-arm before the
 * next command), as opposed to our own arm handshake touching that characteristic. Pure; unit-tested.
 */
object RekeyRule {
    /** Notifications this soon after an arm finished are treated as part of that arm. */
    const val ARM_ECHO_WINDOW_MS = 3_000L

    fun isRekey(
        armed: Boolean,
        arming: Boolean,
        msSinceArm: Long,
        armedMaterialHex: String?,
        notifiedHex: String,
        pathAlreadyHeld: Boolean,
    ): Boolean = when {
        !armed || arming || pathAlreadyHeld -> false
        msSinceArm in 0 until ARM_ECHO_WINDOW_MS -> false
        notifiedHex.length < 40 -> false
        armedMaterialHex != null && armedMaterialHex.equals(notifiedHex, ignoreCase = true) -> false
        else -> true
    }
}
