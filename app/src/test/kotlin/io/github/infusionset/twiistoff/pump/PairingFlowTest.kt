package io.github.infusionset.twiistoff.pump

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the pairing + new-cartridge-setup wizard state machine shared by the Setup screen and the
 * REST bridge.
 *
 * Product shape: one wizard screen per [PairingFlow.WIZARD_GROUPS] entry, in order. The setup
 * steps are honoured exactly (registration pauses before arm; self-check is
 * observed from `pumpStatus`; prime is start -> stop -> operator-confirmed primeComplete; basal is
 * verify -> (settings detour on 00) -> start). Ordering is enforced by [PairingFlow.gate]; later
 * stages are refused with the blocked stage's reason, already-done stages are safe no-ops, and the
 * stop paths are never ordering-gated while armed (safety).
 */
class PairingFlowTest {

    private fun plan(
        connected: Boolean = false,
        bonded: Boolean = false,
        bonding: Boolean = false,
        armed: Boolean = false,
        mtu: Int? = null,
        ltssStored: Boolean = true,
        ltssValid: Boolean = true,
        pumpStatusSeen: Boolean = false,
        pumpStateRaw: Int? = null,
        selfTestPercent: Int? = null,
        primingStatus: Int? = null,
        basalRateUe2: Int? = null,
        primeVolumeUe2: Int? = null,
        cassetteVolumeUe2: Int? = null,
        registrationState: PairingFlow.RegistrationState = PairingFlow.RegistrationState.UNKNOWN,
        registrationAcknowledged: Boolean = false,
        fillDeclaredUe2: Int? = null,
        primingStarted: Boolean = false,
        primingStopped: Boolean = false,
        primeCompleted: Boolean = false,
        basalStartSent: Boolean = false,
        therapyVerifyMismatch: Boolean = false,
        cannulaFillHandled: Boolean = false,
        blobAvailable: Boolean = false,
        configurationState: Long? = null,
        lastVerifyMatch: Boolean? = null,
        newCassette: Boolean = false,
    ) = PairingFlow.plan(
        PairingFlow.Input(
            connected = connected,
            bonded = bonded,
            bonding = bonding,
            armed = armed,
            mtu = mtu,
            ltssStored = ltssStored,
            ltssValid = ltssValid,
            pumpStatusSeen = pumpStatusSeen,
            pumpStateRaw = pumpStateRaw,
            selfTestPercent = selfTestPercent,
            primingStatus = primingStatus,
            basalRateUe2 = basalRateUe2,
            primeVolumeUe2 = primeVolumeUe2,
            cassetteVolumeUe2 = cassetteVolumeUe2,
            registrationState = registrationState,
            registrationAcknowledged = registrationAcknowledged,
            fillDeclaredUe2 = fillDeclaredUe2,
            primingStarted = primingStarted,
            primingStopped = primingStopped,
            primeCompleted = primeCompleted,
            basalStartSent = basalStartSent,
            therapyVerifyMismatch = therapyVerifyMismatch,
            cannulaFillHandled = cannulaFillHandled,
            blobAvailable = blobAvailable,
            configurationState = configurationState,
            lastVerifyMatch = lastVerifyMatch,
            newCassette = newCassette,
        ),
    )

    /** Bonded + registration acknowledged + armed (the normal post-pairing starting point). */
    private fun armedInput(): PairingFlow.Input = PairingFlow.Input(
        connected = true, bonded = true, armed = true,
        ltssStored = true, ltssValid = true,
        registrationState = PairingFlow.RegistrationState.REGISTERED,
        registrationAcknowledged = true,
    )

    /** Fully set up except basal: self-check complete, fill declared, prime stopped+completed. */
    private fun readyForBasalInput(): PairingFlow.Input = armedInput().copy(
        pumpStatusSeen = true, selfTestPercent = 100,
        fillDeclaredUe2 = 30000,
        primingStatus = 0, primingStarted = true, primingStopped = true, primeCompleted = true,
    )

    private fun PairingFlow.Plan.stateOf(id: PairingFlow.StepId): PairingFlow.StepState =
        steps.first { it.id == id }.state

    // ---- stage list / wizard grouping ---------------------------------------------------------

