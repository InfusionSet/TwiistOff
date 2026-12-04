package io.github.infusionset.twiistoff.pump

import io.github.infusionset.twiistoff.pump.CommandActivity.AlertKind
import io.github.infusionset.twiistoff.pump.CommandActivity.Result
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the activity line under the bottom buttons and the failure alert: what is running, the last result
 * for a few seconds, failures in plain words with the pump's own refusal message, one alert per failure.
 */
class CommandActivityTest {

    private class Clock(var now: Long = 100_000L)

    private fun tracker(c: Clock) = CommandActivity { c.now }

    @Test
    fun `the line shows the running command, then its result, then idle with the last one`() {
        val c = Clock()
        val a = tracker(c)
        assertEquals("No command running", a.line())
        val id = a.begin("startBasal", 0x8100)
        assertEquals("startBasal 0x8100: sent, waiting for the pump", a.line())
        c.now += 900
        a.end(id, Result.REFUSED, "not allowed in this state")
        assertEquals("startBasal 0x8100: refused: not allowed in this state", a.line())
        c.now += CommandActivity.LAST_SHOWN_MS
        assertEquals("No command running · last: startBasal 0x8100: refused: not allowed in this state (8 s ago)", a.line())
    }

    @Test
    fun `two running commands both show`() {
        val a = tracker(Clock())
        a.begin("re-arm", null)
        a.begin("getLogRecord", 0x0502)
        assertEquals("re-arm: sent, waiting for the pump · getLogRecord 0x0502: sent, waiting for the pump", a.line())
        assertEquals(2, a.running.value.size)
    }

    @Test
    fun `recent keeps the newest entries`() {
        val a = tracker(Clock())
        repeat(CommandActivity.RECENT_MAX + 5) { a.note("cmd$it", null, Result.ANSWERED, "") }
        assertEquals(CommandActivity.RECENT_MAX, a.recent.value.size)
        assertEquals("cmd${CommandActivity.RECENT_MAX + 4}", a.recent.value.last().name)
    }

    @Test
    fun `a refusal alert carries the plain meaning and the pump's own message with the decimal code`() {
        val a = tracker(Clock())
        a.raise(AlertKind.NACK, "Pump refused startBasal", FailureText.nackPlain(0x13ED), "pump refused 0x8100 ...", FailureText.pumpMessage(0x13ED))
        val al = a.alert.value!!
        assertEquals("Pump rejected the command. (5101)", al.pumpMessage)
        assertTrue(al.plain, al.plain.contains("current state"))
    }

    @Test
    fun `an action failing right after a pump refusal names the same alert, not a second one`() {
        val c = Clock()
        val a = tracker(c)
        a.raise(AlertKind.NACK, "Pump refused startBasal", "plain", "tech", FailureText.pumpMessage(0x13ED))
        val id = a.alert.value!!.id
        c.now += 50
        a.actionFailed("basal", "startBasal failed: pump refused 0x8100")
        val al = a.alert.value!!
        assertEquals(id, al.id)
        assertEquals("basal", al.action)
        assertEquals(AlertKind.NACK, al.kind)
    }

    @Test
    fun `an app-side refusal is its own alert and says why`() {
        val c = Clock()
        val a = tracker(c)
        a.actionFailed("resume-basal", "not sent: therapy command held: re-arming on the same link")
        val al = a.alert.value!!
        assertEquals(AlertKind.APP, al.kind)
        assertEquals("Resume basal was not done", al.title)
        assertTrue(al.plain, al.plain.startsWith("Therapy command held"))
        assertEquals(Result.NOT_SENT, a.recent.value.last().result)
        // An older pump alert is not claimed.
        a.raise(AlertKind.NO_ANSWER, "No answer to startBasal", "p", "t")
        c.now += CommandActivity.CLAIM_WINDOW_MS + 1
        a.actionFailed("basal", "something else")
        assertEquals(AlertKind.APP, a.alert.value!!.kind)
    }

    @Test
    fun `dismiss closes only the alert shown`() {
        val a = tracker(Clock())
        a.raise(AlertKind.NO_ANSWER, "t", "p", "x")
        val first = a.alert.value!!.id
        a.raise(AlertKind.NACK, "t2", "p2", "x2")
        a.dismiss(first)
        assertNotNull(a.alert.value)
        a.dismiss(a.alert.value!!.id)
        assertNull(a.alert.value)
    }

    // ---- plain words ----

    @Test
    fun `NACK codes in plain words`() {
        assertTrue(FailureText.nackPlain(0x13ED).contains("current state"))
        assertTrue(FailureText.nackPlain(0x13EE).contains("outside the pump's limits"))
        assertTrue(FailureText.nackPlain(0x1403).contains("wrong length"))
        assertTrue(FailureText.nackPlain(0x13F4).contains("therapy number"))
        assertTrue(FailureText.nackPlain(0x13F7).contains("fail-safe"))
        assertTrue(FailureText.nackPlain(0x13FD).contains("event not created"))
        assertTrue(FailureText.nackPlain(null).contains("no reason"))
    }

    @Test
    fun `a range refusal gives the value sent and the limit from the debug values`() {
        // 0x8400 refused 0x13EE: debugValue1 = 2560 (25.60 U asked), debugValue3 = 600 (6.00 U max bolus).
        val p = ByteArray(26)
        p[0] = 0x84.toByte(); p[2] = 0xEE.toByte(); p[3] = 0x13
        p[6] = 0x00; p[7] = 0x0A // 2560
        p[14] = 0x58; p[15] = 0x02 // 600
        val text = FailureText.nackPlain(0x13EE, p)
        assertTrue(text, text.contains("value sent 2560, limit 600"))
    }

    @Test
    fun `the pump's own refusal message uses the decimal code`() {
        assertEquals("Pump rejected the command. (5101)", FailureText.pumpMessage(0x13ED))
        assertEquals("Pump rejected the command. (5123)", FailureText.pumpMessage(0x1403))
    }

    @Test
    fun `no answer to a therapy command says it may have run and was not resent`() {
        val t = FailureText.noAnswer("startBasal", therapy = true)
        assertTrue(t.contains("may or may not have run"))
        assertTrue(t.contains("not resent"))
    }

    @Test
    fun `entry text`() {
        val e = CommandActivity.Entry(1, "verifyTherapySettings", 0x800F, Result.NO_ANSWER, "no answer from the pump", 0, 1)
        assertEquals("verifyTherapySettings 0x800F: no answer: no answer from the pump", e.text)
        assertEquals("Alarm reset", CommandActivity.actionTitle("alarm-reset"))
    }
}
