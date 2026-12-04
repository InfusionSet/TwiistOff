package io.github.infusionset.twiistoff.pump

import io.github.infusionset.twiistoff.pump.AutoReconnect.Phase
import io.github.infusionset.twiistoff.pump.AutoReconnect.Stage
import io.github.infusionset.twiistoff.pump.AutoReconnect.StartupInput
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the start-up reconnect: when it runs, the stages it walks (connect, registration "already
 * registered", arm with the stored key, first status, readiness), that it skips what is already done,
 * the bounded back-off, and that it stops after a few tries. A pump that no longer matches the stored
 * session (pairing mode, lost bond, key refused twice) turns the start-up reconnect off; out of range does
 * not. The steps are the only things it can do, and none of them changes delivery or settings.
 */
class AutoReconnectTest {

    private val addr = "AA:BB:CC:DD:EE:01"

    private fun input(
        enabled: Boolean = true,
        ltss: Boolean = true,
        address: String? = addr,
        perms: Boolean = true,
        connected: Boolean = false,
        armed: Boolean = false,
        offReason: String = "",
    ) = StartupInput(enabled, ltss, address, perms, connected, armed, offReason)

    // ---- the start-up decision ---------------------------------------------------------------

    @Test fun runsWithAPreviousSession() {
        val d = AutoReconnect.decide(input())
        assertTrue(d.run)
        assertEquals(Phase.CONNECTING, d.phase)
    }

    @Test fun settingOffNeverRuns() {
        val d = AutoReconnect.decide(input(enabled = false))
        assertFalse(d.run)
        assertEquals(Phase.OFF, d.phase)
    }

    @Test fun noRememberedPumpOrNoKeyIsNoPreviousSession() {
        assertEquals(Phase.NO_PREVIOUS_SESSION, AutoReconnect.decide(input(address = null)).phase)
        assertEquals(Phase.NO_PREVIOUS_SESSION, AutoReconnect.decide(input(address = " ")).phase)
        assertEquals(Phase.NO_PREVIOUS_SESSION, AutoReconnect.decide(input(ltss = false)).phase)
        assertFalse(AutoReconnect.decide(input(ltss = false)).run)
    }

    @Test fun noPermissionDoesNotRunAndSaysWhy() {
        val d = AutoReconnect.decide(input(perms = false))
        assertFalse(d.run)
        assertEquals(Phase.FAILED, d.phase)
        assertEquals(AutoReconnect.NO_PERMISSION, d.reason)
    }

    @Test fun alreadyArmedDoesNotRun() {
        val d = AutoReconnect.decide(input(connected = true, armed = true))
        assertFalse(d.run)
        assertEquals(Phase.READY, d.phase)
    }

    @Test fun settingOffWinsOverEverything() {
        assertEquals(Phase.OFF, AutoReconnect.decide(input(enabled = false, address = null, ltss = false, perms = false)).phase)
    }

    // ---- back-off ------------------------------------------------------------------------------

    @Test fun backoffIsBoundedAndStops() {
        assertEquals(20_000L, AutoReconnect.backoffMs(1))
        assertEquals(60_000L, AutoReconnect.backoffMs(2))
        assertEquals(180_000L, AutoReconnect.backoffMs(3))
        assertNull(AutoReconnect.backoffMs(AutoReconnect.MAX_ATTEMPTS))
        assertNull(AutoReconnect.backoffMs(0))
        assertEquals(AutoReconnect.MAX_ATTEMPTS - 1, AutoReconnect.BACKOFF_MS.size)
    }

    // ---- address choice ----------------------------------------------------------------------

    @Test fun prefersTheBondedDeviceByAddressThenByName() {
        val bonded = listOf("11:11:11:11:11:11" to "other", "22:22:22:22:22:22" to "pumpname")
        assertEquals("11:11:11:11:11:11", AutoReconnect.pickAddress("11:11:11:11:11:11", "pumpname", bonded))
        assertEquals("11:11:11:11:11:11", AutoReconnect.pickAddress("11:11:11:11:11:11".lowercase(), null, bonded))
        assertEquals("22:22:22:22:22:22", AutoReconnect.pickAddress("33:33:33:33:33:33", "pumpname", bonded))
        assertEquals("33:33:33:33:33:33", AutoReconnect.pickAddress("33:33:33:33:33:33", "unknown", bonded))
        assertEquals("33:33:33:33:33:33", AutoReconnect.pickAddress("33:33:33:33:33:33", null, emptyList()))
    }

    @Test fun adoptsTheOneBondedPumpOnlyWithAKey() {
        val pump = "11:11:11:11:11:11" to "12345678M"
        val headset = "22:22:22:22:22:22" to "Headphones"
        assertEquals(pump, AutoReconnect.adoptBonded(true, listOf(headset, pump)))
        assertNull(AutoReconnect.adoptBonded(false, listOf(pump)))
        assertNull(AutoReconnect.adoptBonded(true, listOf(headset)))
        assertNull(AutoReconnect.adoptBonded(true, listOf(pump, "33:33:33:33:33:33" to "87654321A")))
        assertNull(AutoReconnect.adoptBonded(true, listOf("44:44:44:44:44:44" to null)))
    }

    // ---- hand-over to set-up -----------------------------------------------------------------

    @Test fun needsSetUpOnlyForAnArmedPumpThatIsUnconfiguredOrUnprimed() {
        val ready = PumpLink.State(armed = true, pumpState = 0x007B, configurationState = 0x1FFF)
        assertFalse(AutoReconnect.needsSetUp(ready))
        assertTrue(AutoReconnect.needsSetUp(ready.copy(configurationState = 0x0000)))
        assertTrue(AutoReconnect.needsSetUp(ready.copy(pumpState = 0x007B and AutoReconnect.PRIMED_BIT.inv())))
        assertFalse(AutoReconnect.needsSetUp(ready.copy(configurationState = null)))
        assertFalse(AutoReconnect.needsSetUp(ready.copy(armed = false, configurationState = 0)))
        assertFalse(AutoReconnect.needsSetUp(ready.copy(pumpState = null, configurationState = 0)))
    }

    // ---- the run -------------------------------------------------------------------------------

    /** Scriptable steps; records every call so the order (and that nothing else happens) is pinned. */
    private class FakeSteps(
        var connected: Boolean = false,
        var acked: Boolean = false,
        var armed: Boolean = false,
        var statusSeen: Boolean = false,
        var remembered: String? = "AA:BB:CC:DD:EE:01",
        var ltss: Boolean = true,
        val connectResults: ArrayDeque<Result<String>> = ArrayDeque(),
        val armResults: ArrayDeque<Result<String>> = ArrayDeque(),
        var statusArrives: Boolean = true,
        var setUp: Boolean = false,
        var bonded: Boolean? = true,
        var pairingRequested: Boolean = false,
        /** Set by a connect (the pump answered the connect with a pairing request, say). */
        var pairingAfterConnect: Boolean = false,
        /** The armed session's command path is held (restart, unanswered command, failed re-arm). */
        var pathHeld: Boolean = false,
        /** A command was answered on the armed session. */
        var pathProven: Boolean = true,
        val rearmResults: ArrayDeque<Result<String>> = ArrayDeque(),
        val proveResults: ArrayDeque<Result<String>> = ArrayDeque(),
    ) : AutoReconnect.Steps {
        val calls = mutableListOf<String>()
        var enabled = true
        var offReason = ""

        override fun snapshot() = AutoReconnect.Snapshot(
            enabled = enabled, ltssValid = ltss, rememberedAddress = remembered, permissionsGranted = true,
            connected = connected, registrationAcknowledged = acked, armed = armed, statusSeen = statusSeen,
            bonded = bonded, pairingRequested = pairingRequested, offReason = offReason,
            pathHeld = pathHeld, pathProven = pathProven,
        )

        override suspend fun rearm(): Result<String> {
            calls += "rearm"
            val r = rearmResults.removeFirstOrNull() ?: Result.success("re-armed; proven")
            if (r.isSuccess) { pathHeld = false; pathProven = true }
            return r
        }

        override suspend fun provePath(): Result<String> {
            calls += "prove"
            val r = proveResults.removeFirstOrNull() ?: Result.success("proven")
            if (r.isSuccess) pathProven = true
            return r
        }

        override fun disableForInvalidState(reason: String) {
            calls += "disable"
            enabled = false
            offReason = reason
            connected = false
            armed = false
        }

        override suspend fun connect(): Result<String> {
            calls += "connect"
            val r = connectResults.removeFirstOrNull() ?: Result.success("connected")
            if (r.isSuccess) connected = true
            if (pairingAfterConnect) pairingRequested = true
            return r
        }

        override fun acknowledgeRegistration(): Result<String> {
            calls += "registration"
            acked = true
            return Result.success("acknowledged")
        }

        override suspend fun arm(): Result<String> {
            calls += "arm"
            val r = armResults.removeFirstOrNull() ?: Result.success("armed")
            if (r.isSuccess) armed = true
            return r
        }

        override suspend fun awaitStatus(timeoutMs: Long): Boolean {
            calls += "status"
            statusSeen = statusArrives
            return statusArrives
        }

        override suspend fun readiness(): String {
            calls += "readiness"
            return "CAN DELIVER; delivering basal 2.00 U/h"
        }

        override fun needsSetUp(): Boolean = setUp
    }

    private class Clock {
        var now = 1_000L
        val sleeps = mutableListOf<Long>()
    }

    private fun run(steps: FakeSteps, trigger: String = "startup", clock: Clock = Clock()): AutoReconnect.State {
        lateinit var ar: AutoReconnect
        runBlocking {
            ar = AutoReconnect(steps, this, clock = { clock.now }, sleep = { clock.sleeps += it; clock.now += it })
            ar.start(trigger)
        }
        return ar.state.value
    }

    @Test fun fullReconnectWalksEveryStageOnceInOrder() {
        val steps = FakeSteps()
        val clock = Clock()
        val st = run(steps, clock = clock)
        assertEquals(listOf("connect", "registration", "arm", "status", "readiness"), steps.calls)
        assertEquals(Phase.READY, st.phase)
        assertEquals(Stage.entries.toSet(), st.stagesDone)
        assertEquals("CAN DELIVER; delivering basal 2.00 U/h", st.verdict)
        assertEquals(1, st.attempt)
        assertFalse(st.needsSetUp)
        assertTrue(clock.sleeps.isEmpty())
        assertEquals("startup", st.trigger)
    }

    @Test fun skipsWhatIsAlreadyDone() {
        // Connected and acknowledged (e.g. the link survived): only arm, then observe.
        val steps = FakeSteps(connected = true, acked = true)
        run(steps, trigger = "rest")
        assertEquals(listOf("arm", "status", "readiness"), steps.calls)
    }

    @Test fun armedWithStatusOnlyReadsReadiness() {
        val steps = FakeSteps(connected = true, acked = true, armed = true, statusSeen = true)
        val st = run(steps, trigger = "ui")
        assertEquals(listOf("readiness"), steps.calls)
        assertEquals(Phase.READY, st.phase)
    }

    @Test fun oneFailureBacksOffThenSucceeds() {
        val steps = FakeSteps(connectResults = ArrayDeque(listOf(Result.failure(IllegalStateException("connect failed: no pump")))))
        val clock = Clock()
        val st = run(steps, clock = clock)
        assertEquals(listOf(20_000L), clock.sleeps)
        assertEquals(Phase.READY, st.phase)
        assertEquals(2, st.attempt)
        assertEquals(listOf("connect", "connect", "registration", "arm", "status", "readiness"), steps.calls)
    }

    @Test fun stopsAfterMaxAttemptsWithTheReason() {
        val fail = Result.failure<String>(IllegalStateException("arm failed: BLE link dropped during the arm handshake"))
        val steps = FakeSteps(armResults = ArrayDeque(List(10) { fail }))
        val clock = Clock()
        val st = run(steps, clock = clock)
        assertEquals(Phase.FAILED, st.phase)
        assertEquals(AutoReconnect.MAX_ATTEMPTS, st.attempt)
        assertEquals(AutoReconnect.BACKOFF_MS, clock.sleeps)
        assertEquals(AutoReconnect.MAX_ATTEMPTS, steps.calls.count { it == "arm" })
        assertEquals("arm failed: BLE link dropped during the arm handshake", st.lastError)
        assertFalse(steps.calls.contains("disable"))
        assertTrue(st.detail.contains("failed after ${AutoReconnect.MAX_ATTEMPTS} tries"))
        assertFalse(st.running)
        // The connect and registration stages held across tries; only arm was repeated.
        assertEquals(1, steps.calls.count { it == "connect" })
    }

    @Test fun noStatusAfterArmIsAFailedTry() {
        val steps = FakeSteps(statusArrives = false)
        val st = run(steps)
        assertEquals(Phase.FAILED, st.phase)
        assertTrue(st.lastError!!.contains("no pump status"))
        assertFalse(steps.calls.contains("readiness"))
    }

    @Test fun unconfiguredPumpHandsOverToSetUp() {
        val st = run(FakeSteps(setUp = true))
        assertEquals(Phase.READY, st.phase)
        assertTrue(st.needsSetUp)
        assertTrue(st.detail.contains("Set Up"))
    }

    @Test fun startRefusesWithoutARememberedPumpOrKey() {
        runBlocking {
            val noPump = AutoReconnect(FakeSteps(remembered = null), this)
            assertTrue(noPump.start("rest").isFailure)
            assertEquals(Phase.NO_PREVIOUS_SESSION, noPump.state.value.phase)
            val noKey = AutoReconnect(FakeSteps(ltss = false), this)
            assertTrue(noKey.start("rest").isFailure)
            assertEquals(AutoReconnect.NO_KEY, noKey.state.value.lastError)
        }
    }

    @Test fun cancelDuringBackOffStops() {
        val steps = FakeSteps(connectResults = ArrayDeque(List(10) { Result.failure(IllegalStateException("no pump")) }))
        lateinit var ar: AutoReconnect
        runBlocking {
            ar = AutoReconnect(steps, this, sleep = { ar.cancel("disconnected"); yield() })
            ar.start("startup")
        }
        assertEquals(Phase.CANCELLED, ar.state.value.phase)
        assertEquals(1, steps.calls.count { it == "connect" })
        assertFalse(ar.state.value.running)
    }

    @Test fun onStartupRecordsWhyItDidNotRun() {
        runBlocking {
            val ar = AutoReconnect(FakeSteps(remembered = null), this)
            val d = ar.onStartup()
            assertFalse(d.run)
            assertEquals(Phase.NO_PREVIOUS_SESSION, ar.state.value.phase)
            assertEquals("startup", ar.state.value.trigger)
        }
    }

    // ---- invalid state => the start-up reconnect turns itself off -----------------------------

    private fun snap(bonded: Boolean? = true, pairing: Boolean = false) = AutoReconnect.Snapshot(
        enabled = true, ltssValid = true, rememberedAddress = addr, permissionsGranted = true,
        connected = true, registrationAcknowledged = false, armed = false, statusSeen = false,
        bonded = bonded, pairingRequested = pairing,
    )

    private fun failure(text: String) = Result.failure<String>(IllegalStateException(text))

    private val handshake = "arm failed: arm handshake not confirmed within 3000 ms: no pumpStatus frame sealed with the new session keys arrived"

    @Test fun outOfRangeAndOtherLinkFailuresAreTransient() {
        listOf(
            "connect failed: link not established; check the pump is in range and not connected to another phone, then reconnect",
            "connect timed out",
            "GATT not ready: service discovery did not finish",
            "arm failed: BLE link dropped during the arm handshake - reconnect and arm again",
            "armed, but no pump status arrived within 10 s",
            "connect and bond first before deciding the registration step",
        ).forEach { e ->
            assertEquals(e, AutoReconnect.FailureKind.TRANSIENT, AutoReconnect.classify(e, snap()).kind)
        }
    }

    @Test fun aLostBondOrAPairingRequestIsAnInvalidState() {
        val auth = AutoReconnect.classify("write failed: status 5 (insufficient authentication: bonding required)", snap())
        assertEquals(AutoReconnect.FailureKind.INVALID_STATE, auth.kind)
        assertTrue(auth.reason.startsWith(AutoReconnect.BOND_LOST))
        assertEquals(AutoReconnect.FailureKind.INVALID_STATE, AutoReconnect.classify("insufficient encryption", snap()).kind)
        // The snapshot wins over the error text: a timeout while Android has no bond is still a lost bond.
        assertEquals(
            AutoReconnect.Failure(AutoReconnect.FailureKind.INVALID_STATE, AutoReconnect.BOND_LOST),
            AutoReconnect.classify("connect timed out", snap(bonded = false)),
        )
        assertEquals(
            AutoReconnect.Failure(AutoReconnect.FailureKind.INVALID_STATE, AutoReconnect.PAIRING_ASKED),
            AutoReconnect.classify("connect timed out", snap(pairing = true)),
        )
        // Unknown bond state (Bluetooth off) is not evidence of anything.
        assertEquals(AutoReconnect.FailureKind.TRANSIENT, AutoReconnect.classify("connect timed out", snap(bonded = null)).kind)
    }

    @Test fun aRefusedKeyCountsOnlyWhenRepeatedAndAMissingKeyAtOnce() {
        assertEquals(
            AutoReconnect.Failure(AutoReconnect.FailureKind.INVALID_IF_REPEATED, AutoReconnect.KEY_REFUSED),
            AutoReconnect.classify(handshake, snap()),
        )
        assertEquals(
            AutoReconnect.FailureKind.INVALID_STATE,
            AutoReconnect.classify("arm failed: no valid LTSS - pass ltss=<hex>", snap()).kind,
        )
    }

    @Test fun outOfRangeNeverTurnsItselfOff() {
        val steps = FakeSteps(connectResults = ArrayDeque(List(10) { failure("connect failed: link not established") }))
        val st = run(steps)
        assertEquals(Phase.FAILED, st.phase)
        assertEquals(AutoReconnect.MAX_ATTEMPTS, steps.calls.count { it == "connect" })
        assertFalse(steps.calls.contains("disable"))
        assertTrue(steps.enabled)
        assertEquals("", steps.offReason)
    }

    @Test fun noBondTurnsItselfOffBeforeTouchingThePump() {
        val clock = Clock()
        val steps = FakeSteps(bonded = false)
        val st = run(steps, clock = clock)
        assertEquals(Phase.STOPPED_INVALID, st.phase)
        assertEquals(listOf("disable"), steps.calls)
        assertEquals(AutoReconnect.BOND_LOST, steps.offReason)
        assertFalse(steps.enabled)
        assertTrue(clock.sleeps.isEmpty())
        assertFalse(st.running)
    }

    @Test fun aPairingRequestOnConnectTurnsItselfOff() {
        val steps = FakeSteps(pairingAfterConnect = true)
        val st = run(steps)
        assertEquals(Phase.STOPPED_INVALID, st.phase)
        assertEquals(listOf("connect", "disable"), steps.calls)
        assertEquals(AutoReconnect.PAIRING_ASKED, st.lastError)
    }

    @Test fun aGattAuthRefusalTurnsItselfOff() {
        val steps = FakeSteps(armResults = ArrayDeque(listOf(failure("arm failed: write failed (insufficient authentication: bonding required)"))))
        val st = run(steps)
        assertEquals(Phase.STOPPED_INVALID, st.phase)
        assertEquals(1, steps.calls.count { it == "arm" })
        assertEquals("disable", steps.calls.last())
    }

    @Test fun aKeyRefusedOnceBacksOffAndTwiceTurnsItselfOff() {
        val clock = Clock()
        val steps = FakeSteps(armResults = ArrayDeque(List(10) { failure(handshake) }))
        val st = run(steps, clock = clock)
        assertEquals(Phase.STOPPED_INVALID, st.phase)
        assertEquals(2, steps.calls.count { it == "arm" })
        assertEquals(listOf(AutoReconnect.BACKOFF_MS[0]), clock.sleeps)
        assertEquals(AutoReconnect.KEY_REFUSED, steps.offReason)
        assertEquals(2, st.attempt)
    }

    @Test fun aKeyRefusedOnceThenAcceptedStaysOn() {
        val steps = FakeSteps(armResults = ArrayDeque(listOf(failure(handshake))))
        val st = run(steps)
        assertEquals(Phase.READY, st.phase)
        assertFalse(steps.calls.contains("disable"))
        assertTrue(steps.enabled)
    }

    @Test fun aKeyRefusalSeparatedByATransientFailureIsNotRepeated() {
        val dropped = failure("arm failed: BLE link dropped during the arm handshake")
        val steps = FakeSteps(armResults = ArrayDeque(listOf(failure(handshake), dropped, failure(handshake))))
        val st = run(steps)
        assertEquals(Phase.READY, st.phase)
        assertFalse(steps.calls.contains("disable"))
    }

    @Test fun turnedItselfOffSaysWhyAtTheNextStartUp() {
        val d = AutoReconnect.decide(input(enabled = false, offReason = AutoReconnect.BOND_LOST))
        assertFalse(d.run)
        assertEquals(Phase.OFF, d.phase)
        assertTrue(d.reason.contains("turned itself off"))
        assertTrue(d.reason.contains(AutoReconnect.BOND_LOST))
        // Off by hand: the plain reason.
        assertTrue(AutoReconnect.decide(input(enabled = false)).reason.contains("is off"))
    }

    // ---- connected is not ready: the command path must be proven ------------------------------

    @Test fun connectedAndArmedButHeldReArmsOnTheSameLink() {
        // The bench case: link up, armed, status decoding, but commands unanswered after a restart.
        val steps = FakeSteps(connected = true, acked = true, armed = true, statusSeen = true, pathHeld = true, pathProven = false)
        val st = run(steps, trigger = "rest")
        assertEquals(listOf("rearm", "readiness"), steps.calls)
        assertEquals(Phase.READY, st.phase)
    }

    @Test fun connectedAndArmedButNeverAnsweredProvesThePath() {
        val steps = FakeSteps(connected = true, acked = true, armed = true, statusSeen = true, pathProven = false)
        val st = run(steps, trigger = "ui")
        assertEquals(listOf("prove", "readiness"), steps.calls)
        assertEquals(Phase.READY, st.phase)
    }

    @Test fun aFreshArmIsProvedBeforeReady() {
        val steps = FakeSteps(pathProven = false)
        run(steps)
        assertEquals(listOf("connect", "registration", "arm", "status", "prove", "readiness"), steps.calls)
    }

    @Test fun aReArmThatDoesNotBringAnswersBackStopsWithoutRetrying() {
        val steps = FakeSteps(
            connected = true, acked = true, armed = true, statusSeen = true, pathHeld = true, pathProven = false,
            rearmResults = ArrayDeque(listOf(Result.failure(IllegalStateException("the pump does not answer commands")))),
        )
        val clock = Clock()
        val st = run(steps, trigger = "rest", clock = clock)
        assertEquals(listOf("rearm"), steps.calls)
        assertEquals(Phase.FAILED, st.phase)
        assertTrue(st.lastError!!, st.lastError!!.contains("does not answer"))
        // No back-off: another try would only stack arms on the same link.
        assertTrue(clock.sleeps.isEmpty())
        assertEquals(1, st.attempt)
    }

    @Test fun anUnprovenPathIsNotReportedReady() {
        val steps = FakeSteps(
            connected = true, acked = true, armed = true, statusSeen = true, pathProven = false,
            proveResults = ArrayDeque(listOf(Result.failure(IllegalStateException("no answer")))),
        )
        val st = run(steps, trigger = "ui")
        assertEquals(Phase.FAILED, st.phase)
        assertEquals(listOf("prove"), steps.calls)
        assertTrue(st.detail, st.detail.contains("does not answer commands"))
    }
}
