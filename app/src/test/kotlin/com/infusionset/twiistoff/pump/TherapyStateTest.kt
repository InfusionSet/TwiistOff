package com.infusionset.twiistoff.pump

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** `therapyState` (pumpStatus bytes 26-29) values measured on the saline bench pump. */
class TherapyStateTest {
    @Test
    fun patternInAZeroSlotIsRunning() {
        // A pattern running in a 0.00 U/h slot: rate 0, therapyState 0x04.
        assertTrue(TherapyState.basalRunning(0x04, 0))
        assertTrue(PumpLink.State(therapyState = 0x04, basalRateUe2 = 0).basalRunning)
    }

    @Test
    fun stoppedIsNotRunning() {
        assertFalse(TherapyState.basalRunning(0, 0))
        assertFalse(PumpLink.State(therapyState = 0, basalRateUe2 = 0).basalRunning)
    }

    @Test
    fun stopInProgressStillRuns() {
        // 1 s after stopBasal: 0x2004 with the rate still 2.00 U/h.
        assertTrue(TherapyState.basalRunning(0x2004, 200))
        // Priming alone (cassette or tubing prime) is not basal.
        assertFalse(TherapyState.basalRunning(0x2000, 0))
    }

    @Test
    fun tempBolusAndLoopOverride() {
        assertTrue(TherapyState.basalRunning(0x0C, 240))
        assertTrue(TherapyState.basalRunning(0x24, 200))
        assertTrue(TherapyState.basalRunning(0x0104, 200))
        assertTrue(TherapyState.basalRunning(0x4C04, 1556))
        // The 4 s an override runs on after loop off.
        assertTrue(TherapyState.basalRunning(0x0C04, 2082))
    }

    @Test
    fun fallsBackToRateWithoutTherapyState() {
        assertTrue(TherapyState.basalRunning(null, 200))
        assertFalse(TherapyState.basalRunning(null, 0))
        assertFalse(TherapyState.basalRunning(null, null))
    }

    @Test
    fun describesBits() {
        assertEquals("nothing running", TherapyState.describe(0))
        assertEquals("basal pattern, bolus, priming or stopping", TherapyState.describe(0x2024))
        assertEquals("basal pattern, loop override, auto mode, closed loop", TherapyState.describe(0x4C04))
        assertEquals("basal pattern, 0x10000", TherapyState.describe(0x10004))
    }
}
