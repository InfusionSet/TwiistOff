package io.github.infusionset.twiistoff.pump.observe

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StatusTransitionsTest {

    private val idle = StatusFields(
        pumpState = 0x007B, alarmBits = 0, alertBits = 0, noticeBits = 0, primingStatus = 0,
        configurationState = 0x1FFF, closedLoopEnabled = false, basalDelivering = true,
        tempBasalActive = false, selfTestRunning = false,
    )

    @Test
    fun `first status of a session is a baseline, not an event`() {
        assertTrue(StatusTransitions.diff(null, idle).isEmpty())
    }

    @Test
    fun `identical pushes produce nothing`() {
        assertTrue(StatusTransitions.diff(idle, idle.copy()).isEmpty())
    }

    @Test
    fun `cassette detached alarm raised then cleared is named`() {
        val detached = idle.copy(alarmBits = 1 shl 6)
        val raised = StatusTransitions.diff(idle, detached)
        assertEquals(1, raised.size)
        assertEquals("alarmBits", raised[0].field)
        assertEquals("alarm RAISED: 106 Cassette Not Attached (baseDetached)", raised[0].description)
        val cleared = StatusTransitions.diff(detached, idle)
        assertEquals("alarm cleared: 106 Cassette Not Attached (baseDetached)", cleared.single().description)
        // With firstReportedAlarmInfoCode the full display id is shown.
        val withCode = StatusTransitions.diff(idle, detached.copy(alarmCode = 9411))
        assertEquals("alarm RAISED: 106-9411 Cassette Not Attached (baseDetached)", withCode.single().description)
    }

    @Test
    fun `one push can raise one bit and clear another`() {
        val a = idle.copy(alertBits = 1 shl 6) // pumpIdle
        val b = idle.copy(alertBits = 1 shl 0) // reattachCassette
        val d = StatusTransitions.diff(a, b).map { it.description }
        assertEquals(
            listOf(
                "alert RAISED: 409-0000 Reattach Cassette (reattachCassette)",
                "alert cleared: 409-0006 Pump Inactive (pumpIdle)",
            ),
            d,
        )
    }

    @Test
    fun `pumpState, priming, configuration and flags are reported`() {
        val next = idle.copy(
            pumpState = 0x0029, primingStatus = 2, configurationState = 0x0000,
            basalDelivering = false, tempBasalActive = true, closedLoopEnabled = true,
        )
        val d = StatusTransitions.diff(idle, next).map { it.description }
        // 0x007B -> 0x0029: bits lost, named with the per-bit working names (docs/driver/status-fields.md §5).
        assertTrue(d.toString(), d.contains("pumpState 0x007B -> 0x0029 (-configured, -prime done, -therapy-ready)"))
        assertTrue(d.contains("priming primingIdle -> primingActive"))
        assertTrue(d.contains("configurationState 0x00001FFF -> 0x00000000"))
        assertTrue(d.contains("basal stopped (rate 0)"))
        assertTrue(d.contains("temp basal started"))
        assertTrue(d.contains("closed loop ENABLED"))
    }

    @Test
    fun `unknown alarm bits are still surfaced`() {
        val d = StatusTransitions.diff(idle, idle.copy(alarmBits = 1 shl 12))
        assertEquals("alarm RAISED: Alarm bit 12 (bit 12)", d.single().description)
    }
}
