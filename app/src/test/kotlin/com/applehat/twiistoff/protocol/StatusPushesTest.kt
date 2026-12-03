package com.applehat.twiistoff.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/**
 * Pins the loopStatus / cgmStatus decoders against real payloads observed 2026-11-25…28. These
 * frames carry no secrets: they are decrypted pump telemetry.
 */
class StatusPushesTest {

    private fun hex(s: String): ByteArray = ByteArray(s.length / 2) { i -> s.substring(i * 2, i * 2 + 2).toInt(16).toByte() }

    @Test
    fun `loopStatus - the common loop-off push decodes as idle with no completion time`() {
        // 2026-11-28 00:04:42 -06:00, (0x8705 #73): payload of a 47-byte frame.
        val p = hex("000100000000000000000000000000000000000000000000000000")
        assertEquals(27, p.size)
        val l = StatusPushes.decodeLoopStatus(p)
        assertTrue(l.expectedLength)
        assertEquals(0, l.ringColor)
        assertEquals(1, l.ringGrayReason)
        assertEquals(0, l.calculationStage)
        assertEquals(0, l.loopError)
        assertEquals(0L, l.lastLoopCompletePumpSeconds)
        assertNull(l.lastLoopCompleteUnixSeconds)
        assertTrue(l.looksIdle)
    }

    @Test
    fun `loopStatus - lastLoopCompleteTime at bytes 22-25 matches the push wall clock`() {
        // 2026-11-25 15:59:54.378 -06:00 push; bytes 22..25 = D9 D7 8D 23.
        val p = hex("01040014000000000000000000000000000000000000d9d78d2300")
        val l = StatusPushes.decodeLoopStatus(p)
        assertEquals(1, l.ringColor)
        assertEquals(4, l.ringGrayReason)
        assertEquals(0x14, l.loopError)
        assertEquals(0x238DD7D9L, l.lastLoopCompletePumpSeconds)
        val logged = Instant.parse("2026-11-25T21:59:54Z").epochSecond
        // Within a few seconds of the time the push was received.
        assertTrue(kotlin.math.abs(l.lastLoopCompleteUnixSeconds!! - logged) <= 5)
        assertEquals(0, l.notificationAudioBits)
        assertFalse(l.looksIdle)
    }

    @Test
    fun `loopStatus - short payload decodes what it can and flags the length`() {
        val l = StatusPushes.decodeLoopStatus(hex("0001"))
        assertFalse(l.expectedLength)
        assertEquals(0, l.ringColor)
        assertEquals(1, l.ringGrayReason)
        assertNull(l.calculationStage)
        assertNull(l.lastLoopCompletePumpSeconds)
        assertNull(l.middleHex)
    }

    @Test
    fun `cgmStatus - both corpus idle patterns are recognised as no-CGM idle`() {
        val withState = ByteArray(102).also { it[19] = 0x04; for (i in 20..23) it[i] = 0xFF.toByte() }
        val without = ByteArray(102).also { for (i in 20..23) it[i] = 0xFF.toByte() }
        assertTrue(StatusPushes.decodeCgmStatus(withState).matchesNoCgmIdlePattern)
        assertTrue(StatusPushes.decodeCgmStatus(without).matchesNoCgmIdlePattern)
        assertTrue(StatusPushes.decodeCgmStatus(withState).expectedLength)
    }

    @Test
    fun `cgmStatus - any other content is flagged, not interpreted`() {
        val glucose = ByteArray(102).also { for (i in 20..23) it[i] = 0xFF.toByte(); it[5] = 0x10 }
        val c = StatusPushes.decodeCgmStatus(glucose)
        assertFalse(c.matchesNoCgmIdlePattern)
        assertEquals(102, c.length)
        assertFalse(StatusPushes.decodeCgmStatus(ByteArray(10)).matchesNoCgmIdlePattern)
    }
}
