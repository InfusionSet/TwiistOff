package com.infusionset.twiistoff.pump

/**
 * Pure pairing + new-cartridge-setup state machine for TwiistOff.
 *
 * No Android or BLE imports on purpose: the Setup screen (`ui/SetupScreen.kt`), the debug REST
 * bridge (`GET /setup`, `POST /setup/...`), and the unit tests all derive stage order, gating and
 * next action from this one file, so the UI and a script cannot disagree about what is allowed.
 *
 * **Stage list / order** (authoritative):
 *
 *   PHYSICAL RESET (cassette off, battery reset -> pump power-cycles, drops its old bond)
 *     -> CONNECT (pump appears late in the scan; GATT discovery; MTU 247)
 *     -> BOND (label PIN; ~7-8 s OS-level pairing)
 *     -> **REGISTRATION (external: done with the official app, outside TwiistOff — the vendor issues
 *        a signed credential blob and key (LTSS) during registration)**
 *     -> ARM (encrypted session: E5332023 notify, key/start-sequence, E533201C/25)
 *     -> SELF_CHECK (pump-driven; pumpStatus byte 15 10->100 %, pumpState 0x0009 during the test)
 *     -> DECLARE_FILL (resetPrime 0x8903, then setStartingCassetteVolume 0x8003; 300 U wire 30 75)
 *     -> PRIME (0x8900; primingStatus 2, primeVolume ramps)
 *     -> STOP_PRIME (0x8901, then primeComplete 0x8902; status 3, pumpState 0x0039)
 *     -> CONFIGURE (write the app's stored settings, all 20, until configurationState = 0x1FFF)
 *     -> START_BASAL (verify 0x800F must answer 01, then startBasal 0x8100)
 *     -> CANNULA_FILL (optional; 0x820A, stop 0x8202)
 *     -> READY.
 *
 * The REGISTRATION stage cannot be driven by TwiistOff (no network): it is shown as an external
 * step (register the pump with the official app first), and it does not block the stages
 * below when the pump is already registered and its LTSS is imported. See docs/using/pairing-and-setup.md.
 */
object PairingFlow {

    /** Stages in execution order. The index is the ordering authority; keep this list canonical. */
    val STAGE_ORDER: List<StepId> = listOf(
        StepId.PUMP_PAIRING_MODE,
        StepId.CONNECT,
        StepId.BOND,
        StepId.REGISTRATION,
        StepId.ARM,
        StepId.SELF_CHECK,
        StepId.DECLARE_FILL,
        StepId.PRIME,
        StepId.STOP_PRIME,
        StepId.CONFIGURE,
        StepId.START_BASAL,
        StepId.CANNULA_FILL,
        StepId.READY,
    )

    /** Stages of a full pairing + new-cartridge setup session, in order. */
    enum class StepId(val label: String, val optional: Boolean = false, val external: Boolean = false) {
        PUMP_PAIRING_MODE("Physical reset into pairing mode"),
        CONNECT("Scan and connect"),
        BOND("Bond with the label PIN"),
        REGISTRATION("Registration / replacement blob (official app + cloud)", external = true),
        ARM("Arm the channel with the LTSS"),
        SELF_CHECK("Pump self-check"),
        DECLARE_FILL("Cassette Fill Volume"),
        PRIME("Prime"),
        STOP_PRIME("Stop Prime"),
        CONFIGURE("Configure pump"),
        START_BASAL("Start Basal"),
        CANNULA_FILL("Fill Cannula (optional)", optional = true),
        READY("Ready"),
    }

    /** A drivable action with an identical meaning in the UI and over REST. */
    enum class Action(val claimedStage: StepId) {
        SCAN(StepId.CONNECT),
        CONNECT(StepId.CONNECT),
        BOND(StepId.BOND),
        REGISTRATION_DETECT(StepId.REGISTRATION),
        REGISTRATION_ACK(StepId.REGISTRATION),
        ARM(StepId.ARM),
        SELF_CHECK(StepId.SELF_CHECK),
        FILL(StepId.DECLARE_FILL),
        PRIME(StepId.PRIME),
        STOP_PRIME(StepId.STOP_PRIME),
        PRIME_COMPLETE(StepId.STOP_PRIME),
        CONFIGURE(StepId.CONFIGURE),
        BASAL(StepId.START_BASAL),
        CANNULA_FILL(StepId.CANNULA_FILL),
        STOP_CANNULA_FILL(StepId.CANNULA_FILL),
        IMPORT_BLOB(StepId.ARM),
        WRITE_BLOB(StepId.ARM),
    }

    /**
     * What the pump's stored replacement blob says about its registration state. Detected by reading
     * `e5332027` notifications and looking at the packet-255 status byte: `0x00` = a stored blob
     * exists (registered), `0x09`/`0x0A` = no blob / fresh pump (it must be registered with the
     * official app first; see docs/using/pairing-and-setup.md §7).
     */
    enum class RegistrationState {
        UNKNOWN,
        REGISTERED,
        FRESH,
        READ_FAILED,
    }

    /** Map the packet-255 status byte from the stored-blob readback to a registration state. */
    fun classifyRegistrationStatus(statusCode: Int?): RegistrationState = when (statusCode) {
        0x00 -> RegistrationState.REGISTERED
        0x09, 0x0A -> RegistrationState.FRESH
        null -> RegistrationState.READ_FAILED
        else -> RegistrationState.UNKNOWN
    }

