package com.infusionset.twiistoff.pump

import com.infusionset.twiistoff.protocol.TwiistChannel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the session-material reset contract.
 *
 * Why this matters: an app reinstall restarts the process while the pump link is up, and the new
 * process can attach to that inherited BLE link; the pump then keeps serving its OLD protocol
 * session (same salt). Any app-side session material that survives a link/session boundary can make
 * a previous session look freshly armed (measured live 2026-11-30). The invariant asserted here is
 * the one [PumpLink.reset] relies on: after clear() nothing of the old session is left, so arming
 * always performs a real handshake.
 */
class SessionMaterialTest {

    private fun material() = SessionMaterial().apply {
        channel = TwiistChannel(
            ltss = ByteArray(16) { 0x11 },
            sessionSalt = ByteArray(16) { 0x22 },
            risSalt = ByteArray(16) { 0x33 },
            startSeq = 1852,
        )
        appSeq = 1855
        chainToken = 0x51D4
        chainStarted = true
        statusCount = 42
        pushCount = 43
        inFlight = true
        armedLtss = "00112233445566778899aabbccddeeff"
    }

    @Test
    fun freshlyConstructedMaterialIsEmpty() {
        assertTrue(SessionMaterial().isEmpty())
    }

    @Test
    fun clearDropsEveryPieceOfSessionMaterial() {
        val s = material()
        assertFalse("fixture must start armed", s.isEmpty())

        s.clear()

        assertTrue("clear() must leave no session material behind", s.isEmpty())
        assertNull("sealed channel/keys must be dropped", s.channel)
        assertEquals("message sequence must restart", 0L, s.appSeq)
        assertEquals("therapy token must be re-seeded from the new session", 0, s.chainToken)
        assertEquals("token chain ownership must be dropped", false, s.chainStarted)
        assertEquals("status-frame counter is per session", 0L, s.statusCount)
        assertEquals("push counter is per session", 0L, s.pushCount)
        assertEquals("in-flight flag must not leak", false, s.inFlight)
        assertEquals("armed LTSS must not survive", "", s.armedLtss)
    }

    @Test
    fun clearIsIdempotentAndCanBeReusedForANewSession() {
        val s = material()
        s.clear()
        s.clear()
        assertTrue(s.isEmpty())
        // A new handshake populates the same holder; its start sequence comes from the pump.
        s.appSeq = 9000
        s.channel = TwiistChannel(ByteArray(16), ByteArray(16), ByteArray(16), 9000)
        assertFalse(s.isEmpty())
        assertEquals(9000L, s.appSeq)
    }
}
