package io.github.infusionset.twiistoff.protocol

import io.github.infusionset.twiistoff.pump.PumpLink
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the temp-basal wire encoding and the status decode to the values **measured live** on
 * the bench pump (S/N <pump-serial>, saline, off-body).
 *
 * The accepted command layout is:
 *   0x8102 temporaryOverrideBasal  Therapy : token(2) || rate_UE2PerHour(2 LE) || duration_minutes(2 LE)
 *   0x8101 temporaryModifyBasal    Therapy : token(2) || percent(2 LE)         || duration_minutes(2 LE)
 *   0x8104 stopTempBasal           Therapy : token(2)
 *
 * Measured pump limits: rate 0 or 0.10-22.00 U/h, duration 30-1440 min; a second set while one is
 * running NACKs 0x13ED, so cancel first. See docs/driver/delivery.md §"Temporary basal".
 */
class TempBasalPayloadTest {

    @Test
    fun overrideValueMatchesTheLiveAcceptedPayloads() {
        // Sent live and accepted (0x8182), and the next pumpStatus showed the rate/duration below.
        assertArrayEquals(bytes("32001E00"), TempBasalPayload.overrideValue(50, 30))   // 0.50 U/h, 30 min
        assertArrayEquals(bytes("64001E00"), TempBasalPayload.overrideValue(100, 30))  // 1.00 U/h, 30 min
        assertArrayEquals(bytes("6400A005"), TempBasalPayload.overrideValue(100, 1440)) // 24 h
        // Exactly 0 is accepted by the pump as a special zero-rate command (measured 0x8182).
        assertArrayEquals(bytes("00001E00"), TempBasalPayload.overrideValue(0, 30))
        // Largest measured-good rate.
        assertArrayEquals(bytes("98081E00"), TempBasalPayload.overrideValue(2200, 30))
    }

    @Test
    fun overrideValueRejectsTheMeasuredPumpLimits() {
        // Rates 1..9 were refused live with NACK 0x13EE (debug2 = rate, debug3 = 2200).
        for (rate in 1..9) {
            assertThrows(IllegalArgumentException::class.java) {
                TempBasalPayload.overrideValue(rate, 30)
            }
        }
        // 2201 was refused; 2200 accepted.
        assertThrows(IllegalArgumentException::class.java) { TempBasalPayload.overrideValue(2201, 30) }
        // Duration 29 and 1441 were refused; 30 and 1440 accepted.
        assertThrows(IllegalArgumentException::class.java) { TempBasalPayload.overrideValue(50, 29) }
        assertThrows(IllegalArgumentException::class.java) { TempBasalPayload.overrideValue(50, 1441) }
        assertThrows(IllegalArgumentException::class.java) { TempBasalPayload.overrideValue(-1, 30) }
    }

    @Test
    fun modifyValueMatchesTheLiveAcceptedAndCapturedPayloads() {
        // 50 % / 30 min was sent live and accepted (0x8181); status showed basalRate 100 of 200 and
        // modifier 50. 120 % / 60 min is an observed 2026-11-26 frame shape.
        assertArrayEquals(bytes("32001E00"), TempBasalPayload.modifyValue(50, 30))
        assertArrayEquals(bytes("78003C00"), TempBasalPayload.modifyValue(120, 60))
        assertArrayEquals(bytes("00001E00"), TempBasalPayload.modifyValue(0, 30)) // 0 % = zero temp, accepted
        assertArrayEquals(bytes("C8001E00"), TempBasalPayload.modifyValue(200, 30))
        assertThrows(IllegalArgumentException::class.java) { TempBasalPayload.modifyValue(201, 30) }
        assertThrows(IllegalArgumentException::class.java) { TempBasalPayload.modifyValue(50, 10) }
    }