    /** Wizard grouping: one screen per group, in order. A group's controls are the only ones shown. */
    val WIZARD_GROUPS: List<List<StepId>> = listOf(
        listOf(StepId.PUMP_PAIRING_MODE, StepId.CONNECT),
        listOf(StepId.BOND),
        listOf(StepId.REGISTRATION),
        listOf(StepId.ARM),
        listOf(StepId.SELF_CHECK),
        listOf(StepId.DECLARE_FILL),
        listOf(StepId.PRIME, StepId.STOP_PRIME),
        listOf(StepId.CONFIGURE),
        listOf(StepId.START_BASAL),
        listOf(StepId.CANNULA_FILL),
        listOf(StepId.READY),
    )

    /** Total number of wizard screens (stable numbering for "step n of N"). */
    val WIZARD_STEP_COUNT: Int get() = WIZARD_GROUPS.size

    /** 1-based wizard screen number for a stage. */
    fun wizardStepNumber(stage: StepId): Int =
        WIZARD_GROUPS.indexOfFirst { stage in it }.let { if (it < 0) WIZARD_GROUPS.size else it + 1 }

    enum class StepState {
        /** Satisfied by the current state. */
        DONE,

        /** The operator's next action. */
        NEXT,

        /** Cannot proceed until something else is entered/fixed/waited on (reason in [Step.detail]). */
        BLOCKED,

        /** Not reachable yet because an earlier step is outstanding (or optional, not taken). */
        TODO,
    }

    /**
     * Everything [plan] needs. Connection/bond/session state comes from the existing managers; the
     * post-arm fields come from `pumpStatus` (byte 15 self-test %, byte 79 priming, bytes 42-43 basal
     * rate, bytes 22-23 cassette volume) plus app-tracked flags for commands this app sent.
     */
    data class Input(
        val connected: Boolean = false,
        val bonded: Boolean = false,
        val bonding: Boolean = false,
        val armed: Boolean = false,
        val mtu: Int? = null,
        /** True when an LTSS has been stored in prefs (the value itself is never exposed here). */
        val ltssStored: Boolean = false,
        /** True when that stored/entered LTSS is a valid 16- or 32-byte hex value. */
        val ltssValid: Boolean = false,
        /** True once a `pumpStatus` frame sealed with the session keys has decoded. */
        val pumpStatusSeen: Boolean = false,
        /** `pumpStatus` bytes 0-1: u16 pumpState (0x0009 during self-test, 0x0029/0x0039 in setup, 0x007B ready). */
        val pumpStateRaw: Int? = null,
        /** `pumpStatus` byte 15: startup self-test percent (null until a status arrives). */
        val selfTestPercent: Int? = null,
        /** `pumpStatus` byte 79: `ProtocolStatus.PRIMING_STATUS` index. */
        val primingStatus: Int? = null,
        /** `pumpStatus` bytes 42-43: current basal rate in 0.01 U/h. */
        val basalRateUe2: Int? = null,
        /** Basal running from `therapyState` ([TherapyState.basalRunning]); null = fall back to rate > 0. */
        val basalRunning: Boolean? = null,
        /** `pumpStatus` bytes 80-81: prime volume delivered so far, 0.01 U (live prime display). */
        val primeVolumeUe2: Int? = null,
        /** `pumpStatus` bytes 22-23: volume remaining in the cassette, 0.01 U (observable only). */
        val cassetteVolumeUe2: Int? = null,
        /** Registration state detected from the stored-blob readback (`e5332027`, status byte). */
        val registrationState: RegistrationState = RegistrationState.UNKNOWN,
        /** App-tracked: the operator chose skip / confirmed registration on the wizard step. */
        val registrationAcknowledged: Boolean = false,
        /** App-tracked: fill volume declared this session via 0x8003 (0.01 U), null if not sent. */
        val fillDeclaredUe2: Int? = null,
        /** App-tracked: 0x8900 startCassettePrime was accepted this session. */
        val primingStarted: Boolean = false,
        /** App-tracked: 0x8901 stopPrime was accepted this session. */
        val primingStopped: Boolean = false,
        /** App-tracked: 0x8902 primeComplete was sent (after the operator confirmed drops formed). */
        val primeCompleted: Boolean = false,
        /** App-tracked: 0x8100 startBasal was accepted this session. */
        val basalStartSent: Boolean = false,
        /** App-tracked: a verifyTherapySettings attempt answered 00 (settings mismatch detour). */
        val therapyVerifyMismatch: Boolean = false,
        /** App-tracked: cannula fill started/stopped or deliberately skipped this session. */
        val cannulaFillHandled: Boolean = false,
        /** True when a valid replacement blob is stored/available (for the write-blob gate). */
        val blobAvailable: Boolean = false,
        /** `pumpStatus` bytes 86-89 `configurationState`; `0x1FFF` = every setting written. Null until seen. */
        val configurationState: Long? = null,
        /** App-tracked: the last verifyTherapySettings answered 01 (true), 00 (false), or none yet (null). */
        val lastVerifyMatch: Boolean? = null,
        /** App-tracked: a "Configure pump" run is in progress or ended with failed writes (its summary). */
        val configureFailures: Int = 0,
        /**
         * App-tracked: the operator started a **new-cassette** set-up (or a cassette change). While true the
         * fill and prime stages need this app's own commands; the old cassette's "prime done" bit is not
         * taken as done. While false the stages are read from the pump's state, so the wizard resumes
         * where the pump is after an app restart or a re-arm.
         */
        val newCassette: Boolean = false,
    ) {
        /** `pumpState` bit `0x0010` prime done. */
        val primeDoneBit: Boolean get() = pumpStateRaw != null && pumpStateRaw and 0x0010 != 0

        /** `pumpState` bit `0x0008` cassette attached. */
        val cassetteAttached: Boolean get() = pumpStateRaw != null && pumpStateRaw and 0x0008 != 0

        /** `pumpState` bit `0x0400` cassette-change mode. */
        val changeMode: Boolean get() = pumpStateRaw != null && pumpStateRaw and 0x0400 != 0

        /** Every setting written (`configurationState` = `0x1FFF`). */
        val configured: Boolean get() = configurationState == 0x1FFFL

        /** The pump's state says the cassette is filled and primed (only trusted outside a new-cassette set-up). */
        val pumpSaysPrimed: Boolean get() = !newCassette && primeDoneBit

        /** Fill declared: by this app this session, or (outside a new-cassette set-up) the cassette is primed. */
        val fillDone: Boolean get() = fillDeclaredUe2 != null || pumpSaysPrimed

        /** Prime started by this app, or the pump says primed. */
        val primeStartedOrDone: Boolean get() = primingStarted || pumpSaysPrimed || primingStatus in setOf(2, 3, 5)

        /** Prime completed by this app, or the pump says primed. */
        val primeDone: Boolean get() = primeCompleted || pumpSaysPrimed || (primingStarted && primeDoneBit)
    }

