package io.github.infusionset.twiistoff.protocol

import org.junit.Assert.assertEquals
import org.junit.Test

/** Pins the calculator bolus payloads with a BG and with carbs (layouts the pump accepted on the bench, 2026-12-03). */
class BolusPayloadTest {

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    /** 2026-12-03 00:00:00 UTC as unix ms, and its 2008-epoch seconds 0x2397A580 little-endian. */
    private val now = (1199145600L + 0x2397A580L) * 1000L

    @Test
    fun `correction calculator carries the BG at bytes 0-1 and the amount at 4-5`() {
        val p = BolusPayload.buildUe2(10, now, bgE2 = 12000)
        assertEquals(17, p.size)
        assertEquals("e02e" + "0000" + "0a00" + "2500" + "2823" + "2823" + "80a59723" + "00", hex(p))
        assertEquals("0000", hex(BolusPayload.buildUe2(10, now).copyOfRange(0, 2))) // no BG by default
    }

    @Test
    fun `units round half-up to the hundredth, never truncate`() {
        assertEquals(115, BolusPayload.unitsToUe2("1.15")) // 1.15 * 100.0 is 114.999...
        assertEquals(37, BolusPayload.unitsToUe2("0.37"))
        assertEquals(29, BolusPayload.unitsToUe2("0.29"))
        assertEquals(13, BolusPayload.unitsToUe2("0.125"))
        assertEquals(12, BolusPayload.unitsToUe2("0.124"))
        assertEquals(500, BolusPayload.unitsToUe2(" 5 "))
        assertEquals(null, BolusPayload.unitsToUe2("abc"))
        assertEquals(null, BolusPayload.unitsToUe2("-1"))
        assertEquals(null, BolusPayload.unitsToUe2("655.36"))
        assertEquals("7300", hex(BolusPayload.build("1.15", now).copyOfRange(4, 6)))
    }

    @Test
    fun `smallest bolus is 0_05 U and steps of 0_01 U above it are allowed`() {
        assertEquals(5, BolusPayload.MIN_BOLUS_UE2)
        assertEquals("Amount must be greater than 0", BolusPayload.amountProblem(0, 600))
        for (ue2 in 1..4) assertEquals("Below the pump's smallest bolus (0.05 U)", BolusPayload.amountProblem(ue2, 600))
        assertEquals(null, BolusPayload.amountProblem(5, 600))
        assertEquals(null, BolusPayload.amountProblem(7, 600))
        assertEquals(null, BolusPayload.amountProblem(600, 600))
        assertEquals("Above the max bolus (6.00 U)", BolusPayload.amountProblem(601, 600))
    }

    @Test
    fun `meal calculator is 23 bytes with whole-gram carbs and the amount at 6-7`() {
        val p = BolusPayload.buildMealUe2(10, 12000, 10, now)
        assertEquals(23, p.size)
        assertEquals(
            "e02e" + "0a00" + "0000" + "0a00" + "0000" + "0000" + "0000" + "2823" + "2823" + "80a59723" + "00",
            hex(p),
        )
        assertEquals(0x8401, BolusPayload.MEAL_OPCODE)
    }
}