    @Test
    fun `stage order is canonical and every stage has a step`() {
        val p = plan()
        assertEquals(PairingFlow.STAGE_ORDER, p.steps.map { it.id })
        assertEquals(PairingFlow.StepId.PUMP_PAIRING_MODE, PairingFlow.STAGE_ORDER.first())
        assertEquals(PairingFlow.StepId.READY, PairingFlow.STAGE_ORDER.last())
        assertEquals(13, PairingFlow.STAGE_ORDER.size)
    }

    @Test
    fun `wizard groups cover every stage exactly once, in order, and number n of N`() {
        assertEquals(PairingFlow.WIZARD_STEP_COUNT, PairingFlow.WIZARD_GROUPS.size)
        assertEquals(11, PairingFlow.WIZARD_STEP_COUNT)
        // Every stage appears exactly once, and group order follows STAGE_ORDER.
        val flat = PairingFlow.WIZARD_GROUPS.flatten()
        assertEquals(PairingFlow.STAGE_ORDER.size, flat.size)
        assertEquals(PairingFlow.STAGE_ORDER.toSet(), flat.toSet())
        val firstIndex = flat.map { PairingFlow.STAGE_ORDER.indexOf(it) }
        assertEquals(firstIndex, firstIndex.sorted())
        // Numbering: reset+connect share screen 1, prime/stop-prime share screen 7, CONFIGURE is 8, READY is 11.
        assertEquals(1, PairingFlow.wizardStepNumber(PairingFlow.StepId.PUMP_PAIRING_MODE))
        assertEquals(1, PairingFlow.wizardStepNumber(PairingFlow.StepId.CONNECT))
        assertEquals(2, PairingFlow.wizardStepNumber(PairingFlow.StepId.BOND))
        assertEquals(3, PairingFlow.wizardStepNumber(PairingFlow.StepId.REGISTRATION))
        assertEquals(7, PairingFlow.wizardStepNumber(PairingFlow.StepId.PRIME))
        assertEquals(7, PairingFlow.wizardStepNumber(PairingFlow.StepId.STOP_PRIME))
        assertEquals(8, PairingFlow.wizardStepNumber(PairingFlow.StepId.CONFIGURE))
        assertEquals(11, PairingFlow.wizardStepNumber(PairingFlow.StepId.READY))
    }

    @Test
    fun `current stage drives the wizard step number`() {
        assertEquals(1, plan().wizardStep())
        assertEquals(2, plan(connected = true).wizardStep())
        assertEquals(3, plan(connected = true, bonded = true).wizardStep())
        assertEquals(4, plan(connected = true, bonded = true, registrationAcknowledged = true).wizardStep())
    }

    // ---- pairing / bond / registration / arm --------------------------------------------------

    @Test
    fun `nothing paired - first step is the physical reset which mentions cassette and battery`() {
        val p = plan()
        assertEquals(PairingFlow.StepId.PUMP_PAIRING_MODE, p.next?.id)
        assertFalse(p.complete)
        assertTrue(p.nextAction.contains("battery"))
        assertTrue(p.nextAction.contains("cassette"))
    }

    @Test
    fun `connected but not bonded - step 2 is bonding`() {
        val p = plan(connected = true)
        assertEquals(PairingFlow.StepId.BOND, p.next?.id)
    }

    @Test
    fun `bonding in progress - waiting for the PIN dialog`() {
        val p = plan(connected = true, bonding = true)
        assertEquals(PairingFlow.StepState.TODO, p.stateOf(PairingFlow.StepId.BOND))
        assertTrue(p.steps.first { it.id == PairingFlow.StepId.BOND }.detail.contains("PIN"))
    }

    @Test
    fun `registration is a paused step after bonding - never silently skipped`() {
        val p = plan(connected = true, bonded = true)
        val reg = p.steps.first { it.id == PairingFlow.StepId.REGISTRATION }
        assertEquals(PairingFlow.StepState.NEXT, reg.state)
        assertTrue(reg.external)
        assertEquals(PairingFlow.StepId.REGISTRATION, p.next?.id)
        // The step is not marked DONE until the operator makes a choice.
        assertFalse(p.complete)
    }

