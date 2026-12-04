package io.github.infusionset.twiistoff.ble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class ScannedDeviceTest {
    private fun dev(name: String?, mfg: ByteArray? = null) =
        ScannedDevice("AA:BB:CC:DD:EE:FF", name, -60, emptyList(), 0L, mfg)

    @Test fun serialShapedNameIsCandidate() {
        val d = dev("00000000M")
        assertTrue(d.isTwiistSerial)
        assertTrue(d.isPumpCandidate)
    }

    @Test fun mfgDataAloneIsCandidate() {
        val d = dev("whatever", byteArrayOf(0x00, 0x0d, 0x01, 0x05, 0x00, 0x00))
        assertFalse(d.isTwiistSerial)
        assertTrue(d.hasTwiistMfg)
        assertTrue(d.isPumpCandidate)
    }

    @Test fun ordinaryDevicesAreNot() {
        assertFalse(dev("Galaxy Buds").isPumpCandidate)
        assertFalse(dev(null).isPumpCandidate)
        assertFalse(dev("12345").isTwiistSerial)
    }

    @Test fun knownUuidsStandOut() {
        assertTrue(WellKnownUuids.isHighlighted(WellKnownUuids.TWIIST_SERVICE))
        assertTrue(WellKnownUuids.isHighlighted(UUID.fromString("e5332027-977c-11e5-a837-0800200c9a66")))
        assertTrue(WellKnownUuids.isHighlighted(WellKnownUuids.DFU_BUTTONLESS_BONDED))
        assertEquals(9, WellKnownUuids.TWIIST_CHARACTERISTICS.size)
        assertFalse(WellKnownUuids.isHighlighted(UUID.randomUUID()))
    }
}
