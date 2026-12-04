package io.github.infusionset.twiistoff.pump

import io.github.infusionset.twiistoff.protocol.TwiistChannel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * No blind resend. A resend after a timeout or a NACK carries a fresh, valid therapy number, which
 * could execute an accepted-but-unanswered command twice
 * (fired live on the bench: 4 sends / 0 responses). These tests pin that ONE send
 * happens in every case and that the outcome is reported, never retried.
 */
class TherapyCommandRunnerTest {

    private fun frame(opcode: Int, payloadHex: String, seq: Long = 7) =
        TwiistChannel.Frame(seq, opcode, hex(payloadHex), authOk = true, crcOk = true)

    private fun hex(s: String): ByteArray = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    private fun ev(count: Long, next: Int, log: Long = 100, bolus: Int = 30) =
        StatusEvidence(count, next, log, bolus, basalRateUe2 = 200, tempBasalRequestedMin = 0)

    private class Recorder(val responses: List<Result<TwiistChannel.Frame>>) {
        val sent = mutableListOf<ByteArray>()
        var settles = 0
        suspend fun send(p: ByteArray): Result<TwiistChannel.Frame> {
            sent += p
            return responses[sent.size - 1]
        }
    }

    private fun timeout() = Result.failure<TwiistChannel.Frame>(CommandTimeoutException(0x8400, 4000))

    @Test
    fun `accepted command is sent once with the therapy number prefix`() = runBlocking {
        val r = Recorder(listOf(Result.success(frame(0x8480, "4508E8131E00"))))
        val out = TherapyCommandRunner.runOnce(
            opcode = 0x8400, value = hex("0102"), therapyNumber = 0x0845, timeoutMs = 4000,
            send = r::send, evidence = { ev(1, 0x0845) }, settleAfterTimeout = { r.settles++; null },
        )
        assertEquals(1, r.sent.size)
        assertArrayEquals(hex("45080102"), r.sent[0])
        assertTrue(out is TherapyOutcome.Accepted)
        assertFalse((out as TherapyOutcome.Accepted).late)
        assertEquals(0, r.settles)
    }

    @Test
    fun `timeout is NOT resent and reports outcome unknown with the status evidence`() = runBlocking {
        // A second scripted answer would be consumed only if the runner resent.
        val r = Recorder(listOf(timeout(), Result.success(frame(0x8480, "00000000"))))
        var sample = ev(10, 0x7565)
        val out = TherapyCommandRunner.runOnce(
            opcode = 0x8400, value = ByteArray(0), therapyNumber = 0x7565, timeoutMs = 4000,
            send = r::send, evidence = { sample },
            settleAfterTimeout = {
                r.settles++
                // The fresh status after the timeout shows the pump moved on: number rotated, new bolus id.
                sample = ev(11, 0x8236, log = 101, bolus = 31)
                null
            },
        )
        assertEquals("exactly one send on timeout", 1, r.sent.size)
        assertEquals(1, r.settles)
        val u = out as TherapyOutcome.OutcomeUnknown
        assertTrue(u.freshStatusSeen)
        assertEquals(true, u.therapyNumberAdvanced)
        assertEquals(true, u.pumpLogAdvanced)
        assertEquals(true, u.bolusIdChanged)
        assertTrue(u.summary.contains("NOT resent"))
        assertTrue(out.toResult().exceptionOrNull() is OutcomeUnknownException)
    }

    @Test
    fun `timeout with no fresh status leaves the evidence unknown`() = runBlocking {
        val r = Recorder(listOf(timeout()))
        val out = TherapyCommandRunner.runOnce(
            opcode = 0x8100, value = ByteArray(0), therapyNumber = 1, timeoutMs = 4000,
            send = r::send, evidence = { ev(5, 1) }, settleAfterTimeout = { null },
        ) as TherapyOutcome.OutcomeUnknown
        assertEquals(1, r.sent.size)
        assertFalse(out.freshStatusSeen)
        assertNull(out.therapyNumberAdvanced)
        assertTrue(out.summary.contains("No fresh pumpStatus"))
    }

    @Test
    fun `a late answer caught while settling resolves the outcome without a resend`() = runBlocking {
        val r = Recorder(listOf(timeout()))
        val out = TherapyCommandRunner.runOnce(
            opcode = 0x8400, value = ByteArray(0), therapyNumber = 1, timeoutMs = 4000,
            send = r::send, evidence = { ev(5, 1) },
            settleAfterTimeout = { frame(0x8480, "010002001F00") },
        )
        assertEquals(1, r.sent.size)
        assertTrue(out is TherapyOutcome.Accepted)
        assertTrue((out as TherapyOutcome.Accepted).late)
    }

    @Test
    fun `NACK is returned once with the pump's next therapy number from bytes 4-5`() = runBlocking {
        // On the bench: alarmReset with no alarm -> 0x13ED, next valid number rotated to 0x8236.
        val nack = "0D00" + "ED13" + "3682" + "00".repeat(16) + "0000" + "0000"
        val r = Recorder(listOf(Result.success(frame(0xFF80, nack)), Result.success(frame(0x0D80, "00000000"))))
        val out = TherapyCommandRunner.runOnce(
            opcode = 0x0D00, value = ByteArray(0), therapyNumber = 0x7565, timeoutMs = 4000,
            send = r::send, evidence = { ev(1, 0x7565) }, settleAfterTimeout = { r.settles++; null },
        )
        assertEquals("a NACK is not resent", 1, r.sent.size)
        assertEquals(0, r.settles)
        val n = out as TherapyOutcome.Nacked
        assertEquals(0x13ED, n.code)
        assertEquals(0x8236, n.nextTherapyNumber)
        assertTrue(n.description.contains("not valid in this state"))
        // Back-compat: an answered NACK is still a success carrying the frame.
        assertEquals(0xFF80, out.toResult().getOrThrow().opcode)
    }

    @Test
    fun `other send failures are reported as failed and not settled or resent`() = runBlocking {
        val r = Recorder(listOf(Result.failure(IllegalStateException("not armed"))))
        val out = TherapyCommandRunner.runOnce(
            opcode = 0x8103, value = ByteArray(0), therapyNumber = 1, timeoutMs = 4000,
            send = r::send, evidence = { null }, settleAfterTimeout = { r.settles++; null },
        )
        assertEquals(1, r.sent.size)
        assertEquals(0, r.settles)
        assertEquals("not armed", (out as TherapyOutcome.Failed).reason)
    }
}
