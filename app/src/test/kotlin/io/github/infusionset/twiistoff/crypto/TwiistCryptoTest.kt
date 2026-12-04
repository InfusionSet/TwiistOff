package io.github.infusionset.twiistoff.crypto

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Self-contained crypto tests. No real pump key material appears here.
 *
 * The LTSS, session salt and RIS salt below are **synthetic** constants, chosen only to exercise the
 * code. The key schedule and the AES-CCM channel are checked by *round-tripping* - derive the keys
 * deterministically, then seal -> open a frame the code itself built - rather than by pinning
 * hand-computed outputs. That keeps the tests meaningful with zero captured secrets: a synthetic
 * LTSS flows through the real derivation, and a frame sealed with the derived key must open back to
 * the same bytes with a valid auth tag and CRC.
 *
 * The HKDF `info` strings ("e15e86a87e870407d581", "f093dbc006c3aa0b3eac") and the frame layout are
 * protocol facts, documented on TwiistChannel; they are not secrets and stay.
 */
class TwiistCryptoTest {

    // Synthetic keying material - NOT any real pump's values.
    private val ltss = h("000102030405060708090a0b0c0d0e0f")
    private val sessionSalt = h("101112131415161718191a1b1c1d1e1f")
    private val risSalt = h("202122232425262728292a2b2c2d2e2f")

    private val appInfo = h("e15e86a87e870407d581")
    private val risInfo = h("f093dbc006c3aa0b3eac")

    private fun h(s: String): ByteArray {
        val out = ByteArray(s.length / 2)
        for (i in out.indices) out[i] = ((Character.digit(s[i * 2], 16) shl 4) or Character.digit(s[i * 2 + 1], 16)).toByte()
        return out
    }

    // ---- Key derivation (HKDF-SHA256) ----------------------------------------------------------

    @Test
    fun hkdfIsDeterministicAndRightLength() {
        val k1 = Hkdf.sha256(ltss, sessionSalt, appInfo, 16)
        val k2 = Hkdf.sha256(ltss, sessionSalt, appInfo, 16)
        assertEquals(16, k1.size)
        assertArrayEquals(k1, k2)
    }

    @Test
    fun appKeyAndRisKeyUseDifferentInputsAndDiffer() {
        val appKey = Hkdf.sha256(ltss, sessionSalt, appInfo, 16)
        val risKey = Hkdf.sha256(ltss, risSalt, risInfo, 16)
        assertEquals(16, appKey.size)
        assertEquals(16, risKey.size)
        assertFalse("appKey and risKey use distinct salt+info and must differ", appKey.contentEquals(risKey))
    }

    @Test
    fun derivationDependsOnTheLtss() {
        val a = Hkdf.sha256(ltss, sessionSalt, appInfo, 16)
        val other = Hkdf.sha256(h("0f0e0d0c0b0a09080706050403020100"), sessionSalt, appInfo, 16)
        assertFalse(a.contentEquals(other))
    }

    // ---- AES-CCM channel seal/open -------------------------------------------------------------

    @Test
    fun channelSealThenOpenRoundTrips() {
        val ch = io.github.infusionset.twiistoff.protocol.TwiistChannel(ltss, sessionSalt, risSalt, 12363)
        val frame = ch.buildFrame(12363, 0x0310)
        val wire = ch.seal(1L, frame)
        assertEquals(1L, ch.packetOf(wire))
        val opened = ch.open(wire)
        assertNotNull(opened)
        assertArrayEquals(frame, opened)
    }

    @Test
    fun ccmSealThenOpenRoundTripsWithExplicitKey() {
        val key = Hkdf.sha256(ltss, sessionSalt, appInfo, 16)
        val iv = h("0100000000000000")
        val frame = h("00112233445566778899aabbccddeeff")
        val sealed = AesCcm.seal(key, iv, iv, frame, 16)
        val opened = AesCcm.open(key, iv, iv, sealed, 16)
        assertNotNull(opened)
        assertArrayEquals(frame, opened)
    }

    @Test
    fun ccmRejectsTamperedTag() {
        val key = Hkdf.sha256(ltss, sessionSalt, appInfo, 16)
        val iv = h("0100000000000000")
        val sealed = AesCcm.seal(key, iv, iv, h("00112233445566778899aabbccddeeff"), 16)
        sealed[sealed.size - 1] = (sealed[sealed.size - 1].toInt() xor 1).toByte()
        assertNull(AesCcm.open(key, iv, iv, sealed, 16))
    }

    // ---- Frame codec (header + payload + auth + crc) -------------------------------------------