    /**
     * Decode of a real `pumpStatus` captured at 20:40:19 while a 50 % / 30 min temp basal (0x8101) was
     * running on a 2.00 U/h basal pattern. Live observation: basalRate 100 (1.00 U/h), requested 30,
     * remaining 30, modifier 50, net rate -100 (0.01 U/h), net percent -50.
     */
    @Test
    fun decodesACapturedPercentTempBasalStatus() {
        val p = bytes(
            "7B000000000000000EB19423C3446364241900006318E06E20000C0000002000229600" +
                "00F91826005ECE640001011E001E003200000000000000000000000000000000009CFF0A00" +
                "72889423050000006802000098FEFF1F0000000002A89423",
        )
        assertEquals(96, p.size)
        val s = TempBasalStatus.decode(p)
        assertEquals(100, s?.basalRateUe2)
        assertEquals(30, s?.requestedMinutes)
        assertEquals(30, s?.remainingMinutes)
        assertEquals(50, s?.modifierPercent)
        assertEquals(-50, s?.netBasalRatePercent)
        assertEquals(-100, s?.netBasalRateUe2PerHour)
        assertTrue(s?.active == true)
        assertFalse(s?.absoluteOverride == true)  // percent form -> modifier 50, not an absolute override
    }

    /** Same block for an absolute 0x8102 override: the modifier byte is 0 (live: 0.50 U/h on 2.00). */
    @Test
    fun decodesAnAbsoluteOverrideStatus() {
        val p = ByteArray(96)
        putU16(p, 42, 50)     // delivered 0.50 U/h
        putU16(p, 46, 30)     // requested 30 min
        putU16(p, 48, 30)     // remaining 30 min
        putU16(p, 50, 0)      // absolute override -> no percent modifier
        p[41] = 0xB5.toByte() // -75 net percent (live value)
        putU16(p, 68, 0xFF6A) // -150 = temp 0.50 - programmed 2.00 U/h
        val s = TempBasalStatus.decode(p)
        assertEquals(50, s?.basalRateUe2)
        assertEquals(0, s?.modifierPercent)
        assertEquals(-75, s?.netBasalRatePercent)
        assertEquals(-150, s?.netBasalRateUe2PerHour)
        assertTrue(s?.active == true)
        assertTrue(s?.absoluteOverride == true)
    }

    @Test
    fun decodeNeedsTheFullTempBasalBlock() {
        assertNull(TempBasalStatus.decode(ByteArray(69)))
        assertTrue(TempBasalStatus.decode(ByteArray(70)) != null)
    }

    /**
     * `TempBasalCommand.confirmed` is what the REST/UI layer reports as "the pump shows the requested
     * temp basal" — pin the exact conditions so a refactor cannot make an ack look like delivery.
     */
    @Test
    fun confirmedRequiresAFreshStatusMatchingTheRequest() {
        val observed = TempBasalStatus(
            basalRateUe2 = 50,
            requestedMinutes = 30,
            remainingMinutes = 30,
            modifierPercent = 0,
            netBasalRatePercent = -75,
            netBasalRateUe2PerHour = -150,
        )
        val set = PumpLink.TempBasalCommand(
            sentOpcode = TempBasalPayload.OPCODE_TEMP_OVERRIDE,
            responseOpcode = TempBasalPayload.RESPONSE_TEMP_OVERRIDE,
            responsePayloadHex = "AABBCCDD",
            payloadSentHex = "AABB32001E00",
            rateUe2PerHour = 50,
            durationMinutes = 30,
            observed = observed,
            observedInNextStatus = true,
        )
        assertTrue(set.confirmed)
        assertFalse(set.copy(observedInNextStatus = false).confirmed)
        assertFalse(set.copy(rateUe2PerHour = 100).confirmed)   // status shows a different rate
        assertFalse(set.copy(durationMinutes = 60).confirmed)    // status shows a different duration

        val stop = PumpLink.TempBasalCommand(
            sentOpcode = TempBasalPayload.OPCODE_STOP_TEMP,
            responseOpcode = TempBasalPayload.RESPONSE_STOP_TEMP,
            responsePayloadHex = "AABBCCDD",
            payloadSentHex = "AABB",
            observed = observed.copy(requestedMinutes = 0, remainingMinutes = 0, modifierPercent = 0),
            observedInNextStatus = true,
        )
        assertTrue(stop.confirmed)
    }

    private fun putU16(p: ByteArray, off: Int, v: Int) {
        p[off] = (v and 0xFF).toByte()
        p[off + 1] = ((v shr 8) and 0xFF).toByte()
    }

    private fun bytes(hex: String): ByteArray =
        ByteArray(hex.length / 2) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
}
