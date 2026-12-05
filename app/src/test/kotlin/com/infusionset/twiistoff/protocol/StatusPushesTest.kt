package com.infusionset.twiistoff.protocol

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

    @Test
    fun `all three pushes are answered by default, nothing else`() {
        assertTrue(StatusPushes.shouldAnswer(0x0200))
        assertTrue(StatusPushes.shouldAnswer(StatusPushes.LOOP_STATUS_OPCODE))
        assertTrue(StatusPushes.shouldAnswer(StatusPushes.CGM_STATUS_OPCODE))
        assertFalse(StatusPushes.shouldAnswer(0x0582))
        assertFalse(StatusPushes.shouldAnswer(0xFF80))
    }

    @Test
    fun `the answer list narrows the set and refuses anything that is not a push`() {
        assertEquals(StatusPushes.PUSH_OPCODES, StatusPushes.answerSet(null))
        assertEquals(StatusPushes.PUSH_OPCODES, StatusPushes.answerSet(""))
        assertEquals(StatusPushes.PUSH_OPCODES, StatusPushes.answerSet("all"))
        val only = StatusPushes.answerSet("0200")
        assertEquals(setOf(0x0200), only)
        assertFalse(StatusPushes.shouldAnswer(StatusPushes.CGM_STATUS_OPCODE, only))
        assertEquals(setOf(0x0200, 0x8304), StatusPushes.answerSet("0x0200, 8304"))
        assertTrue(runCatching { StatusPushes.answerSet("0582") }.isFailure)
        assertTrue(runCatching { StatusPushes.answerSet("zz") }.isFailure)
    }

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
        assertEquals("green", l.ringColorName)
        assertEquals("N/A", l.grayReasonName)
        assertEquals("completed", l.calculationStageName)
    }

    @Test
    fun `loopStatus - every 27-byte offset decodes, no reserved byte on the wire`() {
        // Synthetic: notice 0x0102, alert 0x0304, urgent 0x0506, workout on, pre-meal off, override start
        // 0x01020304, 60 min, 90-140 mg/dL, last loop 0, audio 0x01.
        val p = hex("00030100" + "0201" + "0403" + "0605" + "01" + "00" + "04030201" + "3c00" + "2823" + "b036" + "00000000" + "01")
        assertEquals(27, p.size)
        val l = StatusPushes.decodeLoopStatus(p)
        assertEquals("Waiting for Glucose", l.grayReasonName)
        assertEquals("calculating", l.calculationStageName)
        assertEquals(0x0102, l.noticeBits)
        assertEquals(0x0304, l.alertBits)
        assertEquals(0x0506, l.urgentAlertBits)
        assertEquals(true, l.workoutPresetActive)
        assertEquals(false, l.preMealActive)
        assertEquals(0x01020304L, l.targetOverrideStartPumpSeconds)
        assertEquals(60, l.targetOverrideMinutes)
        assertEquals(9000, l.targetOverrideLowE2)
        assertEquals(14000, l.targetOverrideHighE2)
        assertEquals(1, l.notificationAudioBits)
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