    data class Step(
        val id: StepId,
        val title: String,
        val state: StepState,
        val detail: String,
        /** Optional steps never block [Plan.complete] or [Plan.next]. */
        val optional: Boolean = false,
        /** External steps require the official app/cloud and are never executable here. */
        val external: Boolean = false,
    )

    /** Result of asking whether one [Action] may run now. */
    data class Gate(
        /** True when the action may be executed (or is already satisfied / idempotent-safe). */
        val allowed: Boolean,
        /** True when the action's claimed stage is already DONE (safe no-op / re-assert). */
        val alreadyDone: Boolean,
        val stage: StepId,
        /** Human-readable reason when [allowed] is false, or context when allowed. */
        val reason: String,
    )

    data class Plan(val steps: List<Step>) {
        /**
         * The step the operator should act on now: the first non-optional stage that is NEXT/BLOCKED.
         * Includes the external REGISTRATION step on purpose — the wizard must pause there and make
         * the operator choose (skip when already registered / register via the official app); it is
         * never silently skipped.
         */
        val next: Step? get() = steps.firstOrNull {
            !it.optional && (it.state == StepState.NEXT || it.state == StepState.BLOCKED)
        }

        /** Current stage: the next actionable stage, else READY (complete) or the first incomplete. */
        val currentStage: StepId
            get() = (next ?: steps.last()).id

        val complete: Boolean get() = steps.filter { !it.optional }.all { it.state == StepState.DONE }

        val nextAction: String get() = when {
            complete -> "Ready: bonded, armed, self-checked, fill declared, priming completed and basal started."
            next == null -> "No next step computed."
            next!!.state == StepState.BLOCKED -> "${next!!.title}: ${next!!.detail}"
            else -> next!!.detail
        }

        fun stateOf(id: StepId): StepState = steps.first { it.id == id }.state

        fun stepOf(id: StepId): Step = steps.first { it.id == id }

        /** 1-based wizard screen number for the current stage. */
        fun wizardStep(): Int = wizardStepNumber(currentStage)

        /** Progress across required stages; optional stages are excluded. */
        fun progress(): Pair<Int, Int> {
            val required = steps.filter { !it.optional }
            return required.count { it.state == StepState.DONE } to required.size
        }
    }

    /** ATT MTU the pump's arm write requires (see `MtuPolicy.REQUIRED`). */
    const val REQUIRED_MTU = 247

    /** Wire encoding of a 300 U cassette declaration: u16 LE 0x7530 -> bytes `30 75`. */
    const val FILL_300U_UE2 = 30000

    /** Default cannula fill 0.70 U in hundredths. */
    const val CANNULA_FILL_DEFAULT_UE2 = 70

    /** `ProtocolStatus.PRIMING_STATUS` indexes that mean the pump is physically priming. */
    private val PRIMING_ACTIVE = setOf(2, 5)

    /** `PrimingStatus` 3 `primingInactiveMinVolumeMet`: stopped with enough volume; prime complete is accepted. */
    const val PRIMING_MIN_VOLUME_MET = 3

    /** The pump reports 10 U less than the declared fill (300 U declared reads as 290 U). */
    const val FILL_DISPLAY_OFFSET_UE2 = 1000

    fun plan(input: Input): Plan = Plan(
        listOf(
            pairingModeStep(input),
            connectStep(input),
            bondStep(input),
            registrationStep(input),
            armStep(input),
            selfCheckStep(input),
            declareFillStep(input),
            primeStep(input),
            stopPrimeStep(input),
            configureStep(input),
            startBasalStep(input),
            cannulaFillStep(input),
            readyStep(input),
        ),
    )

