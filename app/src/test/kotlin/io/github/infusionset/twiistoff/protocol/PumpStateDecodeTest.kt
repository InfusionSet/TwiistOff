package io.github.infusionset.twiistoff.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the `pumpState` decode: the u16 bit set at pumpStatus bytes 0-1 (not "byte 1 = enum"), labelled
 * per bit with the working names established from 2,421 frames (docs/driver/status-fields.md §5) instead of
 * whole-value labels. Also bytes 90/91.
 */
class PumpStateDecodeTest {

    private fun status(b0: Int, b1: Int): ByteArray = ByteArray(96).also { it[0] = b0.toByte(); it[1] = b1.toByte() }

    @Test
    fun `describePumpStatus reads the u16 at bytes 0-1`() {
        assertTrue(ProtocolStatus.describePumpStatus(status(0x29, 0x00)).contains("state=0x0029 (base, cassette attached, self-test passed)"))
        assertTrue(ProtocolStatus.describePumpStatus(status(0x7B, 0x00)).contains("state=0x007B"))
        assertTrue(ProtocolStatus.describePumpStatus(status(0x01, 0x00)).contains("state=0x0001 (base)"))
    }

    @Test
    fun `the old byte-1 value 4 is bit 0x0400 cassette-change mode`() {
        val d = ProtocolStatus.describePumpStatus(status(0x2B, 0x04))
        assertTrue(d, d.contains("state=0x042B (base, configured, cassette attached, self-test passed, cassette-change mode)"))
        assertFalse(d.contains("normal"))
    }

    @Test
    fun `every working-name bit is labelled`() {
        assertEquals(
            "0x007B (base, configured, cassette attached, prime done, self-test passed, therapy-ready)",
            ProtocolStatus.describePumpState(0x007B),
        )
        // Cassette removed while delivering: change mode set by the pump, cassette bit gone.
        assertEquals(
            "0x0433 (base, configured, prime done, self-test passed, cassette-change mode)",
            ProtocolStatus.describePumpState(0x0433),
        )
        assertEquals("0x0810 (prime done, boot)", ProtocolStatus.describePumpState(0x0810))
    }

    @Test
    fun `unrecovered bits are shown by value and zero is none`() {
        assertEquals("0x1234 (bit 0x0004, prime done, self-test passed, bit 0x0200, bit 0x1000)", ProtocolStatus.describePumpState(0x1234))
        assertEquals("0x0000 (none)", ProtocolStatus.describePumpState(0))
    }

    /**
     * Status byte 76 and the pump-log bolus records carry `BolusCategory`.
     * 5 = manualBolus (every 0x8400 bolus), 1 = oneButtonBolus.
     */
    @Test
    fun `byte 76 is BolusCategory - 5 manualBolus, 1 oneButtonBolus`() {
        assertEquals("manualBolus", ProtocolStatus.bolusCategoryName(5))
        assertEquals("oneButtonBolus", ProtocolStatus.bolusCategoryName(1))
        assertEquals("unknown", ProtocolStatus.bolusCategoryName(0))
        assertEquals("category(9)", ProtocolStatus.bolusCategoryName(9))
        assertEquals(6, ProtocolStatus.BOLUS_CATEGORY.size)
    }

    @Test
    fun `pump-log bolus records name their category`() {
        fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        // Occlusion on the bench: 0x005A delivered 0 of 6.00 U, bolus id 32, category 5.
        assertEquals(
            "Bolus 32 stopped: 0.00 of 6.00 U, manual, after 51 s",
            EventTypes.summary(0x005A, hex("0000580220000500330000000000" + "0000")),
        )
        // Completed bolus id 31: 6.00 of 6.00 U, category 5.
        assertEquals(
            "Bolus 31 completed: 6.00 U, manual, in 237 s",
            EventTypes.summary(0x005B, hex("580258021F000500ED000000000000" + "00")),
        )
        // Start record: requested 1.00 U, id 5, mealID 0, carbs 0, category 1 (pump-button bolus).
        assertEquals(
            "Bolus 5 started: 1.00 U, pump button",
            EventTypes.summary(0x0059, hex("6400" + "0500" + "00000000" + "0000" + "01")),
        )
    }

    @Test
    fun `status bytes 90 and 91 decode as alarmResetSupported and notificationAudioBitField`() {
        val p = ByteArray(96)
        assertEquals(false, ProtocolStatus.alarmResetSupported(p))
        assertEquals(0, ProtocolStatus.notificationAudioBitField(p))
        // baseDetached sounding: byte 90 = 1, byte 91 = 4.
        p[90] = 1
        p[91] = 4
        assertEquals(true, ProtocolStatus.alarmResetSupported(p))
        assertEquals(4, ProtocolStatus.notificationAudioBitField(p))
        // A payload too short to carry them.
        assertNull(ProtocolStatus.alarmResetSupported(ByteArray(90)))
        assertNull(ProtocolStatus.notificationAudioBitField(ByteArray(91)))
    }
}
