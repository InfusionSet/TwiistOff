package io.github.infusionset.twiistoff.pump.observe

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PumpObserverTest {

    private var now = 1_000L
    private val observer = PumpObserver(clock = { now }, eventCapacity = 3, pushCapacity = 2)

    private fun obs(kind: PumpObserver.Kind, note: String = kind.name) =
        PumpObserver.Observation(timeMs = now, channel = "e533201c", kind = kind, note = note)

    @Test
    fun `every channel is counted with arrival intervals`() {
        observer.recordChannel("e5332025", byteArrayOf(1, 2))
        now += 2_000
        observer.recordChannel("e5332025", byteArrayOf(3))
        now += 5_000
        observer.recordChannel("e5332025", byteArrayOf(4))
        observer.recordChannel("e5332001", byteArrayOf())
        val snap = observer.snapshot.value
        val s = snap.channels.getValue("e5332025")
        assertEquals(3L, s.count)
        assertEquals(2_000L, s.minIntervalMs)
        assertEquals(5_000L, s.maxIntervalMs)
        assertEquals(3_500L, s.meanIntervalMs)
        assertEquals(1, s.lastLength)
        assertEquals("04", s.lastHex)
        val single = snap.channels.getValue("e5332001")
        assertEquals(1L, single.count)
        assertNull(single.minIntervalMs)
        assertNull(single.meanIntervalMs)
    }

    @Test
    fun `status pushes cannot evict rare events`() {
        observer.record(obs(PumpObserver.Kind.UNSOLICITED, "rare"))
        repeat(50) { observer.record(obs(PumpObserver.Kind.PUMP_STATUS)) }
        val snap = observer.snapshot.value
        assertEquals(listOf("rare"), snap.events.map { it.note })
        assertEquals(2, snap.pushes.size)
        assertEquals(50L, snap.kindCounts[PumpObserver.Kind.PUMP_STATUS])
        assertEquals(1L, snap.kindCounts[PumpObserver.Kind.UNSOLICITED])
    }

    @Test
    fun `event ring is bounded and keeps the newest`() {
        listOf("a", "b", "c", "d").forEach { observer.record(obs(PumpObserver.Kind.TRANSITION, it)) }
        assertEquals(listOf("b", "c", "d"), observer.snapshot.value.events.map { it.note })
    }

    @Test
    fun `not-armed frames go to the push ring, raw channel traffic to the event ring`() {
        observer.record(obs(PumpObserver.Kind.NOT_ARMED))
        observer.record(obs(PumpObserver.Kind.RAW_CHANNEL))
        val snap = observer.snapshot.value
        assertEquals(listOf(PumpObserver.Kind.NOT_ARMED), snap.pushes.map { it.kind })
        assertEquals(listOf(PumpObserver.Kind.RAW_CHANNEL), snap.events.map { it.kind })
    }

    @Test
    fun `opcode stats and clear`() {
        observer.recordOpcode(0x8705, ByteArray(27))
        observer.marker("session reset: test")
        assertEquals(1L, observer.snapshot.value.opcodes.getValue(0x8705).count)
        assertEquals("session reset: test", observer.snapshot.value.events.single().note)
        observer.clear()
        val snap = observer.snapshot.value
        assertTrue(snap.opcodes.isEmpty() && snap.channels.isEmpty() && snap.events.isEmpty() && snap.kindCounts.isEmpty())
    }

    @Test
    fun `frame kinds map one to one`() {
        FrameKind.values().forEach { assertEquals(it.name, PumpObserver.Kind.of(it).name) }
    }
}
