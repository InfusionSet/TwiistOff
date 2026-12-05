package com.infusionset.twiistoff.pump

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins readiness (can deliver vs is delivering), the reboot detector, the command-path states, the
 * `alarmReset` gate and arm-LTSS resolution (docs/driver/ble-and-session.md §2.1, §6.2; bench, 2026-12-02).
 */
class PumpReadinessTest {

    private fun state(
        pumpState: Int? = 0x007B,
        alarm: Int = 0,
        basal: Int = 0,
        alerts: Int = 0,
        path: CommandPath = CommandPath.PROVEN,
        armed: Boolean = true,
        alarmResetSupported: Boolean? = false,
    ) = PumpLink.State(
        armed = armed, pumpState = pumpState, alarmBits = alarm, alertBits = alerts, noticeBits = 0,
        basalRateUe2 = basal, commandPath = path, alarmResetSupported = alarmResetSupported,
    )

    // ---- can deliver vs is delivering (0x007B with basal stopped is not "delivering") ----

    @Test
    fun `0x007B with basal stopped can deliver but is not delivering`() {
        val r = PumpReadiness.evaluate(state(basal = 0))
        assertTrue(r.canDeliver)
        assertFalse(r.isDelivering)
        assertTrue(r.verdict, r.verdict.startsWith("CAN DELIVER; NOT delivering"))
    }

    @Test
    fun `untested firmware is a note on readiness, never a blocker`() {
        val r = PumpReadiness.evaluate(state(basal = 0).copy(risMessagesVersion = 13_053, risEventsVersion = 14_009))
        assertTrue(r.canDeliver)
        assertTrue(r.notes.toString(), r.notes.contains("untested pump firmware 13.53 / 14.09 (tested: 13.76 / 14.32)"))
        assertTrue(PumpReadiness.evaluate(state(basal = 0).copy(risMessagesVersion = 13_076, risEventsVersion = 14_032)).notes.isEmpty())
    }

    @Test
    fun `0x007B with basal running is delivering`() {
        val r = PumpReadiness.evaluate(state(basal = 200))
        assertTrue(r.canDeliver)
        assertTrue(r.isDelivering)
        assertTrue(r.verdict.contains("2.00 U/h"))
    }

    @Test
    fun `fresh-paired 0x0001 is not ready and names the missing bits`() {
        val r = PumpReadiness.evaluate(state(pumpState = 0x0001))
        assertFalse(r.canDeliver)
        assertTrue(r.verdict.startsWith("NOT READY"))
        assertTrue(r.verdict.contains("missing: configured, cassette attached, prime done, self-test passed"))
    }

    @Test
    fun `cassette removed while delivering 0x0433 with an alarm blocks`() {
        val r = PumpReadiness.evaluate(state(pumpState = 0x0433, alarm = 1 shl 6, alarmResetSupported = true))
        assertFalse(r.pumpReady)
        assertTrue(r.blockers.any { it.contains("cassette-change mode") })
        assertTrue(r.blockers.any { it.contains("Cassette Not Attached") && it.contains("alarmReset available") })
    }

    @Test
    fun `an alarm alone blocks even with therapy-ready set`() {
        assertFalse(PumpReadiness.evaluate(state(alarm = 1 shl 8)).canDeliver)
    }

    @Test
    fun `alerts are notes, not blockers`() {
        // pumpIdle (alert bit 6) is raised on a ready pump that is not delivering.
        val r = PumpReadiness.evaluate(state(alerts = 1 shl 6))
        assertTrue(r.canDeliver)
        assertEquals("alerts: 409-0006 Pump Inactive", r.notes.single())
    }

    @Test
    fun `a held command path blocks delivery although the pump is ready`() {
        val r = PumpReadiness.evaluate(state(path = CommandPath.UNPROVEN_AFTER_REARM))
        assertTrue(r.pumpReady)
        assertFalse(r.canDeliver)
        assertTrue(r.verdict.contains("command path"))
    }

    @Test
    fun `no status yet is not ready`() {
        val r = PumpReadiness.evaluate(state(pumpState = null))
        assertFalse(r.statusKnown)
        assertFalse(r.canDeliver)
    }

    // ---- reboot detection (seq restarts at 1, resetCount +1) ----

    @Test
    fun `first status is a baseline, increasing seq is not a reboot`() {
        val d = RebootDetector()
        assertNull(d.onStatus(40, 47))
        assertNull(d.onStatus(41, 47))
        assertNull(d.onStatus(42, 47))
    }

    @Test
    fun `status seq restart is a reboot`() {
        val d = RebootDetector()
        d.onStatus(120, null)
        assertEquals("status seq restarted (120 -> 1)", d.onStatus(1, null))
    }

    @Test
    fun `resetCount change is a reboot even if seq still increases`() {
        val d = RebootDetector()
        d.onStatus(5, 47)
        assertEquals("resetCount 47 -> 48", d.onStatus(6, 48))
        assertNull(d.onStatus(7, 48))
    }

