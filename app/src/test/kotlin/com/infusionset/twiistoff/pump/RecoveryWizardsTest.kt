package com.infusionset.twiistoff.pump

import com.infusionset.twiistoff.pump.RecoveryWizards.Act
import com.infusionset.twiistoff.pump.RecoveryWizards.Kind
import com.infusionset.twiistoff.pump.RecoveryWizards.StepState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the recovery wizards: each starts from the pump's state, the current step and its buttons follow
 * the pump through the procedure, and the branching choices lead to "resume" or "new cassette".
 */
class RecoveryWizardsTest {

    private fun state(
        pumpState: Int = 0x007B,
        alarm: Int = 0,
        resettable: Boolean? = false,
        path: CommandPath = CommandPath.PROVEN,
        basal: Int = 0,
        resetCount: Int = 50,
        cfg: Long? = 0x1FFF,
        selfTest: Int? = 100,
        audio: Int = 0,
        lastReboot: String? = null,
        armed: Boolean = true,
    ) = PumpLink.State(
        armed = armed, pumpState = pumpState, alarmBits = alarm, alarmResetSupported = resettable, commandPath = path,
        basalRateUe2 = basal, resetCount = resetCount, configurationState = cfg, selfTestPercent = selfTest,
        notificationAudioBitField = audio, lastReboot = lastReboot,
    )

    private fun plan(kind: Kind, s: PumpLink.State, choices: RecoveryChoices = RecoveryChoices(wizard = kind.name, resetCountAtStart = 50), verify: Boolean? = null, ltss: Boolean = true) =
        RecoveryWizards.plan(kind, RecoveryWizards.Input(connected = true, bonded = true, ltssStored = ltss, state = s, choices = choices, verifyMatch = verify))

    private fun current(steps: List<RecoveryWizards.Step>) = RecoveryWizards.current(steps)

    @Test
    fun `removal alarm - first the cause and the reset, with silence while sounding`() {
        val steps = plan(Kind.ALARM, state(pumpState = 0x0433, alarm = 1 shl 6, resettable = true, audio = 4))
        val first = current(steps)!!
        assertEquals("What happened", first.title)
        assertTrue(first.text.contains("Cassette Not Attached"))
        assertTrue(Act.SILENCE in first.actions)
        assertTrue(steps.first { it.title.startsWith("Reset the alarm") }.actions.contains(Act.ALARM_RESET))
    }

    @Test
    fun `an alarm the app cannot reset sends the operator to the battery change`() {
        val steps = plan(Kind.ALARM, state(pumpState = 0x0433, alarm = 1 shl 6, resettable = false))
        val reset = steps.first { it.title.startsWith("Reset the alarm") }
        assertEquals(listOf(Act.OPEN_BATTERY_WIZARD), reset.actions)
    }

    @Test
    fun `after the reset the wizard waits for the restart and the automatic re-arm`() {
        val sent = RecoveryChoices(wizard = "ALARM", alarmResetSent = true, resetCountAtStart = 50)
        val waiting = plan(Kind.ALARM, state(pumpState = 0x0003, path = CommandPath.REARMING, resetCount = 51, lastReboot = "resetCount 50 -> 51"), sent)
        assertEquals("Re-arm on the same link", current(waiting)!!.title)
        assertEquals(StepState.WAIT, current(waiting)!!.state)
        val failed = plan(Kind.ALARM, state(pumpState = 0x0003, path = CommandPath.REARM_FAILED, resetCount = 51), sent)
        assertTrue(Act.REARM in current(failed)!!.actions)
    }

    @Test
    fun `same cassette and line fixed resume with verify and start basal, no prime`() {
        val ready = state(pumpState = 0x007B, resetCount = 51)
        val asked = plan(Kind.ALARM, ready, RecoveryChoices(wizard = "ALARM", alarmResetSent = true, resetCountAtStart = 50))
        assertEquals("Same cassette or a new one?", current(asked)!!.title)
        val same = plan(Kind.ALARM, ready, RecoveryChoices(wizard = "ALARM", alarmResetSent = true, resetCountAtStart = 50, sameCassette = true))
        assertEquals("Line fixed, or infusion set changed?", current(same)!!.title)
        val fixed = RecoveryChoices(wizard = "ALARM", alarmResetSent = true, resetCountAtStart = 50, sameCassette = true, lineFixed = true)
        assertEquals(listOf(Act.VERIFY), current(plan(Kind.ALARM, ready, fixed))!!.actions)
        val verified = plan(Kind.ALARM, ready, fixed, verify = true)
        assertEquals(listOf(Act.START_BASAL), current(verified)!!.actions)
        assertTrue(verified.none { it.actions.contains(Act.OPEN_CASSETTE_SETUP) })
        assertNull(current(plan(Kind.ALARM, ready.copy(basalRateUe2 = 200), fixed, verify = true)))
    }