    @Test
    fun `registration detection maps the blob status byte to registered or fresh`() {
        assertEquals(
            PairingFlow.RegistrationState.REGISTERED,
            PairingFlow.classifyRegistrationStatus(0x00),
        )
        assertEquals(PairingFlow.RegistrationState.FRESH, PairingFlow.classifyRegistrationStatus(0x09))
        assertEquals(PairingFlow.RegistrationState.FRESH, PairingFlow.classifyRegistrationStatus(0x0A))
        assertEquals(PairingFlow.RegistrationState.READ_FAILED, PairingFlow.classifyRegistrationStatus(null))
        assertEquals(PairingFlow.RegistrationState.UNKNOWN, PairingFlow.classifyRegistrationStatus(0x42))
    }

    @Test
    fun `registration detail reflects the detected state and never claims it cannot be detected`() {
        val registered = plan(connected = true, bonded = true, registrationState = PairingFlow.RegistrationState.REGISTERED)
        val regDetail = registered.steps.first { it.id == PairingFlow.StepId.REGISTRATION }.detail
        assertTrue(regDetail.contains("ALREADY REGISTERED"))
        assertTrue(regDetail.contains("Detect"))
        assertFalse(regDetail.contains("cannot detect"))

        val fresh = plan(connected = true, bonded = true, registrationState = PairingFlow.RegistrationState.FRESH)
        assertTrue(fresh.steps.first { it.id == PairingFlow.StepId.REGISTRATION }.detail.contains("FRESH"))
    }

    @Test
    fun `after acknowledging registration the step moves on to arm`() {
        val p = plan(connected = true, bonded = true, registrationAcknowledged = true)
        assertEquals(PairingFlow.StepState.DONE, p.stateOf(PairingFlow.StepId.REGISTRATION))
        assertEquals(PairingFlow.StepId.ARM, p.next?.id)
    }

    @Test
    fun `arm is blocked until registration is acknowledged (ordering)`() {
        val g = PairingFlow.gate(
            PairingFlow.Input(connected = true, bonded = true, ltssStored = true, ltssValid = true),
            PairingFlow.Action.ARM,
        )
        assertFalse(g.allowed)
        assertTrue(g.reason.contains("REGISTRATION"))
    }

    @Test
    fun `bonded without a valid LTSS - arm is blocked with the LTSS reason`() {
        val p = plan(connected = true, bonded = true, ltssStored = true, ltssValid = false, registrationAcknowledged = true)
        assertEquals(PairingFlow.StepState.BLOCKED, p.stateOf(PairingFlow.StepId.ARM))
        assertEquals(PairingFlow.StepId.ARM, p.next?.id)
        assertTrue(p.nextAction.contains("not 16 or 32 bytes"))
    }

    @Test
    fun `bonded without any stored LTSS - arm is blocked and says TwiistOff does not fetch it`() {
        val p = plan(connected = true, bonded = true, ltssStored = false, ltssValid = false, registrationAcknowledged = true)
        assertEquals(PairingFlow.StepState.BLOCKED, p.stateOf(PairingFlow.StepId.ARM))
        assertTrue(p.nextAction.contains("does not fetch"))
    }

    @Test
    fun `registration detect and ack gates`() {
        val bonded = PairingFlow.Input(connected = true, bonded = true)
        assertTrue(PairingFlow.gate(bonded, PairingFlow.Action.REGISTRATION_DETECT).allowed)
        assertTrue(PairingFlow.gate(bonded, PairingFlow.Action.REGISTRATION_ACK).allowed)
        assertFalse(PairingFlow.gate(PairingFlow.Input(), PairingFlow.Action.REGISTRATION_DETECT).allowed)
        val acked = bonded.copy(registrationAcknowledged = true)
        assertTrue(PairingFlow.gate(acked, PairingFlow.Action.REGISTRATION_ACK).alreadyDone)
    }

    // ---- post-pairing stages ------------------------------------------------------------------

    @Test
    fun `armed without status - waiting for the pump self-check status`() {
        val p = plan(connected = true, bonded = true, armed = true, registrationAcknowledged = true)
        assertEquals(PairingFlow.StepId.SELF_CHECK, p.next?.id)
        assertTrue(p.steps.first { it.id == PairingFlow.StepId.SELF_CHECK }.detail.contains("Attach the cassette"))
        assertTrue(p.steps.first { it.id == PairingFlow.StepId.SELF_CHECK }.detail.contains("self-test"))
    }

