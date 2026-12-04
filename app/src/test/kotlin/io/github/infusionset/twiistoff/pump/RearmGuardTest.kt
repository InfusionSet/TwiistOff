package io.github.infusionset.twiistoff.pump

import io.github.infusionset.twiistoff.pump.RearmGuard.Decision
import io.github.infusionset.twiistoff.pump.RearmGuard.Trigger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins re-arming on the existing link: one re-arm per pump restart (single-flight), proving the path, one
 * extra re-arm when a command is left unanswered and then giving up, and `alarmReset` sent once per alarm.
 * The bench case behind it (2026-12-03): two alarm resets, three arms after one restart, then no command
 * answered while the path still read "proven".
 */
class RearmGuardTest {

    private fun RearmGuard.armedAt(resetCount: Int) = also { onArmed(resetCount) }

    @Test
    fun `two triggers for one restart give one arm`() {
        val g = RearmGuard().armedAt(50)
        assertEquals(Decision.Run, g.request(Trigger.REBOOT, 51))
        // While it runs: the re-key notification of the same restart, a second status trigger, a manual arm.
        assertTrue(g.request(Trigger.REKEY, 50) is Decision.Drop)
        assertTrue(g.request(Trigger.REBOOT, 51) is Decision.Drop)
        assertTrue(g.request(Trigger.MANUAL, 51) is Decision.Drop)
        assertTrue(g.request(Trigger.UNANSWERED, 51) is Decision.Drop)
        g.finished(51)
        // Done: the same restart again, and the pump's late re-key, are dropped too.
        assertTrue(g.request(Trigger.REBOOT, 51) is Decision.Drop)
        assertTrue(g.request(Trigger.REKEY, 51) is Decision.Drop)
        assertTrue(g.request(Trigger.REKEY, null) is Decision.Drop)
    }

    @Test
    fun `a re-key that comes before the restart status runs once and the status trigger is dropped`() {
        val g = RearmGuard().armedAt(50)
        assertEquals(Decision.Run, g.request(Trigger.REKEY, 50))
        assertTrue(g.request(Trigger.REBOOT, 51) is Decision.Drop)
        g.finished(51)
        assertTrue(g.request(Trigger.REBOOT, 51) is Decision.Drop)
        assertTrue(g.request(Trigger.REKEY, 51) is Decision.Drop)
    }

    @Test
    fun `a new restart re-arms again`() {
        val g = RearmGuard().armedAt(50)
        assertEquals(Decision.Run, g.request(Trigger.REBOOT, 51))
        g.finished(51)
        assertEquals(Decision.Run, g.request(Trigger.REBOOT, 52))
        g.finished(52)
    }

    @Test
    fun `a re-key with no restart re-armed yet runs`() {
        val g = RearmGuard().armedAt(50)
        assertEquals(Decision.Run, g.request(Trigger.REKEY, 50))
    }

    @Test
    fun `an unanswered command gets one extra re-arm, then the guard gives up`() {
        val g = RearmGuard().armedAt(50)
        assertEquals(Decision.Run, g.request(Trigger.REBOOT, 51))
        g.finished(51)
        // The probe after the restart re-arm was not answered: one extra re-arm.
        assertEquals(Decision.Run, g.request(Trigger.UNANSWERED, 51))
        g.finished(51)
        // Still unanswered: no third arm.
        val d = g.request(Trigger.UNANSWERED, 51)
        assertTrue(d is Decision.GiveUp)
        assertTrue((d as Decision.GiveUp).reason.contains("Reconnect"))
    }

    @Test
    fun `at most two arms for the bench sequence`() {
        // Restart status, re-key, a manual tap while running, then commands unanswered three times.
        val g = RearmGuard().armedAt(50)
        var arms = 0
        fun ask(t: Trigger, rc: Int?) = g.request(t, rc).also { if (it == Decision.Run) { arms++; g.finished(51) } }
        ask(Trigger.REBOOT, 51)
        ask(Trigger.REKEY, 51)
        ask(Trigger.UNANSWERED, 51)
        ask(Trigger.UNANSWERED, 51)
        ask(Trigger.UNANSWERED, 51)
        assertEquals(2, arms)
    }

    @Test
    fun `an answered command restores the extra re-arm`() {
        val g = RearmGuard().armedAt(50)
        assertEquals(Decision.Run, g.request(Trigger.UNANSWERED, 50))
        g.finished(50)
        g.onAnswered()
        assertEquals(Decision.Run, g.request(Trigger.UNANSWERED, 50))
        g.finished(50)
        assertTrue(g.request(Trigger.UNANSWERED, 50) is Decision.GiveUp)
    }

