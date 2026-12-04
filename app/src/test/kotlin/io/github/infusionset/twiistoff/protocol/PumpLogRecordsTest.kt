package io.github.infusionset.twiistoff.protocol

import io.github.infusionset.twiistoff.ui.HistoryRow
import io.github.infusionset.twiistoff.ui.collapseSnapshots
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pump-log record decodes (docs/driver/history-log-records.md §8), pinned with REAL records read from the saline bench
 * pump on 2026-12-02 via `GET /pump/events` (event id in each comment).
 * Telemetry only: no keys, no serial. Record offset is -360 min (pump-local = UTC-6).
 */
class PumpLogRecordsTest {

    private fun hex(s: String): ByteArray = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    private fun summary(type: Int, data: String, offset: Int? = -360) = EventTypes.summary(type, hex(data), offset)

    // ---- Bolus family (§2.1) ----------------------------------------------------------------

    @Test
    fun `acceptance - occluded bolus 32 shows what it actually delivered`() {
        // Occlusion log, record 8817, 0x005A: delivered 0, requested 6.00 U, id 32, category 5, dual 0, 51 s.
        val s = summary(0x005A, "00005802200005003300000000000000")!!
        assertTrue(s, s.contains("stopped: 0.00 of 6.00 U, manual"))
        assertEquals("Bolus 32 stopped: 0.00 of 6.00 U, manual, after 51 s", s)
    }

    @Test
    fun `bolus start and completion records from the bench`() {
        // Occlusion log, record 8810, 0x0059: bolus 32 requested 6.00 U, category 5.
        assertEquals("Bolus 32 started: 6.00 U, manual", summary(0x0059, "5802200000000000000005"))
        // Occlusion log, records 8804 / 8805: bolus 31 started, completed 6.00 of 6.00 U in 237 s (15:22:38 -> 15:26:35).
        assertEquals("Bolus 31 started: 6.00 U, manual", summary(0x0059, "58021F0000000000000005"))
        assertEquals("Bolus 31 completed: 6.00 U, manual, in 237 s", summary(0x005B, "580258021F000500ED00000000000000"))
    }

    @Test
    fun `category 1 is the pump button and a partial completion shows both amounts`() {
        // Synthetic layout vectors modelled on app-log bolus ids 5 (pump button) and 3 (stopped at 0.36 of 1.00 U);
        // duration and the dual flag are made up to exercise those fields.
        assertEquals("Bolus 5 started: 1.00 U, pump button", summary(0x0059, "6400050000000000000001"))
        assertEquals("Bolus 3 stopped: 0.36 of 1.00 U, manual, after 20 s, part of a dual bolus",
            summary(0x005A, "24006400030005011400000000000000"))
    }

    // ---- Alarm / alert / notice display ids --------------------------------------------------

    @Test
    fun `alarm records carry bit, info code and display id`() {
        // Occlusion log, record 8811: occlusion, info 0x17D4 = 6100, "108-6100".
        assertEquals("108-6100 Line Blocked (alarm occlusion, info 6100)", summary(0x0004, "0800D4173130382D363130300000"))
        // Cassette-removal log, record 8477: cassette removed while delivering, info 0x24C3 = 9411, "106-9411".
        assertEquals("106-9411 Cassette Not Attached (alarm baseDetached, info 9411)", summary(0x0004, "0600C3243130362D393431310000"))
    }

    @Test
    fun `alert and notice records carry their display ids`() {
        // Occlusion log, record 8818: alert 3 bolusStopped, "409-0003".
        assertEquals("409-0003 Interrupted Bolus (alert bolusStopped)", summary(0x0003, "00000000033430392D303030330000"))
        // App-era record 4125: notice 4 utcTimeChanged, "509-0004".
        assertEquals("509-0004 System Time Updated (notice utcTimeChanged)", summary(0x0099, "04003530392D303030340000"))
        assertEquals("409-0006", EventTypes.displayCode(hex("0F000000063430392D303030360000"), 5))
        assertNull(EventTypes.displayCode(hex("0000FF01"), 0))
    }

    // ---- Audio (§1) --------------------------------------------------------------------------

    @Test
    fun `audio setting records from our configure write 0x8016 00 03`() {
        // C1 8410 / 8411: quiet off (setting write), level medium -> high, gain 0x50 -> 0x100.
        assertEquals("Quiet mode off (setting write)", summary(0x00E9, "0001"))
        assertEquals("Audio level medium → high (gain 0x50 → 0x100)", summary(0x00E4, "020350000001"))
        // Boot-time default (247 boot records are 0000) and one observed quiet-on save (0101).
        assertEquals("Quiet mode off (power-on default)", summary(0x00E9, "0000"))
        assertEquals("Quiet mode on (setting write)", summary(0x00E9, "0101"))
    }

    // ---- 10-minute snapshot (§3) ---------------------------------------------------------------