    @Test
    fun `self-check running - wait, do not declare a fill, pumpState 0x0009 is reported`() {
        val p = plan(
            connected = true, bonded = true, armed = true, registrationAcknowledged = true,
            pumpStatusSeen = true, selfTestPercent = 40, pumpStateRaw = 0x0009,
        )
        assertEquals(PairingFlow.StepState.NEXT, p.stateOf(PairingFlow.StepId.SELF_CHECK))
        assertEquals(PairingFlow.StepState.TODO, p.stateOf(PairingFlow.StepId.DECLARE_FILL))
        assertTrue(p.nextAction.contains("0x0009"))
    }

    @Test
    fun `self-check complete - declare fill step explains resetPrime + 0x8003 and wire units`() {
        val p = plan(
            connected = true, bonded = true, armed = true, registrationAcknowledged = true,
            pumpStatusSeen = true, selfTestPercent = 100,
        )
        assertEquals(PairingFlow.StepId.DECLARE_FILL, p.next?.id)
        val d = p.steps.first { it.id == PairingFlow.StepId.DECLARE_FILL }.detail
        assertTrue(d.contains("0x8903"))
        assertTrue(d.contains("0x8003"))
        assertTrue(d.contains("30 75"))
    }

    @Test
    fun `fill declared - prime step is ready`() {
        val p = plan(
            connected = true, bonded = true, armed = true, registrationAcknowledged = true,
            pumpStatusSeen = true, selfTestPercent = 100, fillDeclaredUe2 = 30000,
        )
        assertEquals(PairingFlow.StepId.PRIME, p.next?.id)
        assertTrue(p.steps.first { it.id == PairingFlow.StepId.PRIME }.detail.contains("0x8900"))
    }

    @Test
    fun `prime running - live volume shown, stop prime is next`() {
        val p = plan(
            connected = true, bonded = true, armed = true, registrationAcknowledged = true,
            pumpStatusSeen = true, selfTestPercent = 100, fillDeclaredUe2 = 30000,
            primingStatus = 2, primingStarted = true, primeVolumeUe2 = 264,
        )
        assertEquals(PairingFlow.StepState.DONE, p.stateOf(PairingFlow.StepId.PRIME))
        assertEquals(PairingFlow.StepId.STOP_PRIME, p.next?.id)
        assertTrue(p.steps.first { it.id == PairingFlow.StepId.PRIME }.detail.contains("2.64 U"))
        assertTrue(p.nextAction.contains("DROPS - STOP"))
    }

    @Test
    fun `prime stopped - operator must confirm drops before primeComplete`() {
        val p = plan(
            connected = true, bonded = true, armed = true, registrationAcknowledged = true,
            pumpStatusSeen = true, selfTestPercent = 100, fillDeclaredUe2 = 30000,
            primingStatus = 3, primingStarted = true, primingStopped = true,
        )
        assertEquals(PairingFlow.StepState.NEXT, p.stateOf(PairingFlow.StepId.STOP_PRIME))
        assertTrue(p.nextAction.contains("Did drops form"))
        assertTrue(p.nextAction.contains("Prime more"))
        assertEquals(PairingFlow.StepId.STOP_PRIME, p.next?.id)
    }

    @Test
    fun `prime completed on an unconfigured pump - next step is configure`() {
        val p = plan(
            connected = true, bonded = true, armed = true, registrationAcknowledged = true,
            pumpStatusSeen = true, selfTestPercent = 100, fillDeclaredUe2 = 30000,
            primingStatus = 0, primingStarted = true, primingStopped = true, primeCompleted = true,
            configurationState = 0,
        )
        assertEquals(PairingFlow.StepState.DONE, p.stateOf(PairingFlow.StepId.STOP_PRIME))
        assertEquals(PairingFlow.StepId.CONFIGURE, p.next?.id)
        assertTrue(p.nextAction.contains("all 20"))
        assertTrue(p.nextAction.contains("0x0000"))
    }

    @Test
    fun `prime completed on a configured pump - next step is verify and start basal`() {
        val p = plan(
            connected = true, bonded = true, armed = true, registrationAcknowledged = true,
            pumpStatusSeen = true, selfTestPercent = 100, fillDeclaredUe2 = 30000,
            primingStatus = 0, primingStarted = true, primingStopped = true, primeCompleted = true,
            configurationState = 0x1FFF,
        )
        assertEquals(PairingFlow.StepState.DONE, p.stateOf(PairingFlow.StepId.CONFIGURE))
        assertEquals(PairingFlow.StepId.START_BASAL, p.next?.id)
        assertTrue(p.nextAction.contains("0x800F"))
        assertTrue(p.nextAction.contains("0x8100"))
    }

