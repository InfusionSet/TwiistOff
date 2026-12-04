package io.github.infusionset.twiistoff.pump

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Reconnect and re-arm the remembered pump by itself: on app start-up when a previous session exists,
 * and on demand (the Reconnect button, `POST /setup/reconnect`).
 *
 * This is link set-up only. A run connects (bonded address first, a scan only if that fails), records the
 * registration decision for an already-registered pump, arms with the stored key (the arm requests MTU
 * 247 itself), waits for a sealed `pumpStatus`, proves the command path with one read-only command and
 * reads the readiness verdict. A link that is up and armed but whose command path is held (a restart, a
 * command left unanswered) is re-armed on the same link: "connected" is not "ready" until the pump answers. It sends nothing that
 * changes delivery or settings: a running basal, a temp basal or an alarm on the pump is observed, never
 * touched. If the first status shows an unconfigured or unprimed pump, [State.needsSetUp] says so and the
 * app hands over to the set-up wizard.
 *
 * One attempt, then a bounded back-off ([BACKOFF_MS]), and it stops after [MAX_ATTEMPTS]. Pure Kotlin:
 * the steps come from [Steps] (the app's [SetupRunner]), and the clock and sleep are injectable for tests.
 */
class AutoReconnect(
    private val steps: Steps,
    private val scope: CoroutineScope,
    private val clock: () -> Long = System::currentTimeMillis,
    private val sleep: suspend (Long) -> Unit = { delay(it) },
) {

    /** Where a run is. */
    enum class Phase(val label: String, val running: Boolean = false) {
        IDLE("Not started"),
        OFF("Automatic reconnect is off"),
        NO_PREVIOUS_SESSION("No previous session"),
        CONNECTING("Connecting", running = true),
        REGISTRATION("Registration (already registered)", running = true),
        ARMING("Arming with the stored key", running = true),
        AWAITING_STATUS("Waiting for pump status", running = true),
        BACKING_OFF("Waiting before the next try", running = true),
        READY("Reconnected and armed"),
        FAILED("Reconnect failed"),
        STOPPED_INVALID("Turned off: the pump does not match this phone's session"),
        CANCELLED("Stopped"),
    }

    /** The stages a run walks through, in order (shown as a checklist on Connect). */
    enum class Stage(val title: String) {
        CONNECT("Connect to the remembered pump"),
        REGISTRATION("Registration: already registered"),
        ARM("Arm with the stored key (MTU 247)"),
        STATUS("First pump status"),
        READY("Readiness"),
    }

    /** What the start-up decision looks at. */
    data class StartupInput(
        val enabled: Boolean,
        val ltssValid: Boolean,
        val rememberedAddress: String?,
        val permissionsGranted: Boolean,
        val connected: Boolean,
        val armed: Boolean,
        /** Why it turned itself off, when it did. */
        val offReason: String = "",
    )

    /** The start-up decision: run, or why not. */
    data class Decision(val run: Boolean, val phase: Phase, val reason: String)

    /** The live state of the automatic reconnect (serialised in `GET /setup` and `GET /status`). */
    data class State(
        val phase: Phase = Phase.IDLE,
        /** "startup", "ui" or "rest". */
        val trigger: String? = null,
        /** 1-based attempt number of the current or last attempt; 0 before the first. */
        val attempt: Int = 0,
        val maxAttempts: Int = MAX_ATTEMPTS,
        /** Stages finished in the current or last attempt. */
        val stagesDone: Set<Stage> = emptySet(),
        /** The stage running now, null when idle. */
        val stage: Stage? = null,
        /** Plain-language line for the banner and the Connect page. */
        val detail: String = "",
        val lastError: String? = null,
        /** When the next attempt starts (BACKING_OFF only). */
        val nextAttemptAtMs: Long? = null,
        val startedAtMs: Long? = null,
        val finishedAtMs: Long? = null,
        /** The readiness verdict read at the end, e.g. "CAN DELIVER; delivering basal 2.00 U/h". */
        val verdict: String? = null,
        /** The first status showed an unconfigured or unprimed pump: hand over to the set-up wizard. */
        val needsSetUp: Boolean = false,
    ) {
        val running: Boolean get() = phase.running
    }

    /** One run's steps. The app implements these with [SetupRunner] so UI, REST and auto share one path. */
    interface Steps {
        fun snapshot(): Snapshot

        /** Connect to the remembered pump (bonded address first, scanning only if that fails). */
        suspend fun connect(): Result<String>

        /** Record "already registered" for this link (local, no pump I/O). */
        fun acknowledgeRegistration(): Result<String>

        /** Arm with the stored key. */
        suspend fun arm(): Result<String>

        /** Re-arm on the existing link with the stored key and prove the path (the path is held). */
        suspend fun rearm(): Result<String> = Result.success("not needed")

        /** One read-only command must be answered (re-arming once more by itself if it is not). */
        suspend fun provePath(): Result<String> = Result.success("not needed")

        /** Wait for a decoded `pumpStatus`; true when one is in. */
        suspend fun awaitStatus(timeoutMs: Long): Boolean

        /** The readiness verdict (waits for a fresh status; sends nothing). */
        suspend fun readiness(): String

        /** True when the pump status shows it unconfigured or unprimed. */
        fun needsSetUp(): Boolean

        /**
         * The pump no longer matches the stored session: turn the start-up reconnect off with [reason]
         * (kept until the operator turns it back on) and let go of the pump (drop a pending pairing
         * request, disconnect), so a fresh pairing can go ahead.
         */
        fun disableForInvalidState(reason: String)
    }

    data class Snapshot(
        val enabled: Boolean,
        val ltssValid: Boolean,
        val rememberedAddress: String?,
        val permissionsGranted: Boolean,
        val connected: Boolean,
        val registrationAcknowledged: Boolean,
        val armed: Boolean,
        val statusSeen: Boolean,
        /**
         * Whether this phone holds a bond with the pump: for the connected link when connected, else for the
         * remembered pump. Null when it cannot be told (a scanned advertising address Android has not resolved).
         */
        val bonded: Boolean? = true,
        /** The pump asked this phone to pair (a passkey request is waiting). */
        val pairingRequested: Boolean = false,
        /** Why the start-up reconnect turned itself off, when it did; blank otherwise. */
        val offReason: String = "",
        /** The armed session's command path is held (a restart, an unanswered command, a failed re-arm). */
        val pathHeld: Boolean = false,
        /** A command was answered on the armed session. */
        val pathProven: Boolean = true,
    )

    /** How a failed attempt counts. */
    enum class FailureKind {
        /** Out of range, link dropped, discovery slow: retry after the back-off. */
        TRANSIENT,

        /** The pump no longer matches the stored session: stop and turn the start-up reconnect off. */
        INVALID_STATE,

        /** Looks like an invalid state (the stored key was not accepted); invalid when the next try sees it again. */
        INVALID_IF_REPEATED,

        /**
         * The pump does not answer commands after a re-arm (and the one extra re-arm): stop and say so. A
         * retry would only stack more arms on the same link.
         */
        FINAL,
    }

    data class Failure(val kind: FailureKind, val reason: String)

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private var job: Job? = null
    private val lock = Any()

    /** On app start-up: run when a previous session exists and the setting is on. */
    fun onStartup(): Decision {
        val s = steps.snapshot()
        val d = decide(
            StartupInput(s.enabled, s.ltssValid, s.rememberedAddress, s.permissionsGranted, s.connected, s.armed, s.offReason),
        )
        if (d.run) start("startup") else _state.value = State(phase = d.phase, trigger = "startup", detail = d.reason, finishedAtMs = clock())
        return d
    }

    /**
     * Start a run now (the Reconnect button or `POST /setup/reconnect`). A run in progress is left alone;
     * a back-off wait is cut short and a fresh run starts from attempt 1. Works with the setting off: the
     * setting only controls start-up.
     */
    fun start(trigger: String): Result<String> {
        val s = steps.snapshot()
        when {
            s.rememberedAddress.isNullOrBlank() -> return refuse(trigger, Phase.NO_PREVIOUS_SESSION, NO_PUMP)
            !s.ltssValid -> return refuse(trigger, Phase.NO_PREVIOUS_SESSION, NO_KEY)
            !s.permissionsGranted -> return refuse(trigger, Phase.FAILED, NO_PERMISSION)
        }
        synchronized(lock) {
            val cur = _state.value
            if (cur.running && cur.phase != Phase.BACKING_OFF && job?.isActive == true) {
                return Result.success("a reconnect is already running (${cur.phase.label.lowercase()})")
            }
            job?.cancel()
            _state.value = State(phase = Phase.CONNECTING, trigger = trigger, startedAtMs = clock(), detail = "Starting")
            job = scope.launch { run(trigger) }
        }
        return Result.success("reconnect started ($trigger)")
    }

    /** Stop a running reconnect or a pending retry (a manual disconnect, Forget this pump, the setting off). */
    fun cancel(reason: String) {
        synchronized(lock) {
            val wasRunning = _state.value.running
            job?.cancel()
            job = null
            if (wasRunning) {
                _state.value = _state.value.copy(phase = Phase.CANCELLED, stage = null, nextAttemptAtMs = null, detail = reason, finishedAtMs = clock())
            }
        }
    }

    private fun refuse(trigger: String, phase: Phase, reason: String): Result<String> {
        _state.value = State(phase = phase, trigger = trigger, detail = reason, lastError = reason, finishedAtMs = clock())
        return Result.failure(IllegalStateException(reason))
    }

    private suspend fun run(trigger: String) {
        var suspect: Failure? = null
        for (attempt in 1..MAX_ATTEMPTS) {
            _state.value = _state.value.copy(
                phase = Phase.CONNECTING, trigger = trigger, attempt = attempt, stagesDone = emptySet(),
                stage = null, nextAttemptAtMs = null, lastError = null, verdict = null, needsSetUp = false,
            )
            val failure = attemptOnce() ?: return
            val error = failure.reason
            if (failure.kind == FailureKind.FINAL) {
                _state.value = _state.value.copy(
                    phase = Phase.FAILED, stage = null, lastError = error, finishedAtMs = clock(),
                    detail = "Connected, but $error",
                )
                return
            }
            val invalid = when (failure.kind) {
                FailureKind.INVALID_STATE -> true
                FailureKind.INVALID_IF_REPEATED -> suspect?.kind == FailureKind.INVALID_IF_REPEATED
                FailureKind.TRANSIENT, FailureKind.FINAL -> false
            }
            suspect = failure
            if (invalid) {
                steps.disableForInvalidState(error)
                _state.value = _state.value.copy(
                    phase = Phase.STOPPED_INVALID, stage = null, lastError = error, finishedAtMs = clock(),
                    detail = "Automatic reconnect turned itself off: $error. A fresh pairing can go ahead; turn it back on once the pump matches this phone's session.",
                )
                return
            }
            val wait = backoffMs(attempt)
            if (wait == null) {
                _state.value = _state.value.copy(
                    phase = Phase.FAILED, stage = null, lastError = error, finishedAtMs = clock(),
                    detail = "Reconnect failed after $attempt tries: $error",
                )
                return
            }
            _state.value = _state.value.copy(
                phase = Phase.BACKING_OFF, stage = null, lastError = error, nextAttemptAtMs = clock() + wait,
                detail = "Try $attempt of $MAX_ATTEMPTS failed: $error. Next try in ${wait / 1000} s.",
            )
            sleep(wait)
        }
    }

    /** One attempt; null on success, else why it stopped and how that counts. */
    private suspend fun attemptOnce(): Failure? {
        fun failed(error: String?, fallback: String) = classify(error ?: fallback, steps.snapshot())
        var s = steps.snapshot()
        // Before touching the pump: a lost bond on this phone is not something a retry fixes.
        bondProblem(s)?.let { return Failure(FailureKind.INVALID_STATE, it) }
        if (!s.connected) {
            stage(Stage.CONNECT, Phase.CONNECTING, "Connecting to the remembered pump")
            steps.connect().onFailure { return failed(it.message, "connect failed") }
        }
        s = steps.snapshot()
        bondProblem(s)?.let { return Failure(FailureKind.INVALID_STATE, it) }
        done(Stage.CONNECT)
        if (!s.registrationAcknowledged) {
            stage(Stage.REGISTRATION, Phase.REGISTRATION, "Recording the registration step: already registered")
            steps.acknowledgeRegistration().onFailure { return failed(it.message, "registration step refused") }
        }
        done(Stage.REGISTRATION)
        s = steps.snapshot()
        if (!s.armed) {
            stage(Stage.ARM, Phase.ARMING, "Arming with the stored key")
            steps.arm().onFailure { return failed(it.message, "arm failed") }
        } else if (s.pathHeld) {
            // The link is up and armed, but commands are not answered (a restart, an unanswered command):
            // re-arm on this link and prove the path, instead of reporting ready.
            stage(Stage.ARM, Phase.ARMING, "Re-arming on the same link: the pump is not answering commands")
            steps.rearm().onFailure { return Failure(FailureKind.FINAL, "the re-arm did not bring the pump's answers back: ${it.message}") }
        }
        done(Stage.ARM)
        stage(Stage.STATUS, Phase.AWAITING_STATUS, "Waiting for the pump's status")
        if (!steps.snapshot().statusSeen && !steps.awaitStatus(STATUS_TIMEOUT_MS)) {
            return failed(null, "armed, but no pump status arrived within ${STATUS_TIMEOUT_MS / 1000} s")
        }
        done(Stage.STATUS)
        if (!steps.snapshot().pathProven) {
            stage(Stage.READY, Phase.AWAITING_STATUS, "Checking the pump answers commands (one read-only log read)")
            steps.provePath().onFailure { return Failure(FailureKind.FINAL, "the pump does not answer commands: ${it.message}") }
        }
        stage(Stage.READY, Phase.AWAITING_STATUS, "Reading readiness")
        val verdict = steps.readiness()
        val needsSetUp = steps.needsSetUp()
        _state.value = _state.value.copy(
            phase = Phase.READY, stage = null, stagesDone = Stage.entries.toSet(), verdict = verdict,
            needsSetUp = needsSetUp, finishedAtMs = clock(), lastError = null,
            detail = if (needsSetUp) "Reconnected and armed. The pump is not configured or not primed: continue in Set Up." else "Reconnected and armed: $verdict",
        )
        return null
    }

    private fun stage(stage: Stage, phase: Phase, detail: String) {
        _state.value = _state.value.copy(stage = stage, phase = phase, detail = detail)
    }

    private fun done(stage: Stage) {
        _state.value = _state.value.copy(stagesDone = _state.value.stagesDone + stage)
    }

    companion object {
        /** Attempts in one run (the first, then one per back-off wait). */
        const val MAX_ATTEMPTS = 4

        /** Wait after a failed attempt n (1-based); there is no wait after the last. */
        val BACKOFF_MS: List<Long> = listOf(20_000L, 60_000L, 180_000L)

        /** How long an attempt waits for the first `pumpStatus` after arming. */
        const val STATUS_TIMEOUT_MS = 10_000L

        const val NO_PUMP = "no remembered pump: connect and arm once on Connect"
        const val NO_KEY = "no valid pump key (LTSS) stored: use the New phone wizard"
        const val NO_PERMISSION = "Bluetooth permission not granted: open Connect and grant it"

        /**
         * The address to connect to: the bonded device with the remembered address, else the bonded device
         * with the remembered name (the pump's advertising address rotates; the bond holds its identity
         * address), else the remembered address as stored.
         */
        fun pickAddress(rememberedAddress: String, rememberedName: String?, bonded: List<Pair<String, String?>>): String {
            bonded.firstOrNull { it.first.equals(rememberedAddress, ignoreCase = true) }?.let { return it.first }
            if (!rememberedName.isNullOrBlank()) {
                bonded.firstOrNull { it.second == rememberedName }?.let { return it.first }
            }
            return rememberedAddress
        }

        /**
         * True when an armed pump's status shows it unconfigured (configurationState not 0x1FFF) or
         * unprimed (pumpState bit 0x0010 clear): the app hands over to the set-up wizard. Pairing mode
         * clears both.
         */
        fun needsSetUp(s: PumpLink.State): Boolean {
            val ps = s.pumpState ?: return false
            if (!s.armed) return false
            return (s.configurationState != null && s.configurationState != PumpConditions.CONFIGURED) ||
                (ps and PRIMED_BIT) == 0
        }

        /** pumpState bit set once the cassette prime is done. */
        const val PRIMED_BIT = 0x0010

        /**
         * A pump to adopt as remembered when none is (an app that stored its key before it remembered
         * pumps): the one bonded device with a pump-serial-shaped name, only when a valid key is stored and
         * exactly one such device is bonded. Null otherwise.
         */
        fun adoptBonded(ltssValid: Boolean, bonded: List<Pair<String, String?>>): Pair<String, String?>? {
            if (!ltssValid) return null
            val pumps = bonded.filter { (_, name) -> name != null && PUMP_NAME_RE.matches(name) }
            return pumps.singleOrNull()
        }

        /** A pump's advertised name: eight digits and a letter. */
        private val PUMP_NAME_RE = Regex("^\\d{8}[A-Za-z]$")

        const val BOND_LOST = "the pump is no longer bonded with this phone (pairing mode, the bond was removed, or the pump was reset or paired elsewhere)"
        const val PAIRING_ASKED = "the pump asked this phone to pair again: it is in pairing mode or no longer holds this phone's bond"
        const val KEY_REFUSED = "the pump did not accept the stored key twice (it was reset, re-paired or registered elsewhere, or the key is for another pump)"

        /** A bond problem the snapshot already shows, or null. Unknown (null) bond state is not a problem. */
        fun bondProblem(s: Snapshot): String? = when {
            s.pairingRequested -> PAIRING_ASKED
            s.bonded == false -> BOND_LOST
            else -> null
        }

        /**
         * How a failed attempt counts. A bond problem or a missing key turns the start-up reconnect off at once;
         * a refused arm handshake (no status sealed with the stored key) does so when the next try sees it too;
         * everything else (out of range, connect timeout, link drop, slow discovery, no status) is retried after
         * the back-off.
         */
        fun classify(error: String, s: Snapshot): Failure {
            bondProblem(s)?.let { return Failure(FailureKind.INVALID_STATE, it) }
            val e = error.lowercase()
            return when {
                BOND_ERRORS.any { it in e } -> Failure(FailureKind.INVALID_STATE, "$BOND_LOST ($error)")
                "no valid ltss" in e || "no valid key" in e -> Failure(FailureKind.INVALID_STATE, NO_KEY)
                "arm handshake not confirmed" in e -> Failure(FailureKind.INVALID_IF_REPEATED, KEY_REFUSED)
                else -> Failure(FailureKind.TRANSIENT, error)
            }
        }

        /**
         * Failure texts that mean the link has no bond (GATT auth/encryption refusals). The "connect and bond
         * first" gate is not here: a dropped link gives it too, and the snapshot shows a real lost bond.
         */
        private val BOND_ERRORS = listOf(
            "insufficient authentication", "insufficient encryption", "bonding required",
        )

        /** The back-off after failed attempt [attempt] (1-based), or null when the run should stop. */
        fun backoffMs(attempt: Int): Long? =
            if (attempt < 1 || attempt >= MAX_ATTEMPTS) null else BACKOFF_MS.getOrNull(attempt - 1)

        /** The start-up decision (pure). */
        fun decide(input: StartupInput): Decision = when {
            !input.enabled && input.offReason.isNotBlank() ->
                Decision(false, Phase.OFF, "automatic reconnect turned itself off: ${input.offReason}")
            !input.enabled -> Decision(false, Phase.OFF, "automatic reconnect at start-up is off (Connect, Previous session)")
            input.rememberedAddress.isNullOrBlank() -> Decision(false, Phase.NO_PREVIOUS_SESSION, NO_PUMP)
            !input.ltssValid -> Decision(false, Phase.NO_PREVIOUS_SESSION, NO_KEY)
            !input.permissionsGranted -> Decision(false, Phase.FAILED, NO_PERMISSION)
            input.connected && input.armed -> Decision(false, Phase.READY, "already connected and armed")
            else -> Decision(true, Phase.CONNECTING, "previous session found: reconnecting")
        }
    }
}
