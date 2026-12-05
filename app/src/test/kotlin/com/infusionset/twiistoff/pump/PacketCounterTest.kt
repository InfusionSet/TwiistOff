package com.infusionset.twiistoff.pump

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread

/**
 * Pins the packet-counter contract [PumpLink] relies on. Bench 2026-12-04: with the status pushes answered, a
 * receive handler wrote back a stale counter after a push answer had moved it on, a command reused the answer's
 * packet number, and the pump dropped the link 134 ms later.
 */
class PacketCounterTest {

    @Test
    fun `raise never moves the counter down`() {
        val c = PacketCounter()
        assertEquals(0x52D, c.raise(0x52D))
        // A receive handler that saw an older frame must not take the counter back.
        assertEquals(0x52D, c.raise(0x52C))
        assertEquals(0x52D, c.current())
        assertEquals(0x52E, c.raise(0x52E))
    }

    @Test
    fun `reset starts a new session from zero`() {
        val c = PacketCounter()
        c.raise(100)
        c.reset()
        assertEquals(0, c.current())
    }

    @Test
    fun `concurrent raises keep the highest value`() {
        val c = PacketCounter()
        val start = CountDownLatch(1)
        val threads = (0 until 8).map { t ->
            thread {
                start.await()
                for (i in 0 until 10_000) c.raise((i * 8 + t).toLong())
            }
        }
        start.countDown()
        threads.forEach { it.join() }
        assertEquals(79_999L, c.current())
    }
}