    @Test
    fun `verify mismatch on a configured pump - configure is next again, not a dead end`() {
        val p = plan(
            connected = true, bonded = true, armed = true, registrationAcknowledged = true,
            pumpStatusSeen = true, selfTestPercent = 100, fillDeclaredUe2 = 30000,
            primingStatus = 0, primingStarted = true, primingStopped = true, primeCompleted = true,
            configurationState = 0x1FFF, lastVerifyMatch = false,
        )
        assertEquals(PairingFlow.StepState.NEXT, p.stateOf(PairingFlow.StepId.CONFIGURE))
        assertEquals(PairingFlow.StepState.TODO, p.stateOf(PairingFlow.StepId.START_BASAL))
        assertTrue(p.nextAction.contains("verify answered 00"))
        assertTrue(p.nextAction.contains("import"))
    }

    @Test
    fun `configure is refused in cassette-change mode and allowed otherwise when armed`() {
        val armedStatus = armedInput().copy(pumpStatusSeen = true, pumpStateRaw = 0x0029, configurationState = 0)
        assertTrue(PairingFlow.gate(armedStatus, PairingFlow.Action.CONFIGURE).allowed)
        assertFalse(PairingFlow.gate(armedStatus.copy(pumpStateRaw = 0x0433), PairingFlow.Action.CONFIGURE).allowed)
        assertFalse(PairingFlow.gate(PairingFlow.Input(connected = true, bonded = true), PairingFlow.Action.CONFIGURE).allowed)
        val done = armedStatus.copy(configurationState = 0x1FFF, lastVerifyMatch = true)
        assertTrue(PairingFlow.gate(done, PairingFlow.Action.CONFIGURE).alreadyDone)
    }

    @Test
    fun `prime complete is accepted only at priming state 3`() {
        val stoppedEarly = readyForBasalInput().copy(primeCompleted = false, primingStatus = 1)
        val g1 = PairingFlow.gate(stoppedEarly, PairingFlow.Action.PRIME_COMPLETE)
        assertFalse(g1.allowed)
        assertTrue(g1.reason.contains("priming state 3"))
        assertTrue(PairingFlow.gate(stoppedEarly, PairingFlow.Action.PRIME).allowed) // prime more
        val minMet = stoppedEarly.copy(primingStatus = 3)
        assertTrue(PairingFlow.gate(minMet, PairingFlow.Action.PRIME_COMPLETE).allowed)
        val stillPriming = stoppedEarly.copy(primingStopped = false, primingStatus = 2)
        assertFalse(PairingFlow.gate(stillPriming, PairingFlow.Action.PRIME_COMPLETE).allowed)
    }

    @Test
    fun `stop prime is allowed whenever the pump is priming, even if this app did not start it`() {
        val running = armedInput().copy(pumpStatusSeen = true, primingStatus = 2)
        val g = PairingFlow.gate(running, PairingFlow.Action.STOP_PRIME)
        assertTrue(g.allowed)
        assertFalse(g.alreadyDone)
    }

    @Test
    fun `after an app restart on a running pump every set-up stage reads as done from the pump state`() {
        val p = plan(
            connected = true, bonded = true, armed = true,
            pumpStatusSeen = true, pumpStateRaw = 0x007B, selfTestPercent = 0,
            configurationState = 0x1FFF, basalRateUe2 = 200,
        )
        assertTrue(p.complete)
        assertEquals(PairingFlow.StepState.DONE, p.stateOf(PairingFlow.StepId.REGISTRATION)) // armed
        assertEquals(PairingFlow.StepState.DONE, p.stateOf(PairingFlow.StepId.SELF_CHECK)) // bit 0x0020
        assertEquals(PairingFlow.StepState.DONE, p.stateOf(PairingFlow.StepId.DECLARE_FILL)) // bit 0x0010
    }