    @Test
    fun buildFrameIsDeterministic() {
        val ch = io.github.infusionset.twiistoff.protocol.TwiistChannel(ltss, sessionSalt, risSalt, 12363)
        assertArrayEquals(ch.buildFrame(12363, 0x0310), ch.buildFrame(12363, 0x0310))
    }

    @Test
    fun buildFrameParsesWithValidAuthAndCrc() {
        val ch = io.github.infusionset.twiistoff.protocol.TwiistChannel(ltss, sessionSalt, risSalt, 12363)
        val frame = ch.buildFrame(12363, 0x0310)
        val parsed = ch.parse(frame)
        assertNotNull(parsed)
        assertEquals(0x0310, parsed!!.opcode)
        assertEquals(12363L, parsed.seq)
        assertTrue("auth(8) HMAC tail must verify under risKey", parsed.authOk)
        assertTrue("CRC-16/MCRF4XX trailer must verify", parsed.crcOk)
    }

    // ---- Therapy-settings records (protocol facts, no secrets) ----------------------------------

    @Test
    fun therapyDigestMatchesCapturedDigest() {
        val digest = io.github.infusionset.twiistoff.pump.TherapySettings.digest(
            io.github.infusionset.twiistoff.pump.TherapySettings.Values(),
        )
        assertEquals(
            "7f2570d55d7c5d7c980858020000dc1e401f401fe02eb0360100000000010101581ba861581b5046",
            digest.joinToString("") { "%02x".format(it) },
        )
    }

    /**
     * The 42-byte record sent for verifyTherapySettings, pinned to the exact payload observed during a
     * set-change the pump accepted (pump answered 01 = match). See docs/driver/index.md.
     */
    @Test
    fun verifyRecordMatchesKnownPayload() {
        val record = io.github.infusionset.twiistoff.pump.TherapySettings.fullRecord(
            io.github.infusionset.twiistoff.pump.TherapySettings.Values(),
        )
        assertEquals(42, record.size)
        assertEquals(
            "b4be7f2570d55d7c5d7c980858020000dc1e401f401fe02eb0360100000000010101581ba861581b5046",
            record.joinToString("") { "%02x".format(it) },
        )
    }

    @Test
    fun patternBlockCarriesCrc() {
        // basal values c800 x48 -> trailer b4be
        val block = io.github.infusionset.twiistoff.pump.TherapySettings.patternBlock(ShortArray(48) { 200 })
        assertEquals(96 + 2, block.size)
        assertEquals("b4be", block.copyOfRange(96, 98).joinToString("") { "%02x".format(it) })
    }

    // ---- Delivery payloads: pinned by bench measurement ----------------------------------------

    @Test
    fun bolusPayloadPutsAmountAtBytes4And5LittleEndian() {
        // 0.37 U was delivered by the pump as 37 (0.01 U units); wire bytes must be 25 00.
        val p = io.github.infusionset.twiistoff.protocol.BolusPayload.buildUe2(37, nowMs = 0)
        assertEquals(17, p.size)
        assertEquals(0x25, p[4].toInt() and 0xFF)
        assertEquals(0x00, p[5].toInt() and 0xFF)
        val one = io.github.infusionset.twiistoff.protocol.BolusPayload.buildUe2(100, nowMs = 0)
        assertEquals(0x64, one[4].toInt() and 0xFF)
        assertEquals(0x00, one[5].toInt() and 0xFF)
    }

    @Test
    fun bolusCalculatorTimeIsCurrentNotACapturedConstant() {
        val now = 1_790_000_000_000L
        val p = io.github.infusionset.twiistoff.protocol.BolusPayload.buildUe2(100, nowMs = now)
        val secs = (now / 1000L) - io.github.infusionset.twiistoff.protocol.BolusPayload.EPOCH_2008_SECONDS
        val wire = (p[12].toLong() and 0xFF) or ((p[13].toLong() and 0xFF) shl 8) or
            ((p[14].toLong() and 0xFF) shl 16) or ((p[15].toLong() and 0xFF) shl 24)
        assertEquals(secs, wire)
    }

    @Test
    fun basalPatternValuesCrcMatchesCapturedDigest() {
        // 48 x 200 (2.00 U/h) must CRC to 0xBEB4, whose little-endian wire bytes are b4 be - the
        // basal CRC that appears as field 0 of the captured verify record.
        val body = ByteArray(96) { i -> if (i % 2 == 0) 200.toByte() else 0 }
        val crc = io.github.infusionset.twiistoff.pump.TherapySettings.crc16Mcrf4xx(body)
        assertEquals(0xBEB4, crc)
        assertEquals(0xB4, crc and 0xFF)
        assertEquals(0xBE, (crc shr 8) and 0xFF)
    }
}