    /**
     * Decide whether [action] may run now, using the same plan the operator sees. This is the
     * single ordering rule for the UI and the REST bridge: a later stage is refused with the
     * blocked stage's own reason; an already-satisfied stage is a safe no-op.
     */
    fun gate(input: Input, action: Action): Gate {
        val plan = plan(input)
        val stage = action.claimedStage
        val state = plan.stateOf(stage)

        // Registration is a paused wizard step (external action, user decision). The two actions are
        // read-only detection and the operator's explicit skip/confirm choice — never a silent skip.
        if (action == Action.REGISTRATION_DETECT) {
            return if (input.connected && input.bonded) {
                Gate(
                    true,
                    false,
                    stage,
                    "reads the pump's stored replacement blob on e5332027 (notify, packet-255 status): " +
                        "0x00 = already registered, 0x09/0x0A = fresh pump. Read-only.",
                )
            } else {
                Gate(false, false, stage, "connect and bond first - registration detection reads the stored blob over the bonded link")
            }
        }
        if (action == Action.REGISTRATION_ACK) {
            return when {
                input.registrationAcknowledged ->
                    Gate(true, true, stage, "registration step already acknowledged")
                !input.connected || !input.bonded ->
                    Gate(false, false, stage, "connect and bond first before deciding the registration step")
                else ->
                    Gate(true, false, stage, "acknowledge the operator's choice (skip when already registered, or confirm the official app registered it)")
            }
        }

        // Prime has two separate operator-driven sub-steps: stop (0x8901) and, after the operator
        // confirms drops formed, complete (0x8902). Keep their gates distinct.
        if (action == Action.STOP_PRIME) {
            // A stop is never refused while the pump is priming, whoever started the prime.
            return when {
                primingActive(input) && input.armed -> Gate(true, false, stage, "stop the cassette prime now (0x8901)")
                input.primeDone -> Gate(true, true, stage, "prime already completed")
                input.primingStopped -> Gate(true, true, stage, "prime already stopped - confirm drops and use prime-complete")
                !input.primingStarted -> Gate(false, false, stage, "prime has not been started (0x8900)")
                else -> Gate(true, false, stage, "stop the cassette prime now (0x8901)")
            }
        }
        if (action == Action.PRIME_COMPLETE) {
            return when {
                input.primeDone -> Gate(true, true, stage, "prime already completed (0x8902)")
                primingActive(input) -> Gate(false, false, stage, "the prime is still running - stop it first when drops form")
                input.primingStatus != PRIMING_MIN_VOLUME_MET ->
                    Gate(
                        false, false, stage,
                        "prime complete is accepted only at priming state 3 (stopped, minimum volume met); the pump reports " +
                            (input.primingStatus?.let { "state $it (" + com.infusionset.twiistoff.protocol.ProtocolStatus.PRIMING_STATUS.getOrElse(it) { "?" } + ")" } ?: "no priming state") +
                            " - prime more until drops form",
                    )
                else -> Gate(true, false, stage, "drops formed at the cannula and the minimum volume is met - send primeComplete 0x8902")
            }
        }
        if (action == Action.CONFIGURE) {
            return when {
                !input.armed -> Gate(false, false, stage, "not armed - arm the session first")
                !input.pumpStatusSeen -> Gate(false, false, stage, "no pump status yet")
                input.changeMode -> Gate(false, false, stage, "the pump is in cassette-change mode (0x0400); it takes settings again after it restarts")
                primingActive(input) -> Gate(false, false, stage, "the pump is priming - stop the prime first")
                else -> Gate(
                    true,
                    input.configured && input.lastVerifyMatch == true,
                    stage,
                    "writes this app's stored settings (all 20) and re-verifies; allowed whenever armed",
                )
            }
        }

        // Safety exception: stopping a fill is allowed whenever the session is armed (stop paths are
        // never blocked by ordering, exactly like the delivery STOP buttons).
        if (action == Action.STOP_CANNULA_FILL) {
            return if (input.armed) {
                Gate(true, state == StepState.DONE, stage, "stop is always allowed on an armed session")
            } else {
                Gate(false, false, stage, "not armed - arm the channel before sending stop commands")
            }
        }

        // Actions whose own precondition is orthogonal to the stage being DONE: check them first so
        // "the stage is done" cannot hide a missing input.
        if (action == Action.WRITE_BLOB) {
            return when {
                !input.armed -> Gate(false, false, stage, "not armed - the confirmed blob write needs an armed session")
                !input.blobAvailable -> Gate(false, false, stage, "no valid blob stored - POST /setup/blob?confirm=true first")
                else -> Gate(true, false, stage, "armed and a valid blob is stored; the pump write keeps its two-step confirm")
            }
        }
        if (action == Action.IMPORT_BLOB) {
            // Local only (no pump I/O), so it is always safe; the blob endpoint validates the bytes.
            return Gate(true, false, stage, "import is local to the app - no pump I/O")
        }
        if (action == Action.SELF_CHECK) {
            return if (input.armed) {
                Gate(true, state == StepState.DONE, stage, "observing pumpStatus (byte 15 / byte 79); no command is sent")
            } else {
                Gate(false, false, stage, "not armed - self-check is observed from the sealed status stream")
            }
        }

        if (action == Action.PRIME && input.armed && input.primingStopped && !input.primeDone &&
            !primingActive(input) && input.fillDone
        ) {
            return Gate(true, false, stage, "prime more: starts the prime again (0x8900); stop it when drops form")
        }

        if (state == StepState.DONE) {
            return Gate(true, true, stage, "already done: ${plan.stepOf(stage).title}")
        }

        // Walk the canonical order: every earlier non-optional stage must be DONE. The physical
        // pairing-mode stage is instructional (the operator does it, then connects), so it is NOT a
        // gate — CONNECT being DONE is what proves it happened. Scanning/connecting themselves are
        // how the operator escapes the pre-connection state, so they must never be gated on it.
        val index = STAGE_ORDER.indexOf(stage)
        val earlierBlocked = STAGE_ORDER.take(index)
            .filter { !it.optional && it != StepId.PUMP_PAIRING_MODE }
            .mapNotNull { id ->
                val s = plan.stateOf(id)
                if (s == StepState.DONE) null else plan.stepOf(id)
            }
        if (earlierBlocked.isNotEmpty()) {
            val first = earlierBlocked.first()
            return Gate(
                false,
                false,
                stage,
                "blocked by earlier stage ${first.id.name}: " + when (first.state) {
                    StepState.BLOCKED -> first.detail
                    else -> first.title + " — " + first.detail
                },
            )
        }

        // The stage's own preconditions (BLOCKED means a required input/session state is missing).
        if (state == StepState.BLOCKED) {
            return Gate(false, false, stage, plan.stepOf(stage).detail)
        }

        // A few actions need inputs beyond the stage state.
        return when (action) {
            Action.ARM -> if (input.ltssValid) {
                Gate(true, false, stage, plan.stepOf(stage).detail)
            } else {
                Gate(false, false, stage, "no valid LTSS - POST /setup/arm with ltss=<hex> or enter it in Setup")
            }
            else -> Gate(true, false, stage, plan.stepOf(stage).detail)
        }
    }