    @Test
    fun `new cassette or a changed infusion set leads to the full set-up`() {
        val ready = state(resetCount = 51)
        val newOne = plan(Kind.ALARM, ready, RecoveryChoices(wizard = "ALARM", alarmResetSent = true, resetCountAtStart = 50, sameCassette = false))
        assertEquals(listOf(Act.OPEN_CASSETTE_SETUP), current(newOne)!!.actions)
        val setChanged = plan(Kind.ALARM, ready, RecoveryChoices(wizard = "ALARM", alarmResetSent = true, resetCountAtStart = 50, sameCassette = true, lineFixed = false))
        assertEquals(listOf(Act.OPEN_CASSETTE_SETUP), current(setChanged)!!.actions)
    }

    @Test
    fun `battery change - suspend, tell the pump, swap, then resume on the same cassette`() {
        val running = plan(Kind.BATTERY_CHANGE, state(basal = 200))
        assertEquals(listOf(Act.STOP_BASAL), current(running)!!.actions)
        val stopped = plan(Kind.BATTERY_CHANGE, state(basal = 0))
        assertEquals(listOf(Act.BATTERY_CHANGE), current(stopped)!!.actions)
        val sent = RecoveryChoices(wizard = "BATTERY_CHANGE", changeCommandSent = true, resetCountAtStart = 50)
        val swapping = plan(Kind.BATTERY_CHANGE, state(basal = 0), sent)
        assertEquals("Swap the battery", current(swapping)!!.title)
        assertEquals(StepState.WAIT, current(swapping)!!.state)
        val back = plan(Kind.BATTERY_CHANGE, state(basal = 0, resetCount = 51), sent)
        assertEquals("Same cassette or a new one?", current(back)!!.title)
        assertTrue(back.none { it.title.startsWith("Line fixed") })
    }

    @Test
    fun `battery change - firmware below 13_54 offers no command and sends nothing else`() {
        val old = plan(Kind.BATTERY_CHANGE, state(basal = 0).copy(risMessagesVersion = 13_053, risEventsVersion = 14_009))
        val c = current(old)!!
        assertEquals("Tell the pump a battery change starts", c.title)
        assertTrue(c.actions.isEmpty())
        assertTrue(c.text, c.text.startsWith("Not offered:"))
        assertFalse(c.text, c.text.contains("8804"))
        val tested = plan(Kind.BATTERY_CHANGE, state(basal = 0).copy(risMessagesVersion = 13_076, risEventsVersion = 14_032))
        assertEquals(listOf(Act.BATTERY_CHANGE), current(tested)!!.actions)
    }

    @Test
    fun `battery change - the battery out drops the link, so the next step is reconnect and arm`() {
        val sent = RecoveryChoices(wizard = "BATTERY_CHANGE", changeCommandSent = true, resetCountAtStart = 50)
        val dropped = RecoveryWizards.plan(
            Kind.BATTERY_CHANGE,
            RecoveryWizards.Input(connected = false, bonded = true, ltssStored = true, state = PumpLink.State(), choices = sent),
        )
        val c = current(dropped)!!
        assertEquals("Reconnect and arm", c.title)
        assertEquals(listOf(Act.OPEN_CONNECT, Act.ARM), c.actions)
    }

    @Test
    fun `configure wizard - unconfigured pump offers Configure, a mismatch offers rewrite or import`() {
        val fresh = plan(Kind.CONFIGURE, state(cfg = 0, pumpState = 0x0039))
        assertEquals(Act.CONFIGURE, current(fresh)!!.actions.first())
        val mismatch = plan(Kind.CONFIGURE, state(), verify = false)
        val c = current(mismatch)!!
        assertTrue(c.text.contains("different settings"))
        assertTrue(Act.IMPORT_SETTINGS in c.actions && Act.LOAD_BENCH_PRESET in c.actions)
        val ok = plan(Kind.CONFIGURE, state(basal = 200), verify = true)
        assertNull(current(ok))
    }

