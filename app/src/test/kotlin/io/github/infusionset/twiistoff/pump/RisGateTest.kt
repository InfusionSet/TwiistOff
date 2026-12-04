package io.github.infusionset.twiistoff.pump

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
        assertFalse(RisGate.supported(0x8805, 13_053)) // battery change falls back to cassetteChange
        assertFalse(RisGate.supported(0x8017, 13_067))
        assertFalse(RisGate.supported(0x801F, 13_070))
        assertTrue(RisGate.supported(0x8019, 1)) // not in the table
        assertTrue(RisGate.supported(0x8016, null))
        assertEquals("unknown", RisGate.format(null))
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