    @Test
    fun `10-minute snapshot decodes basal, reservoir and the last bolus`() {
        // Cassette-removal log, record 8454 (12:20 local): basal 2.00 U/h, reservoir 0x6EE0 = 283.84 U, last bolus 0.10 U (id 24, 17:47 on 11-30).
        assertEquals(
            "basal 2.00 U/h · reservoir 283.84 U · last bolus 0.10 U manual at 17:47",
            summary(0x0096, "01000059C8000000E06E0A007588942305D0E172"),
        )
        // Cassette-removal log, record 8483, after the 13:25 detach: basal stopped, reservoir 281.66 U.
        assertEquals(
            "basal stopped · reservoir 281.66 U · last bolus 0.10 U manual at 17:47",
            summary(0x0096, "0000005900000000066E0A0075889423054F7B78"),
        )
        // Occlusion log, record 8806: last bolus = bolus 31 (6.00 U, completed 15:26:35); reservoir 249.83 U.
        assertEquals(
            "basal 2.00 U/h · reservoir 249.83 U · last bolus 6.00 U manual",
            summary(0x0096, "01000061C8000000976158028B0A972305BB5BEC", offset = null),
        )
    }

    @Test
    fun `snapshot is no longer noise and runs of it collapse into one row`() {
        assertFalse(EventTypes.isNoise(0x0096))
        assertTrue(EventTypes.isSnapshot(0x0096))
        assertEquals(EventTypes.Family.Snapshot, EventTypes.family(0x0096))
        assertEquals("10-min snapshot", EventTypes.name(0x0096))
        assertTrue(EventTypes.isNoise(0x0039))

        // Newest-first list as in the History tab (occlusion log records 8818..8804).
        val types = listOf(0x0003, 0x005A, 0x0096, 0x0096, 0x0059, 0x0096)
        val rows = collapseSnapshots(types) { it }
        assertEquals(5, rows.size)
        assertEquals(HistoryRow.Single(0x005A), rows[1])
        assertEquals(HistoryRow.Snapshots(listOf(0x0096, 0x0096)), rows[2])
        assertEquals(HistoryRow.Snapshots(listOf(0x0096)), rows[4])
    }

    // ---- Settings / cassette writes (§5.1-§5.2), C1 configure records 8400-8453 -----------------

    @Test
    fun `settings and cassette records from the configure walk`() {
        assertEquals("Pump-idle alert after 15 min", summary(0x009F, "0F00"))
        assertEquals("CGM alerts: low on 70, high on 250 mg/dL, signal loss on 40 min", summary(0x00DF, "0101581BA861280001"))
        assertEquals("Glucose display range 70-180 mg/dL", summary(0x008E, "581B5046"))
        assertEquals("Max basal 22.00 U/h", summary(0x0091, "9808"))
        assertEquals("Max bolus 6.00 U", summary(0x0092, "5802"))
        assertEquals("Basal pattern stored (CRC B4BE)", summary(0x0050, "B4BE"))
        assertEquals("Basal pattern 00:00-06:00: 2.00 U/h", summary(0x0089, "00" + "C800".repeat(12)))
        assertEquals("Cassette filled with 300.00 U", summary(0x0075, "3075"))
        assertEquals("Prime stopped after 6.16 U", summary(0x003E, "6802"))
        assertEquals("Prime complete, 6.16 U primed", summary(0x003F, "6802"))
        assertEquals("Alerts cleared: pumpIdle", summary(0x0084, "4000"))
        assertEquals("Time zone UTC-360 min", summary(0x00E5, "98FE"))
        assertEquals(EventTypes.Family.Settings, EventTypes.family(0x00E4))
        assertEquals(EventTypes.Family.Alarm, EventTypes.family(0x0003))
    }

    // ---- Calculator boluses, meals, loop and cannula records (bench 2026-12-03) ---------------------

    @Test
    fun `calculator bolus records show carbs and a u16 meal id, not a u32`() {
        // Bolus 34: 0.10 U, carbs 10 g, meal id 0x2439 = 9273 (the 0x007E record's event id), category 2.
        assertEquals("Bolus 34 started: 0.10 U, calculator, carbs only, carbs 10 g, meal id 9273", summary(0x0059, "0A0022000A003924000002"))
        // Bolus 35 completed: category 4, 15 s, carbs 10 g, meal id 0x243E = 9278.
        assertEquals(
            "Bolus 35 completed: 0.10 U, calculator, BG correction + carbs, in 15 s, carbs 10 g, meal id 9278",
            summary(0x005B, "0A000A00230004000F000A003E240000"),
        )
        assertEquals("Glucose 120 mg/dL entered", summary(0x0082, "E02E0F7A9723000000000000"))
        assertEquals("Meal entered: 10.00 g carbs", summary(0x007E, "E803B4002E7A9723" + "00".repeat(16)))
    }

    @Test
    fun `cannula fill stop, delivery state, alert clear and the pump loop decode`() {
        assertEquals("Cannula fill 37 stopped: 0.11 of 0.70 U", summary(0x0060, "0B0046002500"))
        assertEquals("Alerts cleared: noRemoteInterface", summary(0x0084, "1000"))
        assertEquals("Temp basal completed after 60 min", summary(0x0058, "3C00"))
        assertEquals("Pump closed loop ON", summary(0x00E1, "01010000"))
        assertEquals("Pump closed loop off", summary(0x00E1, "00010000"))
        assertEquals("Pump loop override 16.57 U/h for 30 min (programmed 2.00 U/h)", summary(0x00F2, "79061E00C8002300"))
        assertTrue(summary(0x00E2, "0100")!!.startsWith("Basal delivery state: manual pattern"))
        assertEquals(EventTypes.Family.Delivery, EventTypes.family(0x00F2))
    }
}
