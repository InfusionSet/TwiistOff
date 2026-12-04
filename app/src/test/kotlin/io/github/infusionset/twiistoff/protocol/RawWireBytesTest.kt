package io.github.infusionset.twiistoff.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the pre-sealed wire frame input rules for `POST /pump/raw-wire` / the Dev transport panel.
 * The bytes are NOT re-sealed by the app, so parsing must reject anything ambiguous (odd nibbles,
 * an oversized paste) rather than writing something the operator did not intend.
 */
class RawWireBytesTest {

    @Test
    fun commandCharacteristicAndCapArePinned() {
        assertEquals("e5332018", RawWireBytes.COMMAND_CHARACTERISTIC)
        assertEquals(255, RawWireBytes.MAX_BYTES)
    }

    @Test
    fun parsesScriptStyleHex() {
        assertEquals(
            listOf(0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00),
            RawWireBytes.parse("0100000000000000")!!.map { it.toInt() and 0xFF },
        )
        assertEquals(
            listOf(0xDE, 0xAD, 0xBE, 0xEF),
            RawWireBytes.parse("DE AD BE EF")!!.map { it.toInt() and 0xFF },
        )
        assertEquals(
            listOf(0xAB, 0xCD),
            RawWireBytes.parse("0xabcd")!!.map { it.toInt() and 0xFF },
        )
    }

    @Test
    fun rejectsAmbiguousHex() {
        assertNull(RawWireBytes.parse("ABC"))
        assertNull(RawWireBytes.parse("not-hex"))
        assertNull(RawWireBytes.parse(""))
        assertNotNull(RawWireBytes.rejectReason(RawWireBytes.parse("ABC")))
    }

    @Test
    fun sizeLimitAcceptsUpTo255BytesAndRejectsMore() {
        assertNull(RawWireBytes.rejectReason(ByteArray(RawWireBytes.MAX_BYTES)))
        val tooBig = RawWireBytes.rejectReason(ByteArray(RawWireBytes.MAX_BYTES + 1))
        assertNotNull(tooBig)
        assertTrue(tooBig!!.contains("256"))
        assertTrue(tooBig.contains("255"))
    }

    @Test
    fun emptyAndNullAreRejectedWithReasons() {
        assertNotNull(RawWireBytes.rejectReason(null))
        val empty = RawWireBytes.rejectReason(ByteArray(0))
        assertNotNull(empty)
        assertTrue(empty!!.contains("empty"))
    }

    @Test
    fun a255BytePasteParsesTo255Bytes() {
        val hex = "AB".repeat(RawWireBytes.MAX_BYTES)
        assertEquals(RawWireBytes.MAX_BYTES, RawWireBytes.parse(hex)!!.size)
    }
}