    @Test
    fun `a new-cassette set-up ignores the old cassette's prime-done bit`() {
        val p = plan(
            connected = true, bonded = true, armed = true,
            pumpStatusSeen = true, pumpStateRaw = 0x007B, selfTestPercent = 100,
            configurationState = 0x1FFF, newCassette = true,
        )
        assertEquals(PairingFlow.StepId.DECLARE_FILL, p.next?.id)
    }

    @Test
    fun `after pairing the pump has no settings and no prime - the wizard starts at fill and configure follows`() {
        // Pairing mode clears the configuration and the prime: first status 0x0029, configurationState 0.
        val p = plan(
            connected = true, bonded = true, armed = true,
            pumpStatusSeen = true, pumpStateRaw = 0x0029, selfTestPercent = 100, configurationState = 0,
        )
        assertEquals(PairingFlow.StepId.DECLARE_FILL, p.next?.id)
        assertEquals(PairingFlow.StepState.TODO, p.stateOf(PairingFlow.StepId.START_BASAL))
        assertEquals(PairingFlow.StepState.NEXT, p.stateOf(PairingFlow.StepId.CONFIGURE))
    }

    @Test
    fun `the fill step says the pump shows 10 U less than declared`() {
        val p = plan(
            connected = true, bonded = true, armed = true, registrationAcknowledged = true,
            pumpStatusSeen = true, selfTestPercent = 100, fillDeclaredUe2 = 30000,
        )
        assertTrue(p.steps.first { it.id == PairingFlow.StepId.DECLARE_FILL }.detail.contains("290.00 U"))
    }

    @Test
    fun `basal started - setup complete, optional cannula fill does not block`() {
        val p = plan(
            connected = true, bonded = true, armed = true, registrationAcknowledged = true,
            pumpStatusSeen = true, selfTestPercent = 100, fillDeclaredUe2 = 30000,
            primingStatus = 0, primingStarted = true, primingStopped = true, primeCompleted = true,
            basalStartSent = true, configurationState = 0x1FFF,
        )
        assertTrue(p.complete)
        assertNull(p.next)
        assertEquals(PairingFlow.StepState.DONE, p.stateOf(PairingFlow.StepId.READY))
        assertEquals(PairingFlow.StepState.TODO, p.stateOf(PairingFlow.StepId.CANNULA_FILL))
        assertEquals(12 to 12, p.progress()) // 13 stages - 1 optional = 12 required
        assertTrue(p.nextAction.startsWith("Ready"))
    }

    @Test
    fun `basal observed in pumpStatus completes the stage without an app flag`() {
        val p = plan(
            connected = true, bonded = true, armed = true, registrationAcknowledged = true,
            pumpStatusSeen = true, selfTestPercent = 100, fillDeclaredUe2 = 30000,
            primingStatus = 0, primingStarted = true, primingStopped = true, primeCompleted = true,
            basalRateUe2 = 200, configurationState = 0x1FFF,
        )
        assertEquals(PairingFlow.StepState.DONE, p.stateOf(PairingFlow.StepId.START_BASAL))
        assertTrue(p.complete)
        assertTrue(p.steps.first { it.id == PairingFlow.StepId.START_BASAL }.detail.contains("2.00 U/h"))
    }

    @Test
    fun `cannula fill handled - optional step shows done`() {
        val p = plan(
            connected = true, bonded = true, armed = true, registrationAcknowledged = true,
            pumpStatusSeen = true, selfTestPercent = 100, fillDeclaredUe2 = 30000,
            primingStatus = 0, primingStarted = true, primingStopped = true, primeCompleted = true,
            basalStartSent = true, cannulaFillHandled = true, configurationState = 0x1FFF,
        )
        assertEquals(PairingFlow.StepState.DONE, p.stateOf(PairingFlow.StepId.CANNULA_FILL))
        assertTrue(p.complete)
    }

    // ---- ordering enforced by the state machine ------------------------------------------------

    @Test
    fun `scan and connect are allowed before the physical step is done - no deadlock`() {
        val cold = PairingFlow.Input()
        assertTrue(PairingFlow.gate(cold, PairingFlow.Action.SCAN).allowed)
        assertTrue(PairingFlow.gate(cold, PairingFlow.Action.CONNECT).allowed)
        val later = PairingFlow.gate(cold, PairingFlow.Action.FILL)
        assertFalse(later.allowed)
        assertTrue(later.reason.contains("CONNECT"))
    }

