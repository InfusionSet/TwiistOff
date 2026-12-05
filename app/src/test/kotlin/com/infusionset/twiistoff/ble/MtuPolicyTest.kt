package com.infusionset.twiistoff.ble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the arm precondition: the pump command channel only works at ATT MTU 247. Before `arm()`
 * checked this, a lower MTU produced the same symptom as a wrong LTSS ("the pump never answers").
 */
class MtuPolicyTest {

    @Test
    fun twoHundredFortySevenIsTheOnlyUsableValue() {
        assertEquals(247, MtuPolicy.REQUIRED)
        assertTrue(MtuPolicy.isUsable(247))
        assertNull(MtuPolicy.grantedErrorMessage(247))
    }

    @Test
    fun smallerMtuExplainsTheArmFailure() {
        listOf(23, 185, 246).forEach { granted ->
            val msg = MtuPolicy.grantedErrorMessage(granted)
            assertNotNull("MTU $granted must produce an error", msg)
            assertTrue("error must name the required value: $msg", msg!!.contains("247"))
            assertTrue("error must name the granted value: $msg", msg.contains(granted.toString()))
            assertTrue("error must say the arm write is ignored: $msg", msg.contains("ignored"))
        }
    }

    @Test
    fun aFailedRequestIsReportedAsAFailure() {
        val msg = MtuPolicy.grantedErrorMessage(null)
        assertNotNull(msg)
        assertTrue(msg!!.contains("failed"))
        assertTrue(msg.contains("247"))
        assertFalse(MtuPolicy.isUsable(null))
    }

    @Test
    fun oversizedGrantIsAlsoNotUsable() {
        // 247 is the verified value; do not silently accept a different negotiation either way.
        assertNotNull(MtuPolicy.grantedErrorMessage(517))
        assertNotNull(MtuPolicy.grantedErrorMessage(248))
    }

    @Test
    fun aRejectedRepeatRequestKeepsTheValueAlreadyNegotiated() {
        // Android 11: the link is already at 247, the repeat request is rejected by the pump.
        assertEquals(247, MtuPolicy.afterFailedRequest(requested = 247, alreadyNegotiated = 247))
    }

    @Test
    fun aRejectedFirstOrDifferentRequestStillFails() {
        assertNull(MtuPolicy.afterFailedRequest(requested = 247, alreadyNegotiated = null))
        assertNull(MtuPolicy.afterFailedRequest(requested = 247, alreadyNegotiated = 23))
        assertNull(MtuPolicy.afterFailedRequest(requested = 247, alreadyNegotiated = 185))
        assertNull(MtuPolicy.afterFailedRequest(requested = 247, alreadyNegotiated = null, gattStatus = 133))
    }

    @Test
    fun aRepeatExchangeRefusalOnAnInheritedLinkKeepsTheRequestedValue() {
        // After a disconnect Android handed the next connect the same physical link (bench 2026-12-04):
        // the first request on the new connection object got GATT status 4.
        assertEquals(247, MtuPolicy.afterFailedRequest(requested = 247, alreadyNegotiated = null, gattStatus = 4))
    }

    @Test
    fun describeAlwaysCarriesTheRequirement() {
        assertEquals("MTU 247 (required: 247)", MtuPolicy.describe(247))
        assertTrue(MtuPolicy.describe(null).contains("unknown"))
    }
}
