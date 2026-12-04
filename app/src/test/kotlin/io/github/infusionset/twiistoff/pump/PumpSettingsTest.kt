package io.github.infusionset.twiistoff.pump

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins every settings encoder, the 42-byte verify record built from the same values, the configure
 * write list (order and lengths), the bounds and the export format.
 *
 * The bench vectors are the 20 values that took a bench pump from configurationState 0 to 0x1FFF on
 * 2026-12-02/03, and the verify record the pump answered 01 for.
 */
class PumpSettingsTest {

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    private val target = "2823" + "1027".repeat(47) + "5d7c"

    /** The bench configure list (opcode, value after the therapy number), in the order that reached 0x1FFF. */
    private val benchWrites = listOf(
        0x8000 to "0f00",
        0x8004 to "0000",
        0x8007 to "00",
        0x8008 to "00",
        0x8016 to "0003",
        0x8011 to "280001",
        0x8012 to "581b01",
        0x8013 to "a86101",
        0x8014 to "581b5046",
        0x8017 to "0031",
        0x801F to "28056801581ba86100",
        0x8700 to "dc1e401f401fe02eb036",
        0x8009 to "00",
        0x8019 to "c800".repeat(48) + "9808b4be",
        0x801B to "0807".repeat(48) + "70d5",
        0x801D to "1f00".repeat(48) + "7f259808",
        0x800D to target + target,
        0x800A to "98085802",
        0x800C to "01",
        0x8310 to "00".repeat(52),
    )

    @Test
    fun `bench replay values reproduce the bench configure list byte for byte, in order`() {
        val writes = PumpSettings.BENCH_REPLAY.configureWrites()
        assertEquals(20, writes.size)
        assertEquals(benchWrites.map { it.first }, writes.map { it.first.opcode })
        writes.zip(benchWrites).forEach { (w, b) ->
            assertEquals("0x%04X".format(b.first), b.second, hex(w.second))
        }
    }

    @Test
    fun `every setting encodes to its declared length - the glucose target pattern is 196 bytes`() {
        for (s in listOf(PumpSettings.DEFAULTS, PumpSettings.BENCH_REPLAY)) {
            PumpSettings.Setting.entries.forEach { st -> assertEquals(st.title, st.valueLength, s.encode(st).size) }
        }
        assertEquals(196, PumpSettings.DEFAULTS.encode(PumpSettings.Setting.TARGET_PATTERN).size)
        assertEquals(100, PumpSettings.DEFAULTS.encode(PumpSettings.Setting.BASAL_PATTERN).size)
        assertEquals(98, PumpSettings.DEFAULTS.encode(PumpSettings.Setting.ISF_PATTERN).size)
        assertEquals(100, PumpSettings.DEFAULTS.encode(PumpSettings.Setting.CARB_PATTERN).size)
    }

    @Test
    fun `bench replay verify record equals the record the pump answered 01 for`() {
        val r = PumpSettings.BENCH_REPLAY.verifyRecord()
        assertEquals(42, r.size)
        assertEquals("b4be7f2570d55d7c5d7c980858020000dc1e401f401fe02eb0360100000000010101581ba861581b5046", hex(r))
        // Same bytes as the legacy record builder.
        assertEquals(hex(TherapySettings.fullRecord(TherapySettings.Values())), hex(r))
    }

    @Test
    fun `defaults carry the chosen bench defaults into the writes and the verify record`() {
        val d = PumpSettings.DEFAULTS
        assertEquals("d007", hex(d.encode(PumpSettings.Setting.LOW_INSULIN))) // 20 U
        assertEquals("0148", hex(d.encode(PumpSettings.Setting.CASSETTE_REMINDER))) // on, 72 h
        assertEquals("01", hex(d.encode(PumpSettings.Setting.ONE_BUTTON_BOLUS)))
        assertEquals("0001", hex(d.encode(PumpSettings.Setting.AUDIO))) // quiet off, level 1
        assertEquals("280000", hex(d.encode(PumpSettings.Setting.CGM_SIGNAL_LOSS))) // 40 min, off
        assertEquals("f401f401", hex(d.encode(PumpSettings.Setting.DELIVERY_LIMITS))) // 5.00 U/h, 5.00 U
        assertEquals("00", hex(d.encode(PumpSettings.Setting.CLOSED_LOOP)))
        assertEquals("0f00", hex(d.encode(PumpSettings.Setting.IDLE_ALERT)))
        val r = d.verifyRecord()
        assertEquals("f401", hex(r.copyOfRange(10, 12))) // max basal
        assertEquals("f401", hex(r.copyOfRange(12, 14))) // max bolus
        assertEquals("d007", hex(r.copyOfRange(14, 16))) // low insulin
        assertEquals(1, r[26].toInt()) // insulin model
        assertEquals(1, r[27].toInt()) // one-button bolus
        assertEquals(0, r[28].toInt()) // walk-away
        assertEquals(0, r[29].toInt()) // unused
        assertEquals(0, r[30].toInt()) // quiet mode
        assertEquals(0, r[31].toInt()) // CGM signal loss enabled
        assertEquals(1, r[32].toInt()) // CGM low enabled
        assertEquals(1, r[33].toInt()) // CGM high enabled
        assertEquals("581ba861581b5046", hex(r.copyOfRange(34, 42)))
    }