    @Test
    fun `new phone - connect, key, arm, settings, then the cassette set-up when pairing cleared it`() {
        val noKey = plan(Kind.NEW_PHONE, state(armed = false), ltss = false)
        assertEquals(listOf(Act.STORE_KEY), current(noKey)!!.actions)
        val keyed = plan(Kind.NEW_PHONE, state(armed = false), ltss = true)
        assertEquals(listOf(Act.ARM), current(keyed)!!.actions)
        val cleared = plan(Kind.NEW_PHONE, state(pumpState = 0x0029, cfg = 0))
        val settings = current(cleared)!!
        assertTrue(settings.text.contains("cannot read its settings back"))
        assertTrue(cleared.first { it.title == "Cassette set-up" }.actions.contains(Act.OPEN_CASSETTE_SETUP))
    }

    @Test
    fun `restart wizard waits for the automatic re-arm, then verify and resume`() {
        val held = plan(Kind.REARM, state(path = CommandPath.REARMING, lastReboot = "status seq restarted"))
        assertEquals(StepState.WAIT, current(held)!!.state)
        val back = plan(Kind.REARM, state(), verify = true)
        assertEquals(listOf(Act.START_BASAL), current(back)!!.actions)
    }

    @Test
    fun `change mode - an alarm offers the reset, no alarm offers the battery change`() {
        val withAlarm = plan(Kind.CHANGE_MODE, state(pumpState = 0x043B, alarm = 1 shl 8, resettable = true))
        assertTrue(Act.ALARM_RESET in current(withAlarm)!!.actions)
        val noAlarm = plan(Kind.CHANGE_MODE, state(pumpState = 0x0433))
        assertEquals(listOf(Act.OPEN_BATTERY_WIZARD), current(noAlarm)!!.actions)
        assertTrue(current(noAlarm)!!.text.contains("battery change"))
    }

    @Test
    fun `the suggested wizard follows the primary condition`() {
        fun suggest(s: PumpLink.State) = RecoveryWizards.suggest(
            PumpConditions.evaluate(PumpConditions.Input(true, true, s.copy(lastStatusAtMs = 1_000L), 2_000L)),
        )
        assertEquals(Kind.ALARM, suggest(state(pumpState = 0x0433, alarm = 1 shl 6, resettable = true)))
        assertEquals(Kind.REARM, suggest(state(path = CommandPath.REARM_FAILED)))
        assertEquals(Kind.CONFIGURE, suggest(state(cfg = 0)))
        assertEquals(Kind.CHANGE_MODE, suggest(state(pumpState = 0x0433)))
        assertFalse(suggest(state(basal = 200)) != null)
    }

    @Test
    fun `a sent alarm reset is not offered again while the pump restarts`() {
        // The pump keeps the alarm and byte 90 = 1 until it has restarted: no second reset button.
        val sent = RecoveryChoices(wizard = "ALARM", alarmResetSent = true, resetCountAtStart = 50)
        for (p in listOf(CommandPath.AWAITING_REBOOT, CommandPath.REBOOTED, CommandPath.REARMING, CommandPath.UNPROVEN_AFTER_REARM)) {
            val steps = plan(Kind.ALARM, state(pumpState = 0x0433, alarm = 1 shl 6, resettable = true, path = p), sent)
            val reset = steps.first { it.title.startsWith("Reset the alarm") }
            assertTrue("$p: ${reset.actions}", Act.ALARM_RESET !in reset.actions)
            assertEquals(StepState.WAIT, reset.state)
        }
        val mode = plan(Kind.CHANGE_MODE, state(pumpState = 0x0433 or 0x0400, alarm = 1 shl 6, resettable = true, path = CommandPath.AWAITING_REBOOT))
        assertTrue(mode.none { Act.ALARM_RESET in it.actions })
    }

    @Test
    fun `an unanswered command shows the re-arm step waiting`() {
        val steps = plan(Kind.REARM, state(path = CommandPath.UNANSWERED))
        val step = steps.first { it.title == "Re-arm on the same link" }
        assertEquals(StepState.WAIT, step.state)
        assertTrue(step.text, step.text.contains("unanswered"))
    }

