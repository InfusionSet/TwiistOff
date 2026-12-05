package com.infusionset.twiistoff.pump

import com.infusionset.twiistoff.pump.PumpSettings.Setting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins what "not written yet" means: an import of values the pump already holds marks nothing, a verify
 * `01` clears every setting the record proves, and on a delivering pump the delivery limits are never
 * sent (skipped when unchanged, refused when changed, settled by verify when unknown).
 */
class SettingsLedgerTest {

    private val s = PumpSettings.DEFAULTS
    private val all = Setting.entries.toSet()
    private val proven = Setting.entries.filter { it.provenByVerify }.toSet()

    private fun hex(setting: Setting, p: PumpSettings = s) = SettingsLedger.hex(p.encode(setting))

    /** A ledger where the pump accepted every value of [p] (a complete configure). */
    private fun configured(p: PumpSettings = s): SettingsLedger =
        Setting.entries.fold(SettingsLedger()) { l, st -> l.written(p, st, hex(st, p)) }

    @Test
    fun `a verify 01 proves 11 settings whole`() {
        assertEquals(11, proven.size)
        // In the record but not whole (audio level, signal-loss minutes), or not compared by the pump.
        assertFalse(Setting.AUDIO.provenByVerify)
        assertFalse(Setting.CGM_SIGNAL_LOSS.provenByVerify)
        assertFalse(Setting.LOW_INSULIN.provenByVerify)
        assertFalse(Setting.WALKAWAY.provenByVerify)
        assertTrue(Setting.DELIVERY_LIMITS.provenByVerify)
        assertTrue(Setting.BASAL_PATTERN.provenByVerify)
        assertEquals(
            setOf(
                Setting.IDLE_ALERT, Setting.LOW_INSULIN, Setting.WALKAWAY, Setting.AUDIO, Setting.CGM_SIGNAL_LOSS,
                Setting.CASSETTE_REMINDER, Setting.CGM_SLEEP, Setting.CLOSED_LOOP, Setting.CGM_INFO,
            ),
            all - proven,
        )
    }

    @Test
    fun `an import on a phone that knows nothing about the pump marks every setting`() {
        val l = SettingsLedger().imported(s)
        assertEquals(all, l.unwritten)
    }

    @Test
    fun `a verify 01 after that import clears every setting it proves and leaves the rest`() {
        val l = SettingsLedger().imported(s).verified(current = s, sent = s, match = true)
        assertEquals(all - proven, l.unwritten)
        proven.forEach { assertEquals(true, l.pumpHolds(s, it)) }
        assertNull(l.pumpHolds(s, Setting.CLOSED_LOOP))
    }

    @Test
    fun `writing the rest after the verify leaves nothing unwritten`() {
        var l = SettingsLedger().imported(s).verified(s, s, true)
        (all - proven).forEach { l = l.written(s, it, hex(it)) }
        assertTrue(l.unwritten.isEmpty())
    }

    @Test
    fun `a verify 00 clears nothing`() {
        val l = SettingsLedger().imported(s).verified(s, s, false)
        assertEquals(all, l.unwritten)
    }

    @Test
    fun `importing the values the pump already holds marks nothing`() {
        val l = configured().imported(s)
        assertTrue(l.unwritten.isEmpty())
    }

    @Test
    fun `importing one different value marks only that setting`() {
        val next = s.copy(maxBolusUe2 = s.maxBolusUe2 + 100)
        val l = configured().imported(next)
        assertEquals(setOf(Setting.DELIVERY_LIMITS), l.unwritten)
        assertEquals(false, l.pumpHolds(next, Setting.DELIVERY_LIMITS))
    }

    @Test
    fun `an edit back to the value the pump holds clears the mark`() {
        val changed = s.copy(lowInsulinUe2 = 1000)
        var l = configured().replaced(s, changed)
        assertEquals(setOf(Setting.LOW_INSULIN), l.unwritten)
        l = l.replaced(changed, s)
        assertTrue(l.unwritten.isEmpty())
    }

    @Test
    fun `with nothing confirmed an edit marks only what changed (as before)`() {
        val changed = s.copy(lowInsulinUe2 = 1000)
        val l = SettingsLedger().replaced(s, changed)
        assertEquals(setOf(Setting.LOW_INSULIN), l.unwritten)
    }

    @Test
    fun `a verify 01 for a record the app changed meanwhile does not clear the changed setting`() {
        val sent = s
        val now = s.copy(maxBolusUe2 = s.maxBolusUe2 + 100)
        val l = SettingsLedger().imported(now).verified(current = now, sent = sent, match = true)
        assertTrue(Setting.DELIVERY_LIMITS in l.unwritten)
        assertEquals(false, l.pumpHolds(now, Setting.DELIVERY_LIMITS))
    }

