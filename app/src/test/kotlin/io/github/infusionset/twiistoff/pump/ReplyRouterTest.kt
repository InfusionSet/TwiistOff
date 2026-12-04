package io.github.infusionset.twiistoff.pump

import io.github.infusionset.twiistoff.protocol.TwiistChannel
import io.github.infusionset.twiistoff.pump.observe.InFlightRequest
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * A command's reply is matched by seq + opcode; nothing else can be returned as its reply. Taking the
 * next queued frame whatever it was would let a late answer to a timed-out command (or a stray NACK)
 * become the NEXT command's answer.
 */
class ReplyRouterTest {

    private fun hex(s: String): ByteArray = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    private fun frame(seq: Long, opcode: Int, payload: String = "") =
        TwiistChannel.Frame(seq, opcode, hex(payload), authOk = true, crcOk = true)

    private val dropped = mutableListOf<Pair<TwiistChannel.Frame, String>>()
    private val router = ReplyRouter { f, why -> dropped += f to why }

    private val getLog = InFlightRequest(seq = 134, opcode = 0x0502, sentAtMs = 0)

    @Test
    fun `a late answer to a timed-out command is never the next command's reply`() = runBlocking {
        val tempBasal = InFlightRequest(seq = 133, opcode = 0x8102, sentAtMs = 0)
        // The temp basal times out (nothing queued) ...
        try {
            router.awaitReply(tempBasal, 50)
            fail("expected a timeout")
        } catch (_: TimeoutCancellationException) {
        }
        // ... then its answer arrives late, before the next command is sent.
        val late = frame(133, 0x8182, "4508E813")
        router.offer(late)
        // Next command: the stale frame is dropped before sending, and the real reply is returned.
        assertEquals(1, router.dropStale(getLog))
        val reply = frame(134, 0x0582, "5A001000")
        router.offer(reply)
        assertSame(reply, router.awaitReply(getLog, 500))
        assertSame(late, dropped.single().first)
    }

    @Test
    fun `frames that arrive while waiting but do not match are dropped and logged`() = runBlocking {
        val wait = async { router.awaitReply(getLog, 1000) }
        delay(20)
        router.offer(frame(133, 0x0582)) // right opcode, old seq
        router.offer(frame(134, 0x8182)) // right seq, wrong opcode
        router.offer(frame(134, 0xFF80, "8102ED13")) // NACK naming another opcode
        router.offer(frame(120, 0xFF80, "0502031400")) // NACK naming this opcode, old seq
        val reply = frame(134, 0x0582, "00")
        router.offer(reply)
        assertSame(reply, wait.await())
        assertEquals(4, dropped.size)
        assertTrue(dropped[2].second, dropped[2].second.contains("NACK naming 0x8102"))
        assertTrue(dropped[0].second, dropped[0].second.contains("expected 0x0582"))
    }

    @Test
    fun `a NACK naming the command with its seq is the reply`() = runBlocking {
        // Bench 8g shape: NACK 0x1403 for 0x0D00, payload starts with the refused opcode.
        val alarmReset = InFlightRequest(seq = 133, opcode = 0x0D00, sentAtMs = 0)
        val nack = frame(133, 0xFF80, "0D000314450800000000000000000000000000000000110D5104")
        router.offer(nack)
        assertSame(nack, router.awaitReply(alarmReset, 500))
        assertTrue(dropped.isEmpty())
    }

    @Test
    fun `timeout with only strays leaves nothing to hand on`() = runBlocking {
        router.offer(frame(7, 0x8480))
        try {
            router.awaitReply(getLog, 50)
            fail("expected a timeout")
        } catch (_: TimeoutCancellationException) {
        }
        assertEquals(1, dropped.size)
        assertEquals(0, router.dropStale(getLog))
    }

    @Test
    fun `pollReply finds a late answer after a timeout and drops the rest`() {
        val bolus = InFlightRequest(seq = 40, opcode = 0x8400, sentAtMs = 0)
        router.offer(frame(39, 0x8480))
        val late = frame(40, 0x8480, "87293A2C2000")
        router.offer(late)
        assertSame(late, router.pollReply(bolus))
        assertEquals(1, dropped.size)
        assertNull(router.pollReply(bolus))
    }

    @Test
    fun `clear discards everything at a session boundary`() {
        router.offer(frame(1, 0x8480))
        router.offer(frame(2, 0x8480))
        assertEquals(2, router.clear())
        assertNull(router.pollReply(InFlightRequest(1, 0x8400, 0)))
    }
}