    // ---- Change delivery limits ----------------------------------------------------------------

    private fun limits(s: PumpLink.State, held: Boolean?, verify: Boolean? = null, stopped: Boolean = false, nowMs: Long = 1_000_000L) =
        RecoveryWizards.plan(
            Kind.CHANGE_LIMITS,
            RecoveryWizards.Input(
                connected = true, bonded = true, ltssStored = true, state = s,
                choices = RecoveryChoices(wizard = Kind.CHANGE_LIMITS.name, basalStopped = stopped),
                verifyMatch = verify, maxBasalUe2 = 2200, maxBolusUe2 = 600, limitsHeld = held, nowMs = nowMs,
            ),
        )

    @Test
    fun `change limits - unknown limits ask for a verify first`() {
        val steps = limits(state(basal = 200), held = null)
        val now = current(steps)!!
        assertEquals("New delivery limits", now.title)
        assertEquals(listOf(Act.VERIFY), now.actions)
        assertTrue(now.text, now.text.contains("max basal 22.00 U/h, max bolus 6.00 U"))
    }

    @Test
    fun `change limits - the pump already holds them, nothing to stop or write`() {
        val steps = limits(state(basal = 200), held = true, verify = true)
        assertNull(current(steps))
        assertEquals(StepState.SKIPPED, steps.first { it.title == "Suspend Insulin Delivery" }.state)
        assertEquals(StepState.DONE, steps.first { it.title == "Start basal" }.state)
    }

    @Test
    fun `change limits - changed limits on a delivering pump start with suspending delivery`() {
        val steps = limits(state(basal = 200), held = false)
        val now = current(steps)!!
        assertEquals("Suspend Insulin Delivery", now.title)
        assertEquals(listOf(Act.STOP_BASAL), now.actions)
        val write = steps.first { it.title == "Write the delivery limits" }
        assertEquals(StepState.LATER, write.state)
        assertTrue(write.actions.isEmpty())
    }

    @Test
    fun `change limits - a running bolus is waited for, not stopped`() {
        val s = state(basal = 200).copy(normalBolusRequestedUe2 = 100, normalBolusDeliveredUe2 = 40, bolusDeliveredAtMs = 999_000L)
        val step = limits(s, held = false, nowMs = 1_000_000L).first { it.title == "Suspend Insulin Delivery" }
        assertEquals(StepState.WAIT, step.state)
        assertTrue(step.actions.isEmpty())
    }

    @Test
    fun `change limits - verify 00 with unknown limits goes on to stop and write`() {
        val steps = limits(state(basal = 200), held = null, verify = false)
        assertEquals(StepState.DONE, steps.first { it.title == "New delivery limits" }.state)
        assertEquals("Suspend Insulin Delivery", current(steps)!!.title)
    }

    @Test
    fun `change limits - with basal stopped the write is next`() {
        val steps = limits(state(basal = 0), held = false, stopped = true)
        val now = current(steps)!!
        assertEquals("Write the delivery limits", now.title)
        assertEquals(listOf(Act.WRITE_LIMITS), now.actions)
        assertEquals(StepState.LATER, steps.first { it.title == "Start basal" }.state)
    }

    @Test
    fun `change limits - written and verified, start basal is offered`() {
        val steps = limits(state(basal = 0), held = true, verify = true, stopped = true)
        assertEquals(StepState.DONE, steps.first { it.title == "Suspend Insulin Delivery" }.state)
        assertEquals(StepState.DONE, steps.first { it.title == "Write the delivery limits" }.state)
        val now = current(steps)!!
        assertEquals("Start basal", now.title)
        assertEquals(listOf(Act.START_BASAL), now.actions)
    }

    @Test
    fun `change limits - written but verify 00 offers verify and rewrite, not start`() {
        val steps = limits(state(basal = 0), held = true, verify = false, stopped = true)
        val now = current(steps)!!
        assertEquals("Verify settings", now.title)
        assertEquals(listOf(Act.VERIFY, Act.CONFIGURE), now.actions)
        assertEquals(StepState.LATER, steps.first { it.title == "Start basal" }.state)
    }
}