    @Test
    fun `later stages are refused before earlier ones are done - reason names the blocker`() {
        val fresh = PairingFlow.Input(connected = true, bonded = true)
        val g = PairingFlow.gate(fresh, PairingFlow.Action.FILL)
        assertFalse(g.allowed)
        assertTrue(g.reason.contains("REGISTRATION") || g.reason.contains("ARM"))
    }

    @Test
    fun `each action is allowed exactly at its stage in order`() {
        val base = PairingFlow.Input(connected = true, bonded = true, ltssStored = true, ltssValid = true)
        assertTrue(PairingFlow.gate(base, PairingFlow.Action.BOND).alreadyDone)
        assertFalse(PairingFlow.gate(base, PairingFlow.Action.ARM).allowed) // registration not acked
        val acked = base.copy(registrationAcknowledged = true)
        assertTrue(PairingFlow.gate(acked, PairingFlow.Action.ARM).allowed)

        val armed = acked.copy(armed = true)
        assertTrue(PairingFlow.gate(armed, PairingFlow.Action.SELF_CHECK).allowed)
        assertFalse(PairingFlow.gate(armed, PairingFlow.Action.FILL).allowed) // self-check not 100

        val checked = armed.copy(pumpStatusSeen = true, selfTestPercent = 100)
        assertTrue(PairingFlow.gate(checked, PairingFlow.Action.FILL).allowed)
        assertFalse(PairingFlow.gate(checked, PairingFlow.Action.PRIME).allowed)

        val filled = checked.copy(fillDeclaredUe2 = 30000)
        assertTrue(PairingFlow.gate(filled, PairingFlow.Action.PRIME).allowed)
        assertFalse(PairingFlow.gate(filled, PairingFlow.Action.STOP_PRIME).allowed)

        val priming = filled.copy(primingStarted = true, primingStatus = 2)
        assertTrue(PairingFlow.gate(priming, PairingFlow.Action.STOP_PRIME).allowed)
        assertFalse(PairingFlow.gate(priming, PairingFlow.Action.PRIME_COMPLETE).allowed)
        assertFalse(PairingFlow.gate(priming, PairingFlow.Action.BASAL).allowed)

        val stopped = priming.copy(primingStopped = true, primingStatus = 3)
        assertTrue(PairingFlow.gate(stopped, PairingFlow.Action.PRIME_COMPLETE).allowed)
        assertFalse(PairingFlow.gate(stopped, PairingFlow.Action.BASAL).allowed)

        val primed = stopped.copy(primeCompleted = true, primingStatus = 0)
        assertFalse(PairingFlow.gate(primed, PairingFlow.Action.BASAL).allowed) // not configured yet
        assertTrue(PairingFlow.gate(primed, PairingFlow.Action.CONFIGURE).allowed)
        val configured = primed.copy(configurationState = 0x1FFF)
        assertTrue(PairingFlow.gate(configured, PairingFlow.Action.BASAL).allowed)
        assertFalse(PairingFlow.gate(configured, PairingFlow.Action.CANNULA_FILL).allowed)

        val basal = configured.copy(basalStartSent = true)
        assertTrue(PairingFlow.gate(basal, PairingFlow.Action.CANNULA_FILL).allowed)
    }

    @Test
    fun `arm gate requires a valid LTSS`() {
        val g = PairingFlow.gate(
            PairingFlow.Input(connected = true, bonded = true, registrationAcknowledged = true),
            PairingFlow.Action.ARM,
        )
        assertFalse(g.allowed)
        assertTrue(g.reason.contains("LTSS"))
    }

    @Test
    fun `write-blob gate needs an armed session and a stored valid blob`() {
        val unarmed = PairingFlow.gate(
            PairingFlow.Input(connected = true, bonded = true, blobAvailable = true),
            PairingFlow.Action.WRITE_BLOB,
        )
        assertFalse(unarmed.allowed)
        assertTrue(unarmed.reason.contains("not armed"))

        val noBlob = PairingFlow.gate(
            PairingFlow.Input(connected = true, bonded = true, armed = true),
            PairingFlow.Action.WRITE_BLOB,
        )
        assertFalse(noBlob.allowed)
        assertTrue(noBlob.reason.contains("/setup/blob"))

        val ok = PairingFlow.gate(
            PairingFlow.Input(connected = true, bonded = true, armed = true, blobAvailable = true),
            PairingFlow.Action.WRITE_BLOB,
        )
        assertTrue(ok.allowed)
    }

