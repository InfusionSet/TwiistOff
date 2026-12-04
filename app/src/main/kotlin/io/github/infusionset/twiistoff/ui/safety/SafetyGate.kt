package io.github.infusionset.twiistoff.ui.safety

import io.github.infusionset.twiistoff.ble.ConnectionStatus
import io.github.infusionset.twiistoff.ble.LinkState
import io.github.infusionset.twiistoff.pump.PumpConditions
import io.github.infusionset.twiistoff.pump.PumpLink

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
     * Compute the blockers for one kind of delivery start ([command]: bolus, start basal, temp basal,
     * prime, cannula fill), from the shared condition table ([PumpConditions]) so the gate, the banners,
     * the wizards and the REST bridge state the same reason.
     *
     * [amountOutOfRange] lets a caller fold a per-action range check (e.g. a bolus amount above the
     * pump's max) into the same gate, so one disabled button explains both a system blocker and a bad
     * input with the same mechanism.
     */
    fun evaluate(
        status: ConnectionStatus,
        state: PumpLink.State,
        amountOutOfRange: String? = null,
        command: PumpConditions.CommandClass = PumpConditions.CommandClass.BOLUS,
    ): SafetyStatus {
        val result = PumpConditions.evaluate(
            PumpConditions.Input(connected = status.state == LinkState.CONNECTED, ltssStored = true, state = state),
        )
        val blockers = result.blockersFor(command).map { Blocker(it.text, it.action) }.toMutableList()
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
        io.github.infusionset.twiistoff.pump.PairingFlow.primingActiveForDisplay(state.primingStatus)

    /** True while a temp basal is running (requested and remaining duration both > 0). */
    fun tempBasalActive(state: PumpLink.State): Boolean = state.tempBasalActive

    /** Current basal rate in U/h, or null when the pump has not reported one. */
    fun basalDelivering(state: PumpLink.State): Boolean = (state.basalRateUe2 ?: 0) > 0
}