    @Test
    fun `a verify 00 when the app believed the pump matched drops the confirmations it carries`() {
        val l = configured().verified(s, s, false)
        assertNull(l.pumpHolds(s, Setting.DELIVERY_LIMITS))
        assertNull(l.pumpHolds(s, Setting.AUDIO))
        assertEquals(true, l.pumpHolds(s, Setting.CLOSED_LOOP))
        // The pump does not compare the low-insulin alert, so a 00 says nothing about it.
        assertEquals(true, l.pumpHolds(s, Setting.LOW_INSULIN))
        assertTrue(l.unwritten.isEmpty())
        // ... so an import afterwards does not trust them.
        assertTrue(Setting.DELIVERY_LIMITS in l.imported(s).unwritten)
    }

    @Test
    fun `a verify 00 with a known unwritten compared setting keeps the confirmations`() {
        val changed = s.copy(oneButtonBolus = !s.oneButtonBolus)
        val l = configured().replaced(s, changed).verified(changed, changed, false)
        assertEquals(true, l.pumpHolds(changed, Setting.DELIVERY_LIMITS))
        assertEquals(setOf(Setting.ONE_BUTTON_BOLUS), l.unwritten)
    }

    @Test
    fun `a verify 01 does not clear the low-insulin alert, which the pump does not compare`() {
        val l = SettingsLedger().imported(s).verified(s, s, true)
        assertTrue(Setting.LOW_INSULIN in l.unwritten)
        assertTrue(Setting.WALKAWAY in l.unwritten)
    }

    @Test
    fun `a write the app changed meanwhile stays unwritten`() {
        val now = s.copy(lowInsulinUe2 = 1000)
        val l = SettingsLedger().written(now, Setting.LOW_INSULIN, hex(Setting.LOW_INSULIN, s))
        assertTrue(Setting.LOW_INSULIN in l.unwritten)
    }

    @Test
    fun `the confirmations survive the persisted text form`() {
        val l = configured()
        assertEquals(l.confirmed, SettingsLedger.parseConfirmed(l.confirmedText()))
        assertEquals(Setting.entries.size, l.confirmed.size)
    }

    @Test
    fun `malformed persisted entries are dropped`() {
        val parsed = SettingsLedger.parseConfirmed("DELIVERY_LIMITS=F401F401;NOPE=00;LOW_INSULIN=zz;WALKAWAY=0000;INSULIN_MODEL")
        assertEquals(mapOf(Setting.DELIVERY_LIMITS to "F401F401"), parsed)
        assertTrue(SettingsLedger.parseConfirmed(null).isEmpty())
    }

    // ---- Delivery limits on a delivering pump ---------------------------------------------------

    @Test
    fun `with basal stopped the limits are sent like any write`() {
        assertEquals(LimitsWrite.SEND, LimitsWrite.decide(basalRunning = false, pumpHolds = false))
        assertEquals(LimitsWrite.SEND, LimitsWrite.decide(basalRunning = false, pumpHolds = null))
        assertEquals(LimitsWrite.SEND, LimitsWrite.decide(basalRunning = false, pumpHolds = true))
    }

    @Test
    fun `with basal running unchanged limits are skipped, changed ones refused, unknown ones settled by verify`() {
        assertEquals(LimitsWrite.SKIP_UNCHANGED, LimitsWrite.decide(basalRunning = true, pumpHolds = true))
        assertEquals(LimitsWrite.NEEDS_BASAL_STOPPED, LimitsWrite.decide(basalRunning = true, pumpHolds = false))
        assertEquals(LimitsWrite.SETTLE_BY_VERIFY, LimitsWrite.decide(basalRunning = true, pumpHolds = null))
    }

    @Test
    fun `after an import and a verify 01 a rewrite-all on a delivering pump skips the limits`() {
        val l = SettingsLedger().imported(s).verified(s, s, true)
        assertEquals(LimitsWrite.SKIP_UNCHANGED, LimitsWrite.decide(true, l.pumpHolds(s, Setting.DELIVERY_LIMITS)))
    }

    @Test
    fun `basal counts as running with a rate or a temp basal`() {
        assertTrue(PumpConditions.basalRunning(PumpLink.State(basalRateUe2 = 200)))
        assertTrue(PumpConditions.basalRunning(PumpLink.State(basalRateUe2 = 0, tempBasalActive = true)))
        assertFalse(PumpConditions.basalRunning(PumpLink.State(basalRateUe2 = 0)))
        assertFalse(PumpConditions.basalRunning(PumpLink.State()))
    }
}