    @Test
    fun `stop cannula fill is allowed on an armed session even out of order (safety)`() {
        val g = PairingFlow.gate(
            PairingFlow.Input(connected = true, bonded = true, armed = true),
            PairingFlow.Action.STOP_CANNULA_FILL,
        )
        assertTrue(g.allowed)
    }

    @Test
    fun `a satisfied stage is a safe idempotent no-op`() {
        val g = PairingFlow.gate(
            PairingFlow.Input(connected = true, bonded = true, armed = true, ltssStored = true, ltssValid = true),
            PairingFlow.Action.ARM,
        )
        assertTrue(g.allowed)
        assertTrue(g.alreadyDone)
    }

    // ---- LTSS validation ----------------------------------------------------------------------

    @Test
    fun `LTSS validation accepts 16 and 32 byte hex in common notations`() {
        assertTrue(PairingFlow.ltssHexValid("000102030405060708090a0b0c0d0e0f"))
        assertTrue(PairingFlow.ltssHexValid("000102030405060708090A0B0C0D0E0F"))
        assertTrue(PairingFlow.ltssHexValid("00010203 04050607 08090a0b 0c0d0e0f"))
        assertTrue(PairingFlow.ltssHexValid("0x000102030405060708090a0b0c0d0e0f"))
        assertTrue(PairingFlow.ltssHexValid("000102030405060708090a0b0c0d0e0f" + "00".repeat(16)))
    }

    @Test
    fun `LTSS validation rejects wrong lengths and non-hex`() {
        assertFalse(PairingFlow.ltssHexValid(""))
        assertFalse(PairingFlow.ltssHexValid("000102030405060708090a0b0c0d0e0"))
        assertFalse(PairingFlow.ltssHexValid("000102030405060708090a0b0c0d0e0z"))
        assertTrue(PairingFlow.ltssHexProblem("000102")!!.contains("hex characters"))
        assertNull(PairingFlow.ltssHexProblem(""))
    }

    // ---- provisioning plan --------------------------------------------------------------------

    @Test
    fun `provisioning with no blob asks for the blob`() {
        val p = PairingFlow.provisionPlan(blobValid = false, blobError = null, bonded = false, armed = false)
        assertEquals(PairingFlow.ProvisionReadiness.NO_BLOB, p.readiness)
        assertFalse(p.canWriteNow)
        assertEquals(5, p.steps.size)
    }

    @Test
    fun `provisioning with an invalid blob reports the parse error and cannot write`() {
        val p = PairingFlow.provisionPlan(
            blobValid = false,
            blobError = "not valid hex (expected 1216-1220 hex characters)",
            bonded = true,
            armed = true,
        )
        assertEquals(PairingFlow.ProvisionReadiness.INVALID_BLOB, p.readiness)
        assertFalse(p.canWriteNow)
        assertTrue(p.detail.contains("not valid hex"))
    }

    @Test
    fun `provisioning a reviewed blob before bonding says to bond first`() {
        val p = PairingFlow.provisionPlan(blobValid = true, blobError = null, bonded = false, armed = false)
        assertEquals(PairingFlow.ProvisionReadiness.NEEDS_BOND, p.readiness)
        assertFalse(p.canWriteNow)
    }

    @Test
    fun `bonded but unarmed - pairing-mode write is acked but not adopted and the binding unknown is called out`() {
        val p = PairingFlow.provisionPlan(blobValid = true, blobError = null, bonded = true, armed = false)
        assertEquals(PairingFlow.ProvisionReadiness.READY_PAIRING_MODE_EXPECTED, p.readiness)
        assertFalse(p.canWriteNow)
        assertTrue(p.title.contains("not adopted", ignoreCase = true))
        assertTrue(p.detail.contains("2026-12-01"))
        assertTrue(p.detail.contains("binds its credentials"))   // pump-side binding unknown is called out
    }

    @Test
    fun `armed session - the confirmed blob write path is allowed`() {
        val p = PairingFlow.provisionPlan(blobValid = true, blobError = null, bonded = true, armed = true)
        assertEquals(PairingFlow.ProvisionReadiness.READY_ARMED, p.readiness)
        assertTrue(p.canWriteNow)
    }
}