    @Test
    fun `both presets are valid and a bad value is reported`() {
        assertEquals(emptyList<String>(), PumpSettings.DEFAULTS.problems())
        assertEquals(emptyList<String>(), PumpSettings.BENCH_REPLAY.problems())
        assertTrue(PumpSettings.DEFAULTS.copy(cassetteReminderHours = 47).problems().any { it.contains("48-72") })
        assertTrue(PumpSettings.DEFAULTS.copy(idleAlertMinutes = 20).problems().isNotEmpty())
        assertTrue(PumpSettings.DEFAULTS.copy(lowInsulinUe2 = 10100).problems().isNotEmpty()) // 101 U refused by the pump
        assertTrue(PumpSettings.DEFAULTS.copy(lowInsulinUe2 = 10000).problems().isEmpty())
        assertTrue(PumpSettings.DEFAULTS.copy(audioLevel = 4).problems().isNotEmpty())
        assertTrue(PumpSettings.DEFAULTS.copy(insulinModel = 2).problems().isNotEmpty())
        assertTrue(PumpSettings.DEFAULTS.copy(basal = List(47) { 100 }).problems().isNotEmpty())
    }

    @Test
    fun `a basal slot above the max basal rate is refused`() {
        val s = PumpSettings.DEFAULTS.withPatternRange(PumpSettings.Pattern.BASAL, 14, 18, 600) // 6.00 U/h > 5.00
        assertTrue(s.problems().any { it.contains("07:00") && it.contains("max basal") })
        assertTrue(s.copy(maxBasalUe2 = 600).problems().isEmpty())
    }

    @Test
    fun `range edit sets exactly the chosen half-hour slots`() {
        val s = PumpSettings.DEFAULTS.withPatternRange(PumpSettings.Pattern.BASAL, 12, 16, 150)
        assertEquals(List(12) { 200 } + List(4) { 150 } + List(32) { 200 }, s.basal)
        assertEquals((44 * 200 + 4 * 150) / 2, s.basalTotalPerDayUe2())
        assertTrue(s.describe(PumpSettings.Setting.BASAL_PATTERN).contains("06:00 1.50 U/h"))
    }

    @Test
    fun `changing max basal also changes the basal and carb pattern messages, which carry it`() {
        val changed = SettingsStore.changedSettings(PumpSettings.DEFAULTS, PumpSettings.DEFAULTS.copy(maxBasalUe2 = 400))
        assertEquals(
            setOf(PumpSettings.Setting.DELIVERY_LIMITS, PumpSettings.Setting.BASAL_PATTERN, PumpSettings.Setting.CARB_PATTERN),
            changed,
        )
        val one = SettingsStore.changedSettings(PumpSettings.DEFAULTS, PumpSettings.DEFAULTS.copy(oneButtonBolus = false))
        assertEquals(setOf(PumpSettings.Setting.ONE_BUTTON_BOLUS), one)
    }

    @Test
    fun `export round-trips and import validates`() {
        val s = PumpSettings.DEFAULTS.withPatternRange(PumpSettings.Pattern.ISF, 0, 10, 2500).copy(audioLevel = 2, walkawayMinutes = 10)
        val back = PumpSettings.fromJson(s.toJson()).getOrThrow()
        assertEquals(s, back)
        assertTrue(PumpSettings.fromJson("{\"format\":\"something-else\",\"version\":1}").isFailure)
        assertTrue(PumpSettings.fromJson(s.toJson().replace("\"audioLevel\": 2", "\"audioLevel\": 9")).isFailure)
        assertTrue(PumpSettings.fromJson("{\"format\":\"twiistoff-pump-settings\",\"version\":99}").isFailure)
    }

    @Test
    fun `a partial JSON edit keeps every other value`() {
        val next = PumpSettings.fromJson("{\"maxBolusUe2\": 400, \"oneButtonBolus\": false}", PumpSettings.DEFAULTS, requireHeader = false).getOrThrow()
        assertEquals(PumpSettings.DEFAULTS.copy(maxBolusUe2 = 400, oneButtonBolus = false), next)
    }

    @Test
    fun `pattern units parse and format at the wire scale`() {
        assertEquals(150, PumpSettings.Pattern.BASAL.parse("1.5"))
        assertEquals(1800, PumpSettings.Pattern.ISF.parse("18"))
        assertEquals(31, PumpSettings.Pattern.CARB.parse("3.1"))
        assertEquals("3.1", PumpSettings.Pattern.CARB.format(31))
        assertEquals("07:30", PumpSettings.slotLabel(15))
    }

    @Test
    fun `setting lookup by name or opcode`() {
        assertEquals(PumpSettings.Setting.TARGET_PATTERN, PumpSettings.Setting.byName("0x800D"))
        assertEquals(PumpSettings.Setting.AUDIO, PumpSettings.Setting.byName("audio"))
        assertFalse(PumpSettings.Setting.byName("nope") != null)
    }
}