    private fun pairingModeStep(input: Input): Step {
        val detail = if (input.connected) {
            "Pump connected — it was in an advertising window after the physical reset."
        } else {
            "Put the pump into pairing mode (physical reset): remove the cassette, then remove/reinsert " +
                "the battery to clear the pump's normal running state; the pump boots into its " +
                "pairing/onboarding state and advertises. A plain button hold only opens an advertising " +
                "window later — the full setup starts with the cassette-off battery reset."
        }
        return Step(
            StepId.PUMP_PAIRING_MODE,
            "Physically reset the pump into pairing mode",
            if (input.connected) StepState.DONE else StepState.NEXT,
            detail,
        )
    }

    private fun connectStep(input: Input): Step {
        val detail = when {
            input.connected -> "Connected${input.mtu?.let { " (MTU ${it})" } ?: ""}."
            else -> "Start a scan, then connect to the pump (serial-shaped name and/or company ID 0x026B). Its address rotates; lock by name."
        }
        return Step(
            StepId.CONNECT,
            "Scan for the pump and connect",
            if (input.connected) StepState.DONE else StepState.TODO,
            detail,
        )
    }

    private fun bondStep(input: Input): Step {
        val state = when {
            input.bonded -> StepState.DONE
            !input.connected -> StepState.TODO
            input.bonding -> StepState.TODO
            else -> StepState.NEXT
        }
        val detail = when {
            input.bonded -> "Bonded (LE Secure Connections, Passkey Entry)."
            !input.connected -> "Connect first; bonding runs on the live link."
            input.bonding -> "Bonding in progress — enter the 6-digit PIN from the pump label if the passkey dialog is showing."
            else -> "Bond with the 6-digit PIN printed on the pump label. The pump may refuse a second bond until the old phone/app bond is removed."
        }
        return Step(StepId.BOND, "Bond with the label PIN", state, detail)
    }

    private fun registrationStep(input: Input): Step {
        val state = when {
            input.registrationAcknowledged || input.armed -> StepState.DONE
            !input.connected || !input.bonded -> StepState.TODO
            else -> StepState.NEXT
        }
        val detected = when (input.registrationState) {
            RegistrationState.REGISTERED -> "Detected: the pump reports a stored replacement blob (status 0x00) — it is ALREADY REGISTERED. Default: skip this step."
            RegistrationState.FRESH -> "Detected: NO stored blob (status 0x09/0x0A) — this pump is FRESH and must be registered by the official app + cloud before it can be used. TwiistOff cannot do this."
            RegistrationState.READ_FAILED -> "Could not read the stored blob (no reply from e5332027 within the timeout). Try Detect again; the pump must be bonded and in its setup/registration connection. If you already registered it, continue."
            RegistrationState.UNKNOWN -> "Registration state not detected yet. Tap Detect (read-only: reads the stored blob on e5332027 and its packet-255 status)."
        }
        val detail = if (input.armed) "Armed with this pump's key, so the pump is registered." else detected + "\n\n" +
            "This step intentionally pauses: choose Skip when the pump is already registered (the normal case for an " +
            "already-paired pump), or register it with the official app first for a fresh pump, then continue. " +
            "Registration happens outside TwiistOff: the vendor issues a signed credential blob and key (LTSS) for " +
            "this pump. Never silently skipped: " +
            "the wizard needs your choice. See docs/using/pairing-and-setup.md §7."
        return Step(
            StepId.REGISTRATION,
            "Registration / replacement blob (official app + cloud)",
            state,
            detail,
            external = true,
        )
    }

