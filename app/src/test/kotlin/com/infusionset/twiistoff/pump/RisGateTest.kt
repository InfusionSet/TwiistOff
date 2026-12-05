package com.infusionset.twiistoff.pump

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pins the firmware gate table, the `e5332001` version block, the unsupported opcodes and the re-key rule. */
class RisGateTest {

    @Test
    fun `e5332001 decodes to messages and events versions and the operating mode`() {
        // 13.76 / 14.32 / mode 1 (full application)
        val v = RisGate.decode(byteArrayOf(0x0d, 0, 0x4c, 0, 0x0e, 0, 0x20, 0, 0x01, 0))!!
        assertEquals(13_076, v.messages)
        assertEquals(14_032, v.events)
        assertTrue(v.fullApplication)
        assertEquals("13.76", RisGate.format(v.messages))
        // 13.53 / 14.9 / mode 0 (bootloader)
        val boot = RisGate.decode(byteArrayOf(0x0d, 0, 0x35, 0, 0x0e, 0, 0x09, 0, 0, 0))!!
        assertEquals(13_053, boot.messages)
        assertFalse(boot.fullApplication)
        assertNull(RisGate.decode(ByteArray(9)))
    }

    @Test
    fun `gated commands need their minimum version and unknown versions are not gated`() {
        assertTrue(RisGate.supported(0x8805, 13_076))
        assertTrue(RisGate.supported(0x8805, 13_054))
        assertFalse(RisGate.supported(0x8805, 13_053)) // battery change is refused, nothing sent in its place
        assertFalse(RisGate.supported(0x8017, 13_067))
        assertFalse(RisGate.supported(0x801F, 13_070))
        assertTrue(RisGate.supported(0x8019, 1)) // not in the table
        assertTrue(RisGate.supported(0x8016, null))
        assertEquals("unknown", RisGate.format(null))
    }

    @Test
    fun `only RIS messages 13_76 and events 14_32 count as tested firmware`() {
        assertEquals(true, RisGate.tested(13_076, 14_032))
        assertEquals(true, RisGate.tested(13_076, null))
        assertNull(RisGate.tested(null, null))
        assertEquals(false, RisGate.tested(13_053, 14_009))
        assertEquals(false, RisGate.tested(13_077, 14_032)) // newer is untested too
        assertEquals(false, RisGate.tested(13_076, 14_033))
        assertNull(RisGate.firmwareWarning(13_076, 14_032))
        assertNull(RisGate.firmwareWarning(null, null)) // not read yet: no warning
        assertEquals(
            "untested pump firmware 13.53 / 14.09 (tested: 13.76 / 14.32)",
            RisGate.firmwareWarning(13_053, 14_009),
        )
        assertEquals("untested pump firmware 13.80 (tested: 13.76 / 14.32)", RisGate.firmwareWarning(13_080, null))
    }

    @Test
    fun `a gated command is not sent and says it is not tested on that firmware`() {
        assertNull(RisGate.notSentReason(0x8805, 13_076))
        assertNull(RisGate.notSentReason(0x8805, null))
        assertEquals(
            "0x8017 is not tested on pump firmware 13.50; TwiistOff sends it only on 13.68 or later",
            RisGate.notSentReason(0x8017, 13_050),
        )
    }

    @Test
    fun `battery change below 13_54 is refused and nothing is sent in its place`() {
        assertNull(SetupRunner.batteryChangeRefusal(13_076))
        assertNull(SetupRunner.batteryChangeRefusal(13_054))
        assertNull(SetupRunner.batteryChangeRefusal(null))
        val refusal = SetupRunner.batteryChangeRefusal(13_053)!!
        assertTrue(refusal, refusal.contains("not tested on pump firmware 13.53"))
        assertTrue(refusal, refusal.contains("nothing in its place"))
        assertFalse(refusal, refusal.contains("8804"))
    }

    @Test
    fun `acknowledge notification audio opcodes are never sent`() {
        assertEquals(setOf(0x0E00, 0x0E01, 0x0E02), RisGate.UNSUPPORTED)
        assertFalse(0x0700 in RisGate.UNSUPPORTED)
    }

    private val material = "00112233445566778899AABBCCDDEEFF01000000"

    @Test
    fun `an e5332023 notification with new material while armed is a re-key`() {
        assertTrue(RekeyRule.isRekey(armed = true, arming = false, msSinceArm = 60_000, armedMaterialHex = material, notifiedHex = "FF".repeat(16) + "01000000", pathAlreadyHeld = false))
    }

    @Test
    fun `our own arm, an echo of the same material, or an already held path are not a re-key`() {
        val other = "FF".repeat(16) + "01000000"
        assertFalse(RekeyRule.isRekey(true, arming = true, msSinceArm = 60_000, armedMaterialHex = material, notifiedHex = other, pathAlreadyHeld = false))
        assertFalse(RekeyRule.isRekey(true, false, msSinceArm = 500, armedMaterialHex = material, notifiedHex = other, pathAlreadyHeld = false))
        assertFalse(RekeyRule.isRekey(true, false, 60_000, material, material.lowercase(), false))
        assertFalse(RekeyRule.isRekey(true, false, 60_000, material, other, pathAlreadyHeld = true))
        assertFalse(RekeyRule.isRekey(armed = false, arming = false, msSinceArm = 60_000, armedMaterialHex = material, notifiedHex = other, pathAlreadyHeld = false))
        assertFalse(RekeyRule.isRekey(true, false, 60_000, material, "0011", false)) // too short
    }
}
