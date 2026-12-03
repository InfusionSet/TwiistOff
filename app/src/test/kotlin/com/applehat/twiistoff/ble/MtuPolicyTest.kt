package com.applehat.twiistoff.ble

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
    fun describeAlwaysCarriesTheRequirement() {
        assertEquals("MTU 247 (required: 247)", MtuPolicy.describe(247))
        assertTrue(MtuPolicy.describe(null).contains("unknown"))
    }
}
