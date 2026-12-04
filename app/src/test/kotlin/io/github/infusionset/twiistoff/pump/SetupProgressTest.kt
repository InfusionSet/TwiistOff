package io.github.infusionset.twiistoff.pump

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the shared app-tracked stage progress used by both drivers (Setup screen -> "ui", REST
 * bridge -> "rest"). The observable stage state comes from `pumpStatus`; these flags are the part the
 * pump does not report and therefore must be recorded by whoever sent the command.
 */
class SetupProgressTest {

    @Test
    fun `initial progress has no stages recorded`() {
        val p = SetupProgress().state.value
        assertNull(p.fillDeclaredUe2)
        assertEquals(false, p.primingStarted)
        assertEquals(false, p.primingStopped)
        assertEquals(false, p.basalStartSent)
        assertEquals(false, p.cannulaFillHandled)
        assertNull(p.lastAction)
        assertNull(p.lastSource)
    }

    @Test
    fun `fill records volume and the driver that sent it`() {
        val sp = SetupProgress()
        sp.record("rest", "fill", "fill declared") { it.copy(fillDeclaredUe2 = 30000) }
        val p = sp.state.value
        assertEquals(30000, p.fillDeclaredUe2)
        assertEquals("fill", p.lastAction)
        assertEquals("rest", p.lastSource)
        assertEquals("fill declared", p.lastResult)
        assertTrue(p.lastAtMs > 0)
    }

    @Test
    fun `prime, stop prime, basal and cannula flags accumulate`() {
        val sp = SetupProgress()
        sp.record("ui", "prime", "started") { it.copy(primingStarted = true) }
        sp.record("ui", "stop-prime", "stopped") { it.copy(primingStopped = true) }
        sp.record("ui", "basal", "started") { it.copy(basalStartSent = true) }
        sp.record("ui", "cannula-fill", "started") { it.copy(cannulaFillHandled = true) }
        val p = sp.state.value
        assertTrue(p.primingStarted)
        assertTrue(p.primingStopped)
        assertTrue(p.basalStartSent)
        assertTrue(p.cannulaFillHandled)
        assertEquals("cannula-fill", p.lastAction)
        assertEquals("ui", p.lastSource)
    }

    @Test
    fun `reset clears stage flags but records why`() {
        val sp = SetupProgress()
        sp.record("rest", "fill", "declared") { it.copy(fillDeclaredUe2 = 30000, basalStartSent = true) }
        sp.reset("disconnect")
        val p = sp.state.value
        assertNull(p.fillDeclaredUe2)
        assertEquals(false, p.basalStartSent)
        assertEquals("RESET", p.lastAction)
        assertEquals("disconnect", p.lastResult)
    }

    /**
     * Arming must not call reset(), which would wipe the registration
     * acknowledgement that the ARM stage itself requires, so every later stage would report "blocked by
     * earlier stage REGISTRATION". resetAfterArm keeps the pre-arm decision and clears the rest.
     */
    @Test
    fun `resetAfterArm keeps the registration decision and clears post-arm flags`() {
        val sp = SetupProgress()
        sp.record("rest", "registration-ack", "ack") {
            it.copy(
                registrationState = PairingFlow.RegistrationState.REGISTERED,
                registrationAcknowledged = true,
                fillDeclaredUe2 = 28000, primingStarted = true, primeCompleted = true, basalStartSent = true,
                therapyVerifyMismatch = true,
            )
        }
        sp.resetAfterArm("armed")
        val p = sp.state.value
        assertEquals(true, p.registrationAcknowledged)
        assertEquals(PairingFlow.RegistrationState.REGISTERED, p.registrationState)
        assertNull(p.fillDeclaredUe2)
        assertEquals(false, p.primingStarted)
        assertEquals(false, p.primeCompleted)
        assertEquals(false, p.basalStartSent)
        assertEquals(false, p.therapyVerifyMismatch)
        assertEquals("armed", p.lastResult)
        // A link boundary (connect/disconnect) still resets everything, the decision included.
        sp.reset("disconnect")
        assertEquals(false, sp.state.value.registrationAcknowledged)
        assertEquals(PairingFlow.RegistrationState.UNKNOWN, sp.state.value.registrationState)
    }

    @Test
    fun `last driver flips between ui and rest`() {
        val sp = SetupProgress()
        sp.record("rest", "arm", "armed")
        assertEquals("rest", sp.state.value.lastSource)
        sp.record("ui", "selfcheck", "observed")
        assertEquals("ui", sp.state.value.lastSource)
        assertEquals("selfcheck", sp.state.value.lastAction)
    }
}
