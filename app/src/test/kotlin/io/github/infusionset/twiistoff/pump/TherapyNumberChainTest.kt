package io.github.infusionset.twiistoff.pump

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins where the next therapy number comes from: the reply to a therapy-prefixed command (bytes 2..3),
 * a NACK (bytes 4..5), or status (bytes 12..13, decoded elsewhere). A Simple command's reply must never
 * move the chain: a read-only `getLogRecord` right after arm used to set the token from its size/log-file
 * bytes, and the next therapy command was refused with NACK 0x13F4.
 */
class TherapyNumberChainTest {

    private fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private fun session(token: Int) = SessionMaterial().apply { chainToken = token }

    @Test
    fun `getLogRecord reply leaves the token alone`() {
        val s = session(0x6A7A)
        // getLogRecord 0x0502 -> 0x0582: bytes 2..3 are record data, not a therapy number.
        s.onReply(therapyPrefixed = false, replyOpcode = 0x0582, payload = hex("0000" + "2a00" + "01000000" + "0c00"))
        assertEquals(0x6A7A, s.chainToken)
        assertFalse(s.chainStarted)
        assertNull(TherapyNumberChain.nextFromReply(false, 0x0582, hex("00002a0001000000")))
    }

    @Test
    fun `other Simple replies leave the token alone`() {
        val s = session(0x1234)
        s.onReply(therapyPrefixed = false, replyOpcode = 0x0390, payload = hex("aabbccddeeff")) // getPumpIdentification
        s.onReply(therapyPrefixed = false, replyOpcode = 0x808F, payload = hex("01")) // verifyTherapySettings
        assertEquals(0x1234, s.chainToken)
    }

    @Test
    fun `therapy reply sets the token from bytes 2-3`() {
        val s = session(0x63A4)
        // setAudioSettings 0x8016 (63a4 0003) -> 0x8096 payload 63a4 7611 (live chain, command-protocol §4).
        s.onReply(therapyPrefixed = true, replyOpcode = 0x8096, payload = hex("63a47611"))
        assertEquals(0x1176, s.chainToken)
        assertTrue(s.chainStarted)
    }

    @Test
    fun `therapy reply with an extra field still takes bytes 2-3, not the tail`() {
        val s = session(0x7A6A)
        // Bolus calculator: echo | next | bolusID. The tail (0x000C) is the bolus id.
        s.onReply(therapyPrefixed = true, replyOpcode = 0x8480, payload = hex("7a6a" + "e529" + "0c00"))
        assertEquals(0x29E5, s.chainToken)
    }

    @Test
    fun `short therapy reply carries no number`() {
        val s = session(0x5C61)
        s.onReply(therapyPrefixed = true, replyOpcode = 0x8096, payload = hex("5c61"))
        assertEquals(0x5C61, s.chainToken)
    }

    @Test
    fun `NACK sets the token from bytes 4-5, never the NACK code at 2-3`() {
        val s = session(0xD36F)
        // NACK of fill: command 0x8901, code 0x13F4, nextValidTherapyNumber 0x8787.
        s.onReply(therapyPrefixed = true, replyOpcode = 0xFF80, payload = hex("0189" + "f413" + "8787"))
        assertEquals(0x8787, s.chainToken)
        assertTrue(s.chainStarted)
    }

    @Test
    fun `NACK of a Simple command also carries the next number`() {
        val s = session(0x7565)
        s.onReply(therapyPrefixed = false, replyOpcode = 0xFF80, payload = hex("0205" + "ee13" + "3682"))
        assertEquals(0x8236, s.chainToken)
    }

    @Test
    fun `short NACK leaves the token alone`() {
        val s = session(0x7565)
        s.onReply(therapyPrefixed = true, replyOpcode = 0xFF80, payload = hex("0189f413"))
        assertEquals(0x7565, s.chainToken)
    }
}