    private fun armStep(input: Input): Step {
        val state = when {
            input.armed -> StepState.DONE
            !input.connected || !input.bonded -> StepState.TODO
            !input.ltssValid -> StepState.BLOCKED
            else -> StepState.NEXT
        }
        val detail = when {
            input.armed -> "Channel armed — the pump accepts sealed commands."
            !input.connected || !input.bonded -> "Bond first; arming runs over the bonded link."
            !input.ltssStored -> "No LTSS stored. Enter the 16-byte (32 hex chars) LTSS for THIS pump. It is established when the pump is registered with its official app; TwiistOff does not fetch it."
            !input.ltssValid -> "The stored LTSS is not 16 or 32 bytes of hex. Correct it before arming."
            else -> "Arm: TwiistOff requests ATT MTU ${REQUIRED_MTU}, reads the session salt and start sequence, writes the arm byte and waits for a sealed pumpStatus frame."
        }
        return Step(StepId.ARM, "Arm the channel with the pump's LTSS", state, detail)
    }

    private fun selfCheckStep(input: Input): Step {
        val passed = (input.selfTestPercent != null && input.selfTestPercent >= 100) ||
            (input.pumpStateRaw != null && input.pumpStateRaw and 0x0020 != 0)
        val state = when {
            !input.armed -> StepState.TODO
            passed && (input.cassetteAttached || input.pumpStateRaw == null) -> StepState.DONE
            else -> StepState.NEXT
        }
        val detail = when {
            !input.armed -> "Available once the channel is armed and pumpStatus is decoding."
            state == StepState.DONE ->
                "Cassette attached and the pump's self-test passed (100%%; pumpState 0x%04X).".format(input.pumpStateRaw ?: 0x0029)
            input.selfTestPercent == null ->
                "Waiting for pumpStatus. Attach the cassette: the pump starts its self-test by itself when it detects " +
                    "a cassette (it beeps; about 10 s, pumpState 0x0009 while it runs). TwiistOff sends nothing here."
            input.selfTestPercent < 100 ->
                "Pump self-test running: ${input.selfTestPercent}%" + (input.pumpStateRaw?.let { " (pumpState 0x%04X)".format(it) } ?: "") +
                    ". The pump may beep; wait for 100%."
            input.changeMode ->
                "The pump is in cassette-change mode (0x0400): it does not self-test a cassette until it restarts. " +
                    "Use the cassette-change recovery (reset the alarm or change the battery)."
            else ->
                "No cassette detected. Attach the cassette firmly: the pump starts its self-test by itself when it " +
                    "detects one."
        }
        return Step(StepId.SELF_CHECK, "Attach the cassette (pump self-test)", state, detail)
    }

    private fun declareFillStep(input: Input): Step {
        val state = when {
            input.fillDone -> StepState.DONE
            !input.armed || !selfTestPassed(input) -> StepState.TODO
            else -> StepState.NEXT
        }
        val reported = input.cassetteVolumeUe2?.takeIf { it > 0 }
            ?.let { " The pump reports %.2f U in the cassette now.".format(it / 100.0) } ?: ""
        val detail = when {
            input.fillDeclaredUe2 != null ->
                "Fill declared: %.2f U (0x8003). The pump shows %.2f U: it reports 10 U less than the declared fill.".format(
                    input.fillDeclaredUe2 / 100.0,
                    (input.fillDeclaredUe2 - FILL_DISPLAY_OFFSET_UE2).coerceAtLeast(0) / 100.0,
                )
            input.fillDone -> "The pump reports this cassette filled and primed." + reported
            !input.armed -> "Arm first; the fill declaration is a sealed therapy command."
            !selfTestPassed(input) -> "Attach the cassette and wait for the self-test first."
            else ->
                "Fill the cassette, then declare how much you put in (default 300 U). TwiistOff sends resetPrime 0x8903 " +
                    "then setStartingCassetteVolume 0x8003 (300 U = wire 30 75). The pump cannot measure the fill: it " +
                    "counts down from this number, and it shows 10 U less than you declare (300 U shows as 290 U)." + reported
        }
        return Step(StepId.DECLARE_FILL, "Fill: declare the cassette volume", state, detail)
    }

    private fun primingActive(input: Input): Boolean = input.primingStatus in PRIMING_ACTIVE

    private fun selfTestPassed(input: Input): Boolean =
        (input.selfTestPercent != null && input.selfTestPercent >= 100) || (input.pumpStateRaw != null && input.pumpStateRaw and 0x0020 != 0)

    private fun primeStep(input: Input): Step {
        val state = when {
            input.primeStartedOrDone -> StepState.DONE
            !input.armed || !input.fillDone -> StepState.TODO
            else -> StepState.NEXT
        }
        val live = input.primeVolumeUe2?.let { " Primed so far: %.2f U.".format(it / 100.0) } ?: ""
        val detail = when {
            input.pumpSaysPrimed && !input.primingStarted -> "The pump reports this cassette primed (pumpState 0x0010)."
            input.primeStartedOrDone ->
                "Priming (0x8900): watch the tubing and the volume; press DROPS - STOP as soon as drops form at the " +
                    "cannula end." + live
            !input.armed -> "Arm first."
            !input.fillDone -> "Declare the fill before priming."
            else ->
                "Hold the tubing end over a tissue, then Start prime (startCassettePrime 0x8900). The prime runs until you stop it (about 0.35 U " +
                    "per second); the next step shows the live volume and the DROPS - STOP button."
        }
        return Step(StepId.PRIME, "Prime", state, detail)
    }

