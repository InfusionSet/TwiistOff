package com.applehat.twiistoff.protocol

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