    @Test
    fun `first post-reboot frame fires on its own (seq 2560 rc 43 then seq 1 rc 44)`() {
        val d = RebootDetector()
        assertNull(d.onStatus(2559, 43))
        assertNull(d.onStatus(2560, 43))
        assertEquals("status seq restarted (2560 -> 1), resetCount 43 -> 44", d.onStatus(1, 44))
        // The next post-reboot frame is not a second reboot.
        assertNull(d.onStatus(2, 44))
    }

    @Test
    fun `clear makes the next status a baseline again`() {
        val d = RebootDetector()
        d.onStatus(100, 47)
        d.clear()
        assertNull(d.onStatus(1, 48))
    }

    // ---- command path ----

    @Test
    fun `command path states after a reboot hold therapy until a command is answered`() {
        assertFalse(CommandPath.UNKNOWN.blocksTherapy)
        assertTrue(CommandPath.REBOOTED.blocksTherapy)
        assertTrue(CommandPath.REARMING.blocksTherapy)
        assertTrue(CommandPath.UNPROVEN_AFTER_REARM.blocksTherapy)
        assertTrue(CommandPath.REARM_FAILED.blocksTherapy)
        assertEquals(CommandPath.PROVEN, CommandPath.UNPROVEN_AFTER_REARM.onAnswered())
        assertEquals(CommandPath.PROVEN, CommandPath.UNKNOWN.onAnswered())
        // The old session does not answer after a reboot; an answer must not silently clear these.
        assertEquals(CommandPath.REBOOTED, CommandPath.REBOOTED.onAnswered())
        assertEquals(CommandPath.REARM_FAILED, CommandPath.REARM_FAILED.onAnswered())
    }

    @Test
    fun `readiness never says proven while commands go unanswered`() {
        for (p in listOf(CommandPath.UNANSWERED, CommandPath.AWAITING_REBOOT, CommandPath.REARM_FAILED)) {
            val r = PumpReadiness.evaluate(state(path = p))
            assertFalse("$p", r.canDeliver)
            assertTrue(r.verdict, r.blockers.any { it.startsWith("command path: ") })
        }
    }

    // ---- alarmReset gate (byte 90): accepted at 1, refused 0x13ED at 0 ----

    @Test
    fun `alarmReset is allowed only while byte 90 is 1`() {
        assertNull(PumpReadiness.alarmResetRefusal(state(pumpState = 0x0433, alarm = 1 shl 6, alarmResetSupported = true)))
        val refused = PumpReadiness.alarmResetRefusal(state(alarmResetSupported = false))
        assertNotNull(refused)
        assertTrue(refused!!.contains("byte 90"))
        assertTrue(refused.contains("0x13ED"))
        assertNotNull(PumpReadiness.alarmResetRefusal(state(alarmResetSupported = null)))
        assertNotNull(PumpReadiness.alarmResetRefusal(state(armed = false, alarmResetSupported = true)))
        assertNotNull(PumpReadiness.alarmResetRefusal(state(alarmResetSupported = true, path = CommandPath.REBOOTED)))
    }

    // ---- POST /pump/arm with an empty body uses the stored LTSS ----

    private val ltssA = "00112233445566778899AABBCCDDEEFF"
    private val ltssB = "FFEEDDCCBBAA99887766554433221100"

    @Test
    fun `empty request uses the stored LTSS`() {
        assertEquals(ltssB to "stored", PumpReadiness.resolveArmLtss("", ltssB).getOrThrow())
        assertEquals(ltssB to "stored", PumpReadiness.resolveArmLtss(null, ltssB).getOrThrow())
        assertEquals(ltssB to "stored", PumpReadiness.resolveArmLtss("  \n", ltssB).getOrThrow())
    }

    @Test
    fun `a provided LTSS wins over the stored one`() {
        assertEquals(ltssA to "request", PumpReadiness.resolveArmLtss(ltssA, ltssB).getOrThrow())
    }

    @Test
    fun `no LTSS anywhere or a malformed one is an error`() {
        assertTrue(PumpReadiness.resolveArmLtss("", "").isFailure)
        assertTrue(PumpReadiness.resolveArmLtss("", "1234").isFailure)
        assertTrue(PumpReadiness.resolveArmLtss("xyz", ltssB).isFailure)
    }

    @Test
    fun `an unconfigured pump cannot deliver and says Configure`() {
        val r = PumpReadiness.evaluate(state().copy(configurationState = 0L))
        assertFalse(r.canDeliver)
        assertTrue(r.verdict, r.blockers.any { it.contains("not configured") && it.contains("Configure") })
        assertTrue(PumpReadiness.evaluate(state().copy(configurationState = 0x1FFFL)).canDeliver)
    }

    @Test
    fun `a zero temp basal is not called basal stopped`() {
        val r = PumpReadiness.evaluate(state(basal = 0).copy(tempBasalActive = true, tempBasalDurationRemainingMin = 42))
        assertTrue(r.verdict, r.verdict.contains("zero temp basal running, 42 min left"))
        assertFalse(r.verdict.contains("startBasal"))
    }
}
