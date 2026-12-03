package com.applehat.twiistoff.ui.safety

import com.applehat.twiistoff.ble.ConnectionStatus
import com.applehat.twiistoff.ble.LinkState
import com.applehat.twiistoff.pump.PumpLink

/**
 * Single source of truth for whether a *delivery-start* control may be enabled, and why not.
 *
 * The principle (see the UI rewrite brief): **fail closed with a stated reason**. A delivery-start
 * button is enabled only when [SafetyStatus.clear] is true; otherwise each blocker names what is
 * wrong and, where possible, the fix. Stop / suspend / acknowledge controls are NEVER gated by this —
 * they must always be reachable (the "Stop is sacred" rule).
 *
 * Everything here is derived from the pump's own `pumpStatus` broadcast ([PumpLink.State]) and the BLE
 * link ([ConnectionStatus]) — never from an optimistic local guess. A field the pump has not reported
 * reads as a blocker ("no status yet"), not as a fake "all clear".
 */
object SafetyGate {

    /**
     * A `pumpStatus` older than this (ms) is treated as stale: the pump pushes status roughly every
     * ~2 s, so a longer gap means the sealed stream stalled and the decoded state cannot be trusted
     * for a delivery decision.
     */
    const val STALE_STATUS_MS = 8_000L

    /** One reason a delivery-start action is blocked, with an actionable fix. */
    data class Blocker(val reason: String, val fix: String)

    data class SafetyStatus(val blockers: List<Blocker>) {
        /** True only when nothing blocks a delivery-start action. */
        val clear: Boolean get() = blockers.isEmpty()

        /** The first blocker's reason, for a one-line "disabled because …" label. */
        val firstReason: String? get() = blockers.firstOrNull()?.reason
    }

    /**
     * Compute the blockers for starting a delivery (bolus / basal / prime / temp basal).
     *
     * [amountOutOfRange] lets a caller fold a per-action range check (e.g. a bolus amount above the
     * pump's max) into the same gate, so one disabled button explains both a system blocker and a bad
     * input with the same mechanism.
     */
    fun evaluate(
        status: ConnectionStatus,
        state: PumpLink.State,
        amountOutOfRange: String? = null,
    ): SafetyStatus {
        val blockers = mutableListOf<Blocker>()

        if (status.state != LinkState.CONNECTED) {
            blockers.add(Blocker("Not connected", "Open Connect and finish Scan → Connect → Bond."))
            // Nothing below is meaningful without a link; return early.
            return SafetyStatus(blockers)
        }
        if (!state.armed) {
            blockers.add(Blocker("Channel not armed", "Arm the session with the LTSS on the Connect page."))
            return SafetyStatus(blockers)
        }
        if (state.pumpState == null) {
            blockers.add(Blocker("No pump status yet", "Wait for the pump's first sealed status broadcast."))
            return SafetyStatus(blockers)
        }
        val lastAt = state.lastStatusAtMs
        if (lastAt == null) {
            blockers.add(Blocker("No pump status timestamp", "Wait for the next sealed status broadcast."))
            return SafetyStatus(blockers)
        }
        val age = System.currentTimeMillis() - lastAt
        if (age > STALE_STATUS_MS) {
            blockers.add(Blocker("Pump status is stale (${age / 1000}s old)", "Check the link; wait for a fresh status before delivering."))
            return SafetyStatus(blockers)
        }

        if (state.commandPath.blocksTherapy) {
            blockers.add(
                Blocker(
                    "Command path held: " + state.commandPath.label,
                    "Wait for the automatic re-arm after the pump reboot, or re-arm (POST /pump/arm with an empty body uses the stored LTSS).",
                ),
            )
        }

        val alarm = state.alarmBits ?: 0
        if (alarm != 0) {
            blockers.add(
                Blocker(
                    "Pump Alarm: " + com.applehat.twiistoff.protocol.ProtocolStatus.alarmText(alarm, state.alarmCode),
                    "Clear the alarm condition on the pump before delivering.",
                ),
            )
        }

        val selfTest = state.selfTestPercent
        if (selfTest != null && selfTest in 1..99) {
            blockers.add(Blocker("Pump self-check running ($selfTest%)", "Wait for the startup self-test to reach 100%."))
        }

        if (com.applehat.twiistoff.pump.PairingFlow.primingActiveForDisplay(state.primingStatus)) {
            blockers.add(Blocker("Pump is priming", "Finish or stop the prime before delivering."))
        }

        if (state.closedLoopEnabled == true) {
            blockers.add(
                Blocker(
                    "Pump closed loop is ENABLED",
                    "The pump can dose on its own — turn the loop off (Adjust → Loop) before manual delivery.",
                ),
            )
        }

        if (bolusActive(state)) {
            blockers.add(Blocker("A bolus is already delivering", "Let it finish or stop it before starting another."))
        }

        amountOutOfRange?.let { blockers.add(Blocker(it, "Enter an amount within the pump's accepted range.")) }

        return SafetyStatus(blockers)
    }

    /**
     * A bolus is "running" only while its delivered volume is still moving. After a stop the pump keeps
     * the last requested/delivered values, so comparing them alone would read as "delivering" forever —
     * [PumpLink.State.bolusDeliveredAtMs] is the freshness guard (same rule the old Bolus screen used).
     */
    fun bolusActive(state: PumpLink.State): Boolean {
        val requested = state.normalBolusRequestedUe2 ?: 0
        val delivered = state.normalBolusDeliveredUe2 ?: 0
        val movedAt = state.bolusDeliveredAtMs ?: 0L
        return requested > delivered && (System.currentTimeMillis() - movedAt) < 15_000
    }

    /** True while a cassette prime is physically running (pumpStatus byte 79 in {2,5}). */
    fun primeActive(state: PumpLink.State): Boolean =
        com.applehat.twiistoff.pump.PairingFlow.primingActiveForDisplay(state.primingStatus)

    /** True while a temp basal is running (requested and remaining duration both > 0). */
    fun tempBasalActive(state: PumpLink.State): Boolean = state.tempBasalActive

    /** Current basal rate in U/h, or null when the pump has not reported one. */
    fun basalDelivering(state: PumpLink.State): Boolean = (state.basalRateUe2 ?: 0) > 0
}