    private fun stopPrimeStep(input: Input): Step {
        val state = when {
            input.primeDone -> StepState.DONE
            input.primeStartedOrDone -> StepState.NEXT
            else -> StepState.TODO
        }
        val detail = when {
            input.primeDone -> "Prime complete (0x8902): pumpState carries prime done (0x0010)."
            !input.primeStartedOrDone -> "Start the prime first."
            primingActive(input) ->
                "Press DROPS - STOP when drops form at the cannula end (stopPrime 0x8901)." +
                    (input.primeVolumeUe2?.let { " Primed so far: %.2f U.".format(it / 100.0) } ?: "")
            input.primingStatus == PRIMING_MIN_VOLUME_MET ->
                "Stopped with the minimum volume met (priming state 3). Did drops form at the cannula end? Yes: " +
                    "Prime complete (0x8902). No: Prime more."
            input.primingStatus == 1 ->
                "Stopped before the pump's minimum prime volume (priming state 1). Prime more; Prime complete " +
                    "is accepted only at priming state 3."
            else -> "Prime stopped. Prime more, or confirm Prime complete once the pump reports priming state 3."
        }
        return Step(StepId.STOP_PRIME, "Drops - stop, then prime complete", state, detail)
    }

    private fun configureStep(input: Input): Step {
        val state = when {
            input.configured && input.lastVerifyMatch != false && input.configureFailures == 0 -> StepState.DONE
            !input.armed || !input.pumpStatusSeen -> StepState.TODO
            input.changeMode -> StepState.BLOCKED
            else -> StepState.NEXT
        }
        val cfg = input.configurationState?.let { "configurationState 0x%04X".format(it) } ?: "configurationState not reported yet"
        val detail = when {
            state == StepState.DONE ->
                "Configured ($cfg)" + if (input.lastVerifyMatch == true) "; verify answered 01 (the pump holds this app's settings)." else "."
            !input.armed || !input.pumpStatusSeen -> "Arm first and wait for the pump status."
            input.changeMode -> "The pump is in cassette-change mode; it takes settings after it restarts."
            input.configured && input.lastVerifyMatch == false ->
                "The pump is configured ($cfg) but verify answered 00: its settings differ from this app's. Rewrite " +
                    "this app's settings to the pump (Configure), or import the settings this pump was configured with."
            input.configureFailures > 0 ->
                "The last Configure had ${input.configureFailures} refused write(s). Fix the value(s) and Configure again."
            else ->
                "The pump is not configured ($cfg). Configure writes this app's stored settings, all 20, in order, " +
                    "then re-verifies. Pairing mode clears the pump's settings, so this runs after every pairing."
        }
        return Step(StepId.CONFIGURE, "Configure pump", state, detail)
    }

    private fun startBasalStep(input: Input): Step {
        val delivering = input.basalRunning ?: ((input.basalRateUe2 ?: 0) > 0)
        val state = when {
            input.basalStartSent || delivering -> StepState.DONE
            !input.armed || !input.primeDone -> StepState.TODO
            !input.configured || input.lastVerifyMatch == false -> StepState.TODO
            else -> StepState.NEXT
        }
        val detail = when {
            input.basalStartSent || delivering ->
                "Basal running" + (input.basalRateUe2?.let { " (%.2f U/h)".format(it / 100.0) } ?: "") +
                    (input.pumpStateRaw?.let { "; pumpState 0x%04X".format(it) } ?: "") + "."
            !input.armed -> "Arm first."
            !input.primeDone -> "Complete the prime first."
            !input.configured || input.lastVerifyMatch == false -> "Configure the pump first."
            else ->
                "Verify (0x800F must answer 01) and start basal (0x8100) at the rate you choose: the app writes that " +
                    "rate as the basal pattern first when it differs. Delivery-affecting: bench, saline only."
        }
        return Step(StepId.START_BASAL, "Verify and start basal", state, detail)
    }

    private fun cannulaFillStep(input: Input): Step {
        val state = if (input.cannulaFillHandled) StepState.DONE else StepState.TODO
        return Step(
            StepId.CANNULA_FILL,
            "Fill Cannula (optional)",
            state,
            "Optional (after basal): fill the cannula of a newly inserted infusion set with startCannulaFill " +
                "0x820A (0.70 U = wire 46 00, reason 00); stop with stopCannulaFillBolus 0x8202. Skip it on the " +
                "bench when no set is attached.",
            optional = true,
        )
    }

    private fun readyStep(input: Input): Step {
        val done = input.basalStartSent || (input.basalRunning ?: ((input.basalRateUe2 ?: 0) > 0))
        return Step(
            StepId.READY,
            "Ready",
            if (done) StepState.DONE else StepState.TODO,
            if (done) {
                "Set-up complete: cassette attached and self-tested, filled, primed, pump configured and basal running. " +
                    "Confirm the rate in the next status."
            } else {
                "Available once basal is running."
            },
        )
    }

    // ---- Display helpers ----------------------------------------------------------------------

    fun primingActiveForDisplay(status: Int?): Boolean = status in PRIMING_ACTIVE

