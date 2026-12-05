package com.infusionset.twiistoff.pump

import com.infusionset.twiistoff.pump.PumpConditions.CommandClass
import com.infusionset.twiistoff.pump.PumpConditions.Condition
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the blocking table: which pump condition blocks which kind of command, and the wizard each one
 * points at (bench facts, 2026-12-02/03: removal, occlusion, change mode, unconfigured after pairing,
 * the pump's loop dosing without a CGM).
 */
class PumpConditionsTest {

    private val now = 1_000_000L

    private fun state(
        pumpState: Int = 0x007B,
        cfg: Long? = 0x1FFF,
        alarm: Int = 0,
        alerts: Int = 0,
        notices: Int = 0,
        basal: Int = 200,
        loop: Boolean? = false,
        path: CommandPath = CommandPath.PROVEN,
        priming: Int? = 0,
        selfTest: Int? = 100,
        audio: Int? = 0,
        resettable: Boolean? = false,
        temp: Boolean = false,
        armed: Boolean = true,
        statusAgeMs: Long = 1_000,
    ) = PumpLink.State(
        armed = armed, pumpState = pumpState, configurationState = cfg, alarmBits = alarm, alertBits = alerts,
        noticeBits = notices, basalRateUe2 = basal, closedLoopEnabled = loop, commandPath = path,
        primingStatus = priming, selfTestPercent = selfTest, notificationAudioBitField = audio,
        alarmResetSupported = resettable, tempBasalActive = temp, tempBasalDurationRemainingMin = if (temp) 25 else 0,
        lastStatusAtMs = now - statusAgeMs, batteryPercent = 80, cassetteVolumeUe2 = 25000,
    )

    @Test
    fun `untested firmware warns and blocks nothing, the tested firmware and an unknown one stay quiet`() {
        val old = eval(state().copy(risMessagesVersion = 13_053, risEventsVersion = 14_009))
        assertTrue(old.has(Condition.UNTESTED_FIRMWARE))
        val a = old.active.first { it.condition == Condition.UNTESTED_FIRMWARE }
        assertEquals(PumpConditions.Severity.WARNING, a.severity)
        assertEquals("Untested pump firmware 13.53 / 14.09 (tested: 13.76 / 14.32)", a.text)
        assertTrue(CommandClass.entries.all { c -> old.blockersFor(c).none { it.condition == Condition.UNTESTED_FIRMWARE } })
        assertFalse(eval(state().copy(risMessagesVersion = 13_076, risEventsVersion = 14_032)).has(Condition.UNTESTED_FIRMWARE))
        assertFalse(eval(state()).has(Condition.UNTESTED_FIRMWARE))
    }

    private fun eval(s: PumpLink.State, connected: Boolean = true, ltss: Boolean = true) =
        PumpConditions.evaluate(PumpConditions.Input(connected, ltss, s, now, lowInsulinUe2 = 2000))

    private val delivery = listOf(CommandClass.BOLUS, CommandClass.START_BASAL, CommandClass.TEMP_BASAL, CommandClass.CANNULA_FILL)

    @Test
    fun `a ready delivering pump blocks nothing`() {
        val r = eval(state())
        assertTrue(r.blocking.isEmpty())
        CommandClass.entries.forEach { assertTrue(it.name, r.allows(it)) }
        assertNull(r.primaryRecovery)
    }

    @Test
    fun `unconfigured after pairing blocks delivery, allows fill prime and the settings writes, and offers Configure`() {
        val r = eval(state(pumpState = 0x0029, cfg = 0, basal = 0))
        assertTrue(r.has(Condition.UNCONFIGURED))
        delivery.forEach { assertFalse(it.name, r.allows(it)) }
        assertTrue(r.allows(CommandClass.SETTINGS_WRITE))
        assertTrue(r.allows(CommandClass.FILL))
        assertTrue(r.allows(CommandClass.PRIME))
        assertTrue(r.allows(CommandClass.STOP))
        assertEquals(PumpConditions.Recovery.CASSETTE_SETUP, r.primaryRecovery) // not primed comes first
        assertTrue(r.refusal(CommandClass.BOLUS)!!.contains("refused"))
    }

    @Test
    fun `a removal alarm blocks delivery and settings writes but allows reset, battery change and stops`() {
        val r = eval(state(pumpState = 0x0433, alarm = 1 shl 6, basal = 0, resettable = true, audio = 4))
        assertTrue(r.has(Condition.ALARM))
        assertTrue(r.has(Condition.CHANGE_MODE))
        assertTrue(r.has(Condition.ALARM_SOUNDING))
        delivery.forEach { assertFalse(r.allows(it)) }
        assertFalse(r.allows(CommandClass.SETTINGS_WRITE))
        assertFalse(r.allows(CommandClass.FILL))
        assertTrue(r.allows(CommandClass.ALARM_RESET))
        assertTrue(r.allows(CommandClass.SILENCE_ALARM))
        assertTrue(r.allows(CommandClass.CHANGE_MODE))
        assertTrue(r.allows(CommandClass.STOP))
        assertEquals(PumpConditions.Recovery.ALARM, r.primaryRecovery)
        assertTrue(r.active.first { it.condition == Condition.ALARM }.action.contains("reset"))
    }

    @Test
    fun `change mode without an alarm points at a restart`() {
        val r = eval(state(pumpState = 0x0433, basal = 0))
        assertTrue(r.has(Condition.CHANGE_MODE))
        assertFalse(r.has(Condition.NO_CASSETTE)) // change mode explains the cassette state itself
        assertEquals(PumpConditions.Recovery.CHANGE_MODE, r.primaryRecovery)
        assertTrue(r.active.first { it.condition == Condition.CHANGE_MODE }.action.contains("battery"))
    }

    @Test
    fun `the pump's closed loop on blocks every delivery start but not turning it off`() {
        val r = eval(state(loop = true))
        delivery.forEach { assertFalse(r.allows(it)) }
        assertTrue(r.allows(CommandClass.SETTINGS_WRITE))
        assertEquals(PumpConditions.Recovery.LOOP_OFF, r.primaryRecovery)
        assertTrue(r.active.first { it.condition == Condition.CLOSED_LOOP_ON }.text.contains("without a CGM"))
    }

    @Test
    fun `a held command path after a restart allows only reads`() {
        val r = eval(state(path = CommandPath.REBOOTED))
        CommandClass.entries.filter { it != CommandClass.READ }.forEach { assertFalse(it.name, r.allows(it)) }
        assertTrue(r.allows(CommandClass.READ))
        assertEquals(PumpConditions.Recovery.REARM, r.primaryRecovery)
    }

    @Test
    fun `a stale status blocks everything but stops and reads`() {
        val r = eval(state(statusAgeMs = 20_000))
        assertTrue(r.has(Condition.STATUS_STALE))
        assertTrue(r.allows(CommandClass.STOP))
        assertTrue(r.allows(CommandClass.READ))
        assertFalse(r.allows(CommandClass.SETTINGS_WRITE))
    }

    @Test
    fun `no cassette and not primed point at the cassette set-up`() {
        val none = eval(state(pumpState = 0x0003, basal = 0))
        assertTrue(none.has(Condition.NO_CASSETTE))
        assertFalse(none.allows(CommandClass.FILL))
        val unprimed = eval(state(pumpState = 0x002B, basal = 0))
        assertTrue(unprimed.has(Condition.NOT_PRIMED))
        assertTrue(unprimed.allows(CommandClass.FILL))
        assertFalse(unprimed.allows(CommandClass.START_BASAL))
    }

    @Test
    fun `priming blocks a second prime and delivery, never the stop`() {
        val r = eval(state(priming = 2, pumpState = 0x0029, basal = 0))
        assertTrue(r.has(Condition.PRIMING))
        assertFalse(r.allows(CommandClass.PRIME))
        assertTrue(r.allows(CommandClass.STOP))
    }

    @Test
    fun `alert bits 0 and 5 are the reattach-the-cassette condition`() {
        val r = eval(state(alerts = 0x0001))
        assertTrue(r.has(Condition.REATTACH_CASSETTE))
        assertFalse(r.allows(CommandClass.START_BASAL))
        val other = eval(state(alerts = 0x0002))
        assertFalse(other.has(Condition.REATTACH_CASSETTE))
        assertTrue(other.has(Condition.ALERT))
        assertTrue(other.allows(CommandClass.BOLUS))
    }

    @Test
    fun `a zero temp basal is reported as such, not as basal stopped`() {
        val r = eval(state(basal = 0, temp = true))
        assertTrue(r.has(Condition.ZERO_TEMP_BASAL))
        assertFalse(r.has(Condition.BASAL_STOPPED))
        assertTrue(r.active.first { it.condition == Condition.ZERO_TEMP_BASAL }.text.contains("25 min left"))
        assertFalse(r.allows(CommandClass.TEMP_BASAL)) // stop it first
        val stopped = eval(state(basal = 0))
        assertTrue(stopped.has(Condition.BASAL_STOPPED))
    }

    @Test
    fun `basal stopped blocks a bolus and a temp basal, which the pump refuses, but not start basal`() {
        val r = eval(state(basal = 0))
        assertTrue(r.has(Condition.BASAL_STOPPED))
        assertFalse(r.allows(CommandClass.BOLUS))
        assertFalse(r.allows(CommandClass.TEMP_BASAL))
        assertTrue(r.allows(CommandClass.START_BASAL))
        assertTrue(r.allows(CommandClass.SETTINGS_WRITE))
        assertTrue(r.allows(CommandClass.STOP))
        assertTrue(r.blocking.isEmpty())
        assertTrue(r.refusal(CommandClass.BOLUS)!!.contains("Basal stopped"))
    }

    @Test
    fun `not armed without a stored key points at the new-phone wizard`() {
        val r = eval(state(armed = false), ltss = false)
        assertTrue(r.has(Condition.NO_KEY))
        assertEquals(PumpConditions.Recovery.NEW_PHONE, r.primaryRecovery)
        val withKey = eval(state(armed = false), ltss = true)
        assertTrue(withKey.has(Condition.NOT_ARMED))
        val offline = eval(state(), connected = false)
        assertTrue(offline.has(Condition.NOT_CONNECTED))
        assertFalse(offline.allows(CommandClass.STOP))
    }

    @Test
    fun `reservoir warning follows the app's low-insulin threshold`() {
        val low = eval(state().copy(cassetteVolumeUe2 = 1500))
        assertTrue(low.has(Condition.RESERVOIR_LOW))
        assertNotNull(low.active.firstOrNull { it.condition == Condition.RESERVOIR_LOW })
    }

    @Test
    fun `byte 91 audio flags read as alert, urgent alert, alarm`() {
        assertEquals("none", PumpConditions.audioText(0))
        assertEquals("alarm", PumpConditions.audioText(4))
        assertEquals("alert", PumpConditions.audioText(1))
        assertEquals("alarm, urgent alert, alert", PumpConditions.audioText(7))
        assertEquals("unknown", PumpConditions.audioText(null))
    }

    @Test
    fun `stops are never blocked by a pump condition`() {
        val conditions = listOf(
            state(alarm = 1 shl 8, pumpState = 0x043B, resettable = true),
            state(cfg = 0, pumpState = 0x0029),
            state(loop = true),
            state(priming = 2),
            state(pumpState = 0x0003),
        )
        conditions.forEach { assertTrue(eval(it).allows(CommandClass.STOP)) }
    }
}
