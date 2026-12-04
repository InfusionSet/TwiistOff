package io.github.infusionset.twiistoff.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Pins the `setTime` (0x800B) encoding: a **Therapy** payload whose 6-byte value is
 * `u32 LE seconds since 2008-01-01 UTC || i16 LE timezone offset minutes` (8-byte frame payload
 * once the therapy number is prepended).
 *
 * Proven against observed frames; the earlier 4-byte time-only helper is refused by the
 * pump with NACK 0x1403 invalid message length (measured live on the bench). A wrong epoch/byte
 * order/offset silently skews the pump clock.
 */
class SetTimePayloadTest {

    /** Observed value for 2026-11-28 20:28:01 local (-06:00): UTC 0x23920B32, offset -360. */
    private val captured = byteArrayOf(0x32, 0x0B, 0x92.toByte(), 0x23, 0x98.toByte(), 0xFE.toByte())

    @Test
    fun opcodeEpochAndValueSizeArePinned() {
        assertEquals(0x800B, SetTimePayload.OPCODE)
        // 2008-01-01T00:00:00Z as Unix seconds (38 years, 9 leap days).
        assertEquals(1_199_145_600L, SetTimePayload.EPOCH_2008_SECONDS)
        assertEquals(6, SetTimePayload.VALUE_BYTES)
        // The pump epoch itself maps to 0.
        assertEquals(0L, SetTimePayload.hostMillisToPumpSeconds(SetTimePayload.EPOCH_2008_SECONDS * 1000L))
    }

    @Test
    fun knownValueDecodesToUtcPlusSignedOffset() {
        assertEquals(0x23920B32L, SetTimePayload.decode(captured))
        assertEquals(-360, SetTimePayload.decodeOffsetMinutes(captured))
        assertEquals("2026-11-29T02:28:02Z", SetTimePayload.utcIso(0x23920B32L))
        // Round-trips byte-for-byte, so a capture can be compared directly.
        assertArrayEquals(captured, SetTimePayload.buildValue(0x23920B32L, -360))
    }

    @Test
    fun timeIsLittleEndianAndOffsetIsSignedLittleEndian() {
        // 12345 = 0x00003039 -> wire 39 30 00 00; -360 = 0xFE98 -> wire 98 FE.
        assertArrayEquals(
            byteArrayOf(0x39, 0x30, 0x00, 0x00, 0x98.toByte(), 0xFE.toByte()),
            SetTimePayload.buildValue(12345L, -360),
        )
        // +60 = 0x003C -> wire 3C 00 (a signed i16, interpreted from its two's complement).
        assertEquals(60, SetTimePayload.decodeOffsetMinutes(SetTimePayload.buildValue(0L, 60)))
        assertEquals(-60, SetTimePayload.decodeOffsetMinutes(SetTimePayload.buildValue(0L, -60)))
    }

    @Test
    fun knownMomentEncodesToPinnedValueBytes() {
        // 2026-11-30T00:00:00Z = Unix 1_795_996_800 = pump epoch + 596_851_200 (0x23933A00).
        val value = SetTimePayload.build(nowMs = 1_795_996_800_000L, timeZoneOffsetMinutes = -360)
        assertEquals(6, value.size)
        assertEquals("003A932398FE", value.joinToString("") { "%02X".format(it) })
        assertEquals(596_851_200L, SetTimePayload.decode(value))
    }

    @Test
    fun buildUsesTheHostZoneOffsetByDefault() {
        val now = 1_795_996_800_000L
        val value = SetTimePayload.build(now)
        assertEquals(SetTimePayload.hostMillisToPumpSeconds(now), SetTimePayload.decode(value))
        assertEquals(SetTimePayload.hostOffsetMinutes(now), SetTimePayload.decodeOffsetMinutes(value))
    }

    @Test
    fun shortValuesAreRejected() {
        assertNull(SetTimePayload.decode(ByteArray(3)))
        assertNull(SetTimePayload.decodeOffsetMinutes(ByteArray(5)))
        assertEquals(0L, SetTimePayload.decode(byteArrayOf(0, 0, 0, 0)))
    }

    @Test
    fun pumpStatusClockAndOffsetAreReadFromTheRightOffsets() {
        val status = ByteArray(96)
        // pumpStatus bytes 8-11 = currentTimeDate_UTC (u32 LE)
        status[8] = 0x00
        status[9] = 0x3A
        status[10] = 0x93.toByte()
        status[11] = 0x23
        // pumpStatus bytes 84-85 = timeOffset_minutes (i16 LE): -360 = 0xFE98 -> 98 FE.
        status[84] = 0x98.toByte()
        status[85] = 0xFE.toByte()
        assertEquals(596_851_200L, SetTimePayload.fromPumpStatus(status))
        assertEquals(-360, SetTimePayload.offsetFromPumpStatus(status))
        assertNull(SetTimePayload.fromPumpStatus(ByteArray(11)))
        assertNull(SetTimePayload.offsetFromPumpStatus(ByteArray(85)))
    }

    @Test
    fun utcIsoIsUtc() {
        assertEquals("2026-11-30T00:00:00Z", SetTimePayload.utcIso(596_851_200L))
        assertEquals("2008-01-01T00:00:00Z", SetTimePayload.utcIso(0L))
    }
}