    // ---- LTSS / blob input helpers ------------------------------------------------------------

    /** Strip separators and an optional `0x` prefix; uppercase the remaining hex. */
    fun normalizeHex(raw: String): String =
        raw.trim()
            .removePrefix("0x").removePrefix("0X")
            .replace(Regex("[\\s,:_-]"), "")
            .uppercase()

    /** The pump accepts a 16- or 32-byte LTSS; that is 32 or 64 hex characters. */
    fun ltssHexValid(raw: String): Boolean {
        val s = normalizeHex(raw)
        return (s.length == 32 || s.length == 64) && s.all { it in "0123456789ABCDEF" }
    }

    /** Human-readable reason an LTSS is rejected, or null when it is acceptable/empty. */
    fun ltssHexProblem(raw: String): String? {
        if (raw.isBlank()) return null
        val s = normalizeHex(raw)
        if (s.any { it !in "0123456789ABCDEF" }) return "LTSS contains non-hex characters"
        return when (s.length) {
            32, 64 -> null
            else -> "LTSS is ${s.length} hex characters; 32 (16 bytes) or 64 (32 bytes) expected"
        }
    }

    // ---- Provisioning (replacement blob) plan -------------------------------------------------

    /**
     * What the operator can do with a replacement blob, given how far the session has got.
     *
     * The blob is the cloud-issued provisioning record (`e5332027`, 608-610 bytes). Writing it
     * normally goes through an **armed** session. A brand-new pump in pairing mode has no LTSS yet,
     * so no session can be armed there; the pairing-mode write (`/pump/replacement?unarmed=true`,
     * MTU 247, fresh bond) was exercised on the bench on 2026-12-01: the pump acknowledged it `FF00`,
     * but a readback afterwards still showed the previously stored blob (not adopted). Whether the
     * pump binds its credentials to one unit is unknown. See `docs/using/pairing-and-setup.md` §9.
     */
    enum class ProvisionReadiness {
        NO_BLOB,
        INVALID_BLOB,
        NEEDS_BOND,
        NEEDS_ARM,
        READY_ARMED,
        /** Blob reviewed and bonded but not armed: the pairing-mode write path applies (acked, not adopted). */
        READY_PAIRING_MODE_EXPECTED,
    }

    data class ProvisionPlan(
        val readiness: ProvisionReadiness,
        val title: String,
        val detail: String,
        /** Ordered operator steps for the provisioning attempt, independent of current state. */
        val steps: List<String>,
        /** True only when TwiistOff's confirmed path (`/pump/replacement`) can run right now. */
        val canWriteNow: Boolean,
    )

    fun provisionPlan(
        blobValid: Boolean,
        blobError: String?,
        bonded: Boolean,
        armed: Boolean,
    ): ProvisionPlan {
        val steps = listOf(
            "1. Pump in pairing mode (cassette off, battery reset — see the physical step).",
            "2. Connect and bond from TwiistOff with the 6-digit label PIN.",
            "3. Write the reviewed 608-610-byte blob to e5332027 in 243-byte chunks.",
            "4. Arm with the LTSS that the blob authorises and confirm a sealed pumpStatus arrives.",
            "5. Do not assume adoption: read back/re-register to see what the pump actually uses.",
        )
        return when {
            !blobValid && !blobError.isNullOrBlank() -> ProvisionPlan(
                ProvisionReadiness.INVALID_BLOB,
                "Blob cannot be used",
                blobError,
                steps,
                canWriteNow = false,
            )
            !blobValid -> ProvisionPlan(
                ProvisionReadiness.NO_BLOB,
                "Optional: write a replacement / provisioning blob",
                "Paste the 608-610-byte cloud-issued blob (538-byte info + 70-72-byte DER " +
                    "signature) as hex and review it. Writing it changes the pump's registration " +
                    "material — bench pump only.",
                steps,
                canWriteNow = false,
            )
            !bonded -> ProvisionPlan(
                ProvisionReadiness.NEEDS_BOND,
                "Blob reviewed — bond the pump first",
                "The write needs a bonded link (the pump drops an unauthenticated link on a " +
                    "provisioning write). Complete steps 1-2 of the pairing checklist, then decide " +
                    "between the armed-session write and the pairing-mode path.",
                steps,
                canWriteNow = false,
            )
            armed -> ProvisionPlan(
                ProvisionReadiness.READY_ARMED,
                "Blob reviewed — ready to write through the armed session",
                "The session is armed, so TwiistOff can write the blob through /pump/replacement " +
                    "in 243-byte chunks (two-step confirm). A wrong or foreign blob can " +
                    "de-provision the unit: bench pump only.",
                steps,
                canWriteNow = true,
            )
            else -> ProvisionPlan(
                ProvisionReadiness.READY_PAIRING_MODE_EXPECTED,
                "Blob reviewed — pairing-mode write (acknowledged on the bench, not adopted)",
                "Not armed. The pairing-mode write (/pump/replacement?unarmed=true, MTU 247, fresh " +
                    "bond) was exercised on the bench on 2026-12-01: the pump acknowledged it FF00, but " +
                    "a readback afterwards still showed the previously stored blob, so it was not " +
                    "adopted. Whether the pump binds its credentials to one unit is unknown; the " +
                    "write succeeding does not answer that.",
                steps,
                canWriteNow = false,
            )
        }
    }
}