    @Test
    fun `a manual re-arm or a reconnect after giving up starts afresh, but never while one runs`() {
        val g = RearmGuard().armedAt(50)
        g.request(Trigger.UNANSWERED, 50); g.finished(50)
        assertTrue(g.request(Trigger.UNANSWERED, 50) is Decision.GiveUp)
        assertEquals(Decision.Run, g.request(Trigger.RECONNECT, 50))
        assertTrue(g.request(Trigger.MANUAL, 50) is Decision.Drop)
        g.finished(50)
        assertEquals(Decision.Run, g.request(Trigger.UNANSWERED, 50))
        g.finished(50)
        assertEquals(Decision.Run, g.request(Trigger.MANUAL, 50))
        assertEquals(Trigger.MANUAL, g.runningTrigger)
        g.finished(50)
        assertNull(g.runningTrigger)
    }

    @Test
    fun `no restart seen after an alarm reset re-arms once`() {
        val g = RearmGuard().armedAt(50)
        assertEquals(Decision.Run, g.request(Trigger.NO_RESTART_SEEN, 50))
        assertTrue(g.request(Trigger.REBOOT, 51) is Decision.Drop)
        g.finished(51)
        assertTrue(g.request(Trigger.REKEY, 51) is Decision.Drop)
    }

    // ---- what an unanswered command does to the path ----

    @Test
    fun `an unanswered command on an armed session re-arms, unless a restart or a re-arm owns the path`() {
        assertEquals(UnansweredRule.Action.REARM, UnansweredRule.decide(true, CommandPath.PROVEN, false, true))
        assertEquals(UnansweredRule.Action.REARM, UnansweredRule.decide(true, CommandPath.UNKNOWN, false, true))
        assertEquals(UnansweredRule.Action.REARM, UnansweredRule.decide(true, CommandPath.UNPROVEN_AFTER_REARM, false, true))
        assertEquals(UnansweredRule.Action.IGNORE, UnansweredRule.decide(true, CommandPath.AWAITING_REBOOT, false, true))
        assertEquals(UnansweredRule.Action.IGNORE, UnansweredRule.decide(true, CommandPath.REARMING, false, true))
        assertEquals(UnansweredRule.Action.IGNORE, UnansweredRule.decide(true, CommandPath.REARM_FAILED, false, true))
        assertEquals(UnansweredRule.Action.IGNORE, UnansweredRule.decide(true, CommandPath.PROVEN, true, true))
        assertEquals(UnansweredRule.Action.IGNORE, UnansweredRule.decide(false, CommandPath.PROVEN, false, true))
        assertEquals(UnansweredRule.Action.HOLD, UnansweredRule.decide(true, CommandPath.PROVEN, false, false))
    }

    @Test
    fun `an unanswered command demotes a proven path and holds therapy`() {
        assertTrue(CommandPath.UNANSWERED.blocksTherapy)
        assertTrue(CommandPath.UNANSWERED.rearmUnderway)
        val r = PumpReadiness.evaluate(PumpLink.State(armed = true, pumpState = 0x007B, alarmBits = 0, commandPath = CommandPath.UNANSWERED))
        assertTrue(!r.canDeliver)
        assertTrue(r.verdict, r.verdict.startsWith("NOT READY"))
        assertEquals(CommandPath.UNANSWERED, r.commandPath)
        // An answer proves it again.
        assertEquals(CommandPath.PROVEN, CommandPath.UNANSWERED.onAnswered())
    }

    // ---- alarmReset once per alarm ----

    @Test
    fun `a second alarm reset is refused until the restart is seen`() {
        val g = AlarmResetGuard()
        assertNull(g.refusal(1_000, 50))
        g.sent(1_000, 50)
        val second = g.refusal(6_000, 50)
        assertNotNull(second)
        assertTrue(second!!, second.contains("once per alarm"))
        // No status since the re-arm (count unknown): still refused.
        assertNotNull(g.refusal(10_000, null))
        // The restart was seen (resetCount moved): a new alarm may be reset.
        assertNull(g.refusal(20_000, 51))
    }

    @Test
    fun `the alarm reset hold ends after a minute with no restart`() {
        val g = AlarmResetGuard()
        g.sent(0, 50)
        assertNotNull(g.refusal(AlarmResetGuard.HOLD_MS - 1, 50))
        assertNull(g.refusal(AlarmResetGuard.HOLD_MS, 50))
        g.clear()
        assertNull(g.refusal(1, 50))
    }

    @Test
    fun `waiting for the restart holds therapy and refuses another alarm reset`() {
        assertTrue(CommandPath.AWAITING_REBOOT.blocksTherapy)
        assertTrue(CommandPath.AWAITING_REBOOT.afterReboot)
        // Not a re-arm in progress: the pump's re-key notification may still start the one re-arm.
        assertTrue(!CommandPath.AWAITING_REBOOT.rearmUnderway)
        // The pump keeps byte 90 = 1 until it restarts; the held path refuses the second reset anyway.
        val s = PumpLink.State(armed = true, pumpState = 0x0433, alarmBits = 1 shl 6, alarmResetSupported = true, commandPath = CommandPath.AWAITING_REBOOT)
        assertNotNull(PumpReadiness.alarmResetRefusal(s))
        assertEquals(CommandPath.AWAITING_REBOOT, CommandPath.AWAITING_REBOOT.onAnswered())
    }
}
