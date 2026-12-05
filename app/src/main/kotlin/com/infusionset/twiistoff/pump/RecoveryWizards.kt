package com.infusionset.twiistoff.pump

import com.infusionset.twiistoff.protocol.ProtocolStatus

/**
 * The recovery wizards: for each "beyond normal" pump state, the steps in order, which one is current,
 * what to do physically, and the real choices where the procedure branches.
 *
 * Every step is computed from the pump's live state ([PumpLink.State]) plus the operator's recorded
 * answers ([RecoveryChoices]), so a wizard opened at any moment starts where the pump actually is. The
 * Recovery page and `GET /recovery` render the same plan; the buttons call the same [SetupRunner]
 * methods as the REST routes.
 *
 * Pure Kotlin; unit-tested.
 */
object RecoveryWizards {

    enum class Kind(val title: String, val summary: String) {
        CONFIGURE("Configure pump", "The pump has no settings (or different ones): write this app's settings and verify."),
        ALARM("Alarm recovery", "Cassette removed or line blocked: reset the alarm, then resume or set up a new cassette."),
        BATTERY_CHANGE("Battery change", "Stop basal, tell the pump, swap the battery, re-arm, verify and resume."),
        REARM("Pump restarted", "The pump restarted: re-arm on the same link, then resume."),
        NEW_PHONE("New phone or reinstall", "Bond this phone, enter or import the pump's key, arm, and bring the settings over."),
        CHANGE_MODE("Cassette-change mode", "The pump waits for a restart (0x0400) before it takes a cassette again."),
        CHANGE_LIMITS(
            "Change delivery limits",
            "The pump takes new delivery limits only with basal stopped: suspend delivery, write the limits, verify, start basal.",
        ),
    }

    /** Buttons a step can offer. Each maps to one [SetupRunner] call (or a page). */
    enum class Act(val label: String) {
        OPEN_CONNECT("Open Connect"),
        STORE_KEY("Enter the pump key"),
        ARM("Arm"),
        REARM("Re-arm now"),
        IMPORT_SETTINGS("Import settings"),
        LOAD_BENCH_PRESET("Use the bench replay values"),
        CONFIGURE("Configure pump"),
        VERIFY("Verify"),
        STOP_BASAL("Suspend Insulin Delivery"),
        BATTERY_CHANGE("Start battery change"),
        ALARM_RESET("Reset the alarm"),
        SILENCE("Silence the alarm"),
        SAME_CASSETTE("Same cassette"),
        NEW_CASSETTE("New cassette"),
        LINE_FIXED("Line fixed"),
        SET_CHANGED("Infusion set changed"),
        OPEN_CASSETTE_SETUP("Open cassette set-up"),
        OPEN_ALARM_WIZARD("Open alarm recovery"),
        OPEN_BATTERY_WIZARD("Open battery change"),
        ADJUST_VOLUME("Correct the cassette volume"),
        START_BASAL("Start basal"),
        WRITE_LIMITS("Write the limits"),
    }

    enum class StepState { DONE, NOW, WAIT, LATER, SKIPPED }

    data class Step(
        val title: String,
        val state: StepState,
        /** What is happening / what to do, with live values. */
        val text: String,
        val actions: List<Act> = emptyList(),
    )

    data class Input(
        val connected: Boolean,
        val bonded: Boolean,
        val ltssStored: Boolean,
        val state: PumpLink.State,
        val choices: RecoveryChoices = RecoveryChoices(),
        /** Last verify answer this session. */
        val verifyMatch: Boolean? = null,
        /** The app's delivery limits (0.01 U/h, 0.01 U). */
        val maxBasalUe2: Int? = null,
        val maxBolusUe2: Int? = null,
        /** Whether the pump holds the app's delivery limits ([SettingsLedger.pumpHolds]); null = unknown. */
        val limitsHeld: Boolean? = null,
        /** Clock for "a bolus is still moving". */
        val nowMs: Long = System.currentTimeMillis(),
    )

    /** The wizard a pump condition calls for (null when none applies). */
    fun suggest(conditions: PumpConditions.Result): Kind? = when (conditions.primaryRecovery) {
        PumpConditions.Recovery.NEW_PHONE -> Kind.NEW_PHONE
        PumpConditions.Recovery.REARM -> Kind.REARM
        PumpConditions.Recovery.ALARM -> Kind.ALARM
        PumpConditions.Recovery.CHANGE_MODE -> Kind.CHANGE_MODE
        PumpConditions.Recovery.CONFIGURE -> Kind.CONFIGURE
        else -> null
    }

    fun plan(kind: Kind, input: Input): List<Step> = when (kind) {
        Kind.CONFIGURE -> configure(input)
        Kind.ALARM -> alarm(input)
        Kind.BATTERY_CHANGE -> batteryChange(input)
        Kind.REARM -> rearm(input)
        Kind.NEW_PHONE -> newPhone(input)
        Kind.CHANGE_MODE -> changeMode(input)
        Kind.CHANGE_LIMITS -> changeLimits(input)
    }

    /** The current step (first NOW or WAIT), or null when every step is done. */
    fun current(steps: List<Step>): Step? = steps.firstOrNull { it.state == StepState.NOW || it.state == StepState.WAIT }

    // ---- Wizards ------------------------------------------------------------------------------

    private fun configure(i: Input): List<Step> {
        val s = i.state
        val cfg = s.configurationState
        val configured = cfg == PumpConditions.CONFIGURED
        val steps = mutableListOf(armedStep(i))
        steps += Step(
            "Write this app's settings (all 20)",
            when {
                !s.armed -> StepState.LATER
                configured && i.verifyMatch == true -> StepState.DONE
                else -> StepState.NOW
            },
            when {
                configured && i.verifyMatch == true -> "Configured (0x1FFF) and verified: the pump holds this app's settings."
                configured && i.verifyMatch == false ->
                    "The pump is configured, but with different settings (verify answered 00). Rewrite this app's " +
                        "settings, or first import the settings export from the phone that configured it (or load the " +
                        "bench replay values if this pump was set up with them), then verify."
                else ->
                    "configurationState " + (cfg?.let { "0x%04X".format(it) } ?: "unknown") + ". Configure writes the " +
                        "20 settings in order and shows which ones the pump accepted; the state reaches 0x1FFF within a " +
                        "status or two. Pairing mode clears these settings, so this runs after every pairing."
            },
            listOf(Act.CONFIGURE, Act.IMPORT_SETTINGS, Act.LOAD_BENCH_PRESET),
        )
        steps += verifyStep(i, after = configured)
        steps += resumeStep(i, ready = configured && i.verifyMatch == true)
        return steps
    }

    private fun alarm(i: Input): List<Step> {
        val s = i.state
        val alarm = s.alarmBits ?: 0
        val c = i.choices
        val removal = alarm and (1 shl ALARM_BIT_BASE_DETACHED) != 0
        val occlusion = alarm and (1 shl ALARM_BIT_OCCLUSION) != 0
        val steps = mutableListOf<Step>()
        val what = when {
            alarm == 0 && c.alarmResetSent -> "The alarm is cleared."
            alarm == 0 -> "No alarm is active."
            removal -> "Cassette Not Attached: the cassette came off while delivering. Delivery has stopped. Attach the " +
                "cassette again (the same one, or a new one)."
            occlusion -> "Occlusion: the line is blocked and delivery has stopped. Find and clear the blockage (check the " +
                "tubing for kinks), or change the infusion set or cassette."
            else -> "Pump alarm: " + ProtocolStatus.alarmText(alarm, s.alarmCode) + ". Fix the cause first."
        }
        val sounding = (s.notificationAudioBitField ?: 0) and PumpConditions.AUDIO_ALARM != 0
        steps += Step(
            "What happened",
            if (alarm == 0) StepState.DONE else StepState.NOW,
            what + if (sounding) " The pump is sounding the alarm." else "",
            if (sounding) listOf(Act.SILENCE) else emptyList(),
        )
        // The pump keeps reporting the alarm (and byte 90 = 1) until it has restarted: a reset that was sent
        // is not offered again (a second one only lands in the restart window).
        val restarting = s.commandPath == CommandPath.AWAITING_REBOOT || s.commandPath.rearmUnderway
        steps += Step(
            "Reset the alarm (the pump restarts)",
            when {
                alarm == 0 -> StepState.DONE
                restarting -> StepState.WAIT
                s.alarmResetSupported == true -> StepState.NOW
                else -> StepState.NOW
            },
            when {
                alarm == 0 -> "Done."
                restarting -> "Alarm reset sent: the pump is restarting. The app re-arms on the same link once it has; " +
                    "the reset is not sent twice."
                s.alarmResetSupported == true ->
                    "Once the cause is fixed: Reset the alarm (alarmReset 0x0D00). The pump restarts, keeps its settings, " +
                        "reservoir record and prime, and self-tests the attached cassette."
                else -> "This alarm cannot be reset from the app (status byte 90 = 0). The pump restarts on a battery " +
                    "change: use the Battery change wizard."
            },
            when {
                alarm == 0 || restarting -> emptyList()
                s.alarmResetSupported == true -> listOf(Act.ALARM_RESET)
                else -> listOf(Act.OPEN_BATTERY_WIZARD)
            },
        )
        steps += restartSteps(i, expected = c.alarmResetSent || alarm == 0)
        steps += cassetteBranch(i, askLine = true)
        return steps
    }

    private fun batteryChange(i: Input): List<Step> {
        val s = i.state
        val c = i.choices
        val delivering = s.basalRunning
        val restarted = restarted(i)
        val steps = if (c.changeCommandSent) mutableListOf<Step>() else mutableListOf(armedStep(i))
        steps += Step(
            "Suspend Insulin Delivery",
            when {
                restarted || c.changeCommandSent || !delivering -> StepState.DONE
                else -> StepState.NOW
            },
            if (delivering && !restarted) "Basal is running (%.2f U/h): stop it before the battery comes out.".format((s.basalRateUe2 ?: 0) / 100.0)
            else "Basal is stopped.",
            if (delivering && !restarted) listOf(Act.STOP_BASAL) else emptyList(),
        )
        val refusal = SetupRunner.batteryChangeRefusal(s.risMessagesVersion)
        steps += Step(
            "Tell the pump a battery change starts",
            when {
                restarted || c.changeCommandSent -> StepState.DONE
                delivering || !s.armed -> StepState.LATER
                else -> StepState.NOW
            },
            if (refusal != null) "Not offered: $refusal."
            else "Sends batteryChange 0x8805 before the battery comes out. Its effect on the pump's state is not yet " +
                "confirmed on the bench; the restart below is what matters.",
            if (refusal != null) emptyList() else listOf(Act.BATTERY_CHANGE),
        )
        val linkBack = i.connected && s.armed && !s.commandPath.blocksTherapy
        steps += Step(
            "Swap the battery",
            when {
                restarted -> StepState.DONE
                c.changeCommandSent && !(i.connected && s.armed) -> StepState.DONE
                c.changeCommandSent -> StepState.WAIT
                else -> StepState.LATER
            },
            "Remove the cassette, take the battery out, insert a charged battery, and attach the SAME cassette. The " +
                "pump restarts and keeps its settings and reservoir record.",
        )
        steps += Step(
            "Reconnect and arm",
            when {
                restarted && linkBack -> StepState.DONE
                c.changeCommandSent && !(i.connected && s.armed) -> StepState.NOW
                restarted -> StepState.WAIT
                else -> StepState.LATER
            },
            "Taking the battery out drops the Bluetooth link. Once the pump has restarted, reconnect and arm (the stored " +
                "key is used; no pairing mode, so the settings and prime stay).",
            if (c.changeCommandSent && !(i.connected && s.armed)) listOf(Act.OPEN_CONNECT, Act.ARM) else emptyList(),
        )
        steps += selfTestStep(i)
        steps += cassetteBranch(i, askLine = false, offerVolume = true)
        return steps
    }

    private fun rearm(i: Input): List<Step> {
        val s = i.state
        val steps = mutableListOf<Step>()
        steps += Step(
            "The pump restarted",
            if (s.lastReboot != null || s.commandPath.afterReboot) StepState.DONE else StepState.DONE,
            s.lastReboot?.let { "Detected: $it. Status keeps arriving, but the old session no longer answers commands." }
                ?: "No restart detected this session.",
        )
        steps += rearmStep(i)
        val alarm = s.alarmBits ?: 0
        if (alarm != 0) {
            steps += Step("An alarm is active", StepState.NOW, "Pump alarm: " + ProtocolStatus.alarmText(alarm, s.alarmCode), listOf(Act.OPEN_ALARM_WIZARD))
        }
        steps += verifyStep(i, after = !s.commandPath.blocksTherapy && s.armed)
        steps += resumeStep(i, ready = i.verifyMatch == true && alarm == 0)
        return steps
    }

    private fun newPhone(i: Input): List<Step> {
        val s = i.state
        val steps = mutableListOf<Step>()
        steps += Step(
            "Connect and bond this phone",
            if (i.connected && i.bonded) StepState.DONE else StepState.NOW,
            if (i.connected && i.bonded) "Connected and bonded."
            else "A new phone has to bond, and bonding needs the pump's pairing mode (cassette off, battery out and in). " +
                "Pairing mode clears the pump's settings and prime, so a full cassette set-up follows. A reinstall on a " +
                "phone that is still bonded only needs the key.",
            if (i.connected && i.bonded) emptyList() else listOf(Act.OPEN_CONNECT),
        )
        steps += Step(
            "Enter the pump's key (LTSS)",
            if (i.ltssStored) StepState.DONE else StepState.NOW,
            if (i.ltssStored) "A key is stored in this app."
            else "Enter the 16-byte key (32 hex characters) the pump's owner holds for this pump. TwiistOff never fetches " +
                "or guesses it. It is stored on this phone only.",
            if (i.ltssStored) emptyList() else listOf(Act.STORE_KEY),
        )
        steps += Step(
            "Arm the session",
            when {
                s.armed -> StepState.DONE
                i.connected && i.bonded && i.ltssStored -> StepState.NOW
                else -> StepState.LATER
            },
            if (s.armed) "Armed." else "Arm with the stored key (MTU 247 is requested first).",
            if (s.armed) emptyList() else listOf(Act.ARM),
        )
        val cfg = s.configurationState
        steps += Step(
            "Bring your settings over",
            when {
                !s.armed -> StepState.LATER
                i.verifyMatch == true -> StepState.DONE
                else -> StepState.NOW
            },
            "The pump cannot read its settings back: this app's copy is the only one. Import the export made on the old " +
                "phone, then verify. " + when {
                    cfg != null && cfg != PumpConditions.CONFIGURED ->
                        "The pump is not configured (0x%04X), so the cassette set-up (with Configure) follows.".format(cfg)
                    i.verifyMatch == false -> "Verify answered 00: import the matching export, or rewrite this app's settings (Configure)."
                    else -> ""
                },
            listOf(Act.IMPORT_SETTINGS, Act.VERIFY, Act.CONFIGURE),
        )
        val primed = s.pumpState?.let { it and ProtocolStatus.PUMP_STATE_PRIME_DONE != 0 } == true
        val configured = cfg == PumpConditions.CONFIGURED
        steps += Step(
            "Cassette set-up",
            when {
                !s.armed -> StepState.LATER
                primed && configured -> StepState.DONE
                else -> StepState.NOW
            },
            if (primed && configured) "The pump is primed and configured."
            else "Attach, fill, prime, configure, verify and start basal in the cassette set-up wizard.",
            if (primed && configured) emptyList() else listOf(Act.OPEN_CASSETTE_SETUP),
        )
        steps += resumeStep(i, ready = primed && configured && i.verifyMatch == true)
        return steps
    }

    private fun changeMode(i: Input): List<Step> {
        val s = i.state
        val ps = s.pumpState ?: 0
        val inMode = ps and ProtocolStatus.PUMP_STATE_CASSETTE_CHANGE_MODE != 0
        val alarm = s.alarmBits ?: 0
        val steps = mutableListOf<Step>()
        steps += Step(
            "Cassette-change mode",
            if (inMode) StepState.NOW else StepState.DONE,
            if (!inMode) "The pump is not in cassette-change mode."
            else "The pump is in cassette-change mode (0x0400): delivery is stopped and it does not self-test a cassette " +
                "until it restarts. " + if (alarm != 0) "An alarm is active: resetting it restarts the pump." else
                "No alarm is active: the pump restarts on a battery change (remove the cassette, swap the battery, attach " +
                    "the cassette).",
            when {
                !inMode -> emptyList()
                s.commandPath == CommandPath.AWAITING_REBOOT || s.commandPath.rearmUnderway -> emptyList()
                alarm != 0 && s.alarmResetSupported == true -> listOf(Act.ALARM_RESET, Act.OPEN_ALARM_WIZARD)
                else -> listOf(Act.OPEN_BATTERY_WIZARD)
            },
        )
        steps += restartSteps(i, expected = i.choices.alarmResetSent || i.choices.changeCommandSent || !inMode)
        steps += cassetteBranch(i, askLine = false)
        return steps
    }

    /**
     * Change the delivery limits. The pump refuses `setDeliveryLimits` 0x800A with `0x13ED` while basal runs
     * and accepts it with basal stopped, so: (verify, when it is not known whether the pump already holds
     * them,) suspend delivery, write the limits (with any other unwritten setting, limits first), verify,
     * start basal. Starts from the pump's state: a pump that holds the limits needs nothing; a stopped pump
     * skips the stop.
     */
    private fun changeLimits(i: Input): List<Step> {
        val s = i.state
        val held = i.limitsHeld
        val running = PumpConditions.basalRunning(s)
        val stoppedHere = i.choices.wizard == Kind.CHANGE_LIMITS.name && i.choices.basalStopped
        val limits = if (i.maxBasalUe2 != null && i.maxBolusUe2 != null) {
            "max basal %.2f U/h, max bolus %.2f U".format(i.maxBasalUe2 / 100.0, i.maxBolusUe2 / 100.0)
        } else {
            "this app's limits"
        }
        val askVerify = held == null && i.verifyMatch != false && !stoppedHere
        val steps = mutableListOf(armedStep(i))
        steps += Step(
            "New delivery limits",
            when {
                !s.armed -> StepState.LATER
                askVerify -> StepState.NOW
                else -> StepState.DONE
            },
            "This app's limits: $limits (edit them in Settings first). " + when {
                held == true -> "The pump holds them."
                held == false -> "The pump holds different limits: they are written below, with basal stopped."
                i.verifyMatch == false -> "Verify answered 00, so a setting differs: the limits are written below, with basal stopped."
                else -> "It is not known whether the pump holds them. Verify first: if it answers 01, nothing needs to change."
            },
            if (askVerify && s.armed) listOf(Act.VERIFY) else emptyList(),
        )
        val bolus = PumpConditions.bolusRunning(s, i.nowMs)
        steps += Step(
            "Suspend Insulin Delivery",
            when {
                held == true && stoppedHere -> StepState.DONE
                held == true -> StepState.SKIPPED
                !s.armed -> StepState.LATER
                running && bolus -> StepState.WAIT
                running -> StepState.NOW
                else -> StepState.DONE
            },
            when {
                held == true && stoppedHere -> "Basal was stopped for the write."
                held == true -> "Not needed: the pump already holds these limits."
                running && bolus -> "A bolus is running: let it finish first (stopping basal would stop it)."
                running -> "Basal is running (%.2f U/h). The pump refuses new delivery limits while it runs. Suspending also ends a temp basal."
                    .format((s.basalRateUe2 ?: 0) / 100.0)
                else -> "Basal is stopped."
            },
            if (s.armed && running && !bolus && held != true) listOf(Act.STOP_BASAL) else emptyList(),
        )
        steps += Step(
            "Write the delivery limits",
            when {
                held == true -> StepState.DONE
                !s.armed || running -> StepState.LATER
                else -> StepState.NOW
            },
            if (held == true) {
                "The pump holds $limits."
            } else {
                "setDeliveryLimits 0x800A with $limits, then any other setting still marked unwritten (the basal and " +
                    "carb patterns carry the max basal rate). The pump accepts it with basal stopped."
            },
            if (held != true && s.armed && !running) listOf(Act.WRITE_LIMITS) else emptyList(),
        )
        steps += Step(
            "Verify settings",
            when {
                held == true && i.verifyMatch == true -> StepState.DONE
                held == true && s.armed -> StepState.NOW
                else -> StepState.LATER
            },
            when {
                held == true && i.verifyMatch == true -> "verify answered 01: the pump holds this app's settings."
                held == true && i.verifyMatch == false ->
                    "verify answered 00: another setting differs. Write the settings still marked unwritten (Settings), or rewrite all, then verify."
                else -> "verifyTherapySettings 0x800F must answer 01 before basal starts."
            },
            when {
                held != true || !s.armed -> emptyList()
                i.verifyMatch == false -> listOf(Act.VERIFY, Act.CONFIGURE)
                i.verifyMatch != true -> listOf(Act.VERIFY)
                else -> emptyList()
            },
        )
        steps += resumeStep(i, ready = held == true && i.verifyMatch == true && !running)
        return steps
    }

    // ---- Shared steps -------------------------------------------------------------------------

    private fun armedStep(i: Input): Step = Step(
        "Connected and armed",
        if (i.state.armed) StepState.DONE else StepState.NOW,
        if (i.state.armed) "Armed." else "Connect and arm first.",
        if (i.state.armed) emptyList() else listOf(Act.OPEN_CONNECT),
    )

    /** The pump restarted since this recovery began (resetCount went up, or a restart was detected). */
    private fun restarted(i: Input): Boolean {
        val start = i.choices.resetCountAtStart
        val now = i.state.resetCount
        return (start != null && now != null && now > start) || (i.choices.wizard != null && i.state.lastReboot != null && start == null)
    }

    private fun restartSteps(i: Input, expected: Boolean, includeRestart: Boolean = true): List<Step> {
        val out = mutableListOf<Step>()
        val restarted = restarted(i) || (expected && i.state.lastReboot != null)
        if (includeRestart) {
            out += Step(
                "The pump restarts",
                when {
                    restarted -> StepState.DONE
                    expected -> StepState.WAIT
                    else -> StepState.LATER
                },
                if (restarted) "Restarted (" + (i.state.lastReboot ?: "resetCount ${i.state.resetCount}") + ")."
                else "Waiting for the restart (resetCount goes up, status restarts).",
            )
        }
        out += rearmStep(i)
        out += selfTestStep(i)
        return out
    }

    private fun rearmStep(i: Input): Step {
        val p = i.state.commandPath
        return Step(
            "Re-arm on the same link",
            when {
                p == CommandPath.REARM_FAILED -> StepState.NOW
                p == CommandPath.AWAITING_REBOOT || p.rearmUnderway -> StepState.WAIT
                i.state.armed -> StepState.DONE
                else -> StepState.LATER
            },
            when (p) {
                CommandPath.REARM_FAILED -> "The pump does not answer commands after the automatic re-arm. Re-arm now " +
                    "(stored key, no reconnect), or reconnect."
                CommandPath.AWAITING_REBOOT -> "The pump is restarting after the alarm reset; the app then re-arms on this link once."
                CommandPath.UNANSWERED -> "A command went unanswered: the app re-arms on this link once by itself."
                CommandPath.REBOOTED, CommandPath.REARMING -> "The app re-arms on this link by itself (stored key)."
                CommandPath.UNPROVEN_AFTER_REARM -> "Re-armed; proving the command path with a read-only log read."
                else -> if (i.state.armed) "Armed; commands are answered." else "Not armed."
            },
            if (p == CommandPath.REARM_FAILED || p == CommandPath.UNPROVEN_AFTER_REARM) listOf(Act.REARM) else emptyList(),
        )
    }

    private fun selfTestStep(i: Input): Step {
        val s = i.state
        val ps = s.pumpState ?: 0
        val attached = ps and ProtocolStatus.PUMP_STATE_CASSETTE_ATTACHED != 0
        val changeMode = ps and ProtocolStatus.PUMP_STATE_CASSETTE_CHANGE_MODE != 0
        val pct = s.selfTestPercent
        return Step(
            "Cassette attached and self-tested",
            when {
                s.pumpState == null -> StepState.LATER
                attached && !changeMode && (pct ?: 100) >= 100 -> StepState.DONE
                pct != null && pct in 1..99 -> StepState.WAIT
                else -> StepState.NOW
            },
            when {
                attached && !changeMode && (pct ?: 100) >= 100 -> "Attached; self-test passed."
                pct != null && pct in 1..99 -> "Self-test running: $pct%."
                changeMode -> "The pump is still in cassette-change mode; it self-tests after it restarts."
                else -> "Attach the cassette firmly. The pump self-tests it by itself (it beeps, about 10 s)."
            },
        )
    }

    /** Same or new cassette, optionally line fixed or set changed, then resume or new set-up. */
    private fun cassetteBranch(i: Input, askLine: Boolean, offerVolume: Boolean = false): List<Step> {
        val c = i.choices
        val s = i.state
        val ready = s.armed && !s.commandPath.blocksTherapy && (s.alarmBits ?: 0) == 0 &&
            (s.pumpState ?: 0) and ProtocolStatus.PUMP_STATE_CASSETTE_CHANGE_MODE == 0 &&
            (s.pumpState ?: 0) and ProtocolStatus.PUMP_STATE_CASSETTE_ATTACHED != 0
        val out = mutableListOf<Step>()
        out += Step(
            "Same cassette or a new one?",
            when {
                c.sameCassette != null -> StepState.DONE
                ready -> StepState.NOW
                else -> StepState.LATER
            },
            when (c.sameCassette) {
                true -> "Same cassette: no fill and no prime; the pump keeps its reservoir record."
                false -> "New cassette: full set-up (fill, prime, configure if needed, verify, basal)."
                null -> "Did you put the same cassette back, or a new one?"
            },
            if (c.sameCassette == null) listOf(Act.SAME_CASSETTE, Act.NEW_CASSETTE) else emptyList(),
        )
        if (askLine && c.sameCassette != false) {
            out += Step(
                "Line fixed, or infusion set changed?",
                when {
                    c.lineFixed != null -> StepState.DONE
                    c.sameCassette == true -> StepState.NOW
                    else -> StepState.LATER
                },
                when (c.lineFixed) {
                    true -> "Line fixed: resume on the same cassette and set."
                    false -> "Infusion set changed: the new set needs filling, so run the full set-up."
                    null -> "Was the blockage cleared on the same line, or did you change the infusion set?"
                },
                if (c.lineFixed == null && c.sameCassette == true) listOf(Act.LINE_FIXED, Act.SET_CHANGED) else emptyList(),
            )
        }
        val newSetUp = c.sameCassette == false || c.lineFixed == false
        if (newSetUp) {
            out += Step(
                "New-cassette set-up",
                if (s.basalRunning) StepState.DONE else StepState.NOW,
                "Fill, prime (drops - stop), prime complete, configure if needed, verify and start basal.",
                listOf(Act.OPEN_CASSETTE_SETUP),
            )
            return out
        }
        val resumeReady = c.sameCassette == true && (!askLine || c.lineFixed == true) && ready
        if (offerVolume) {
            out += Step(
                "Correct the cassette volume (optional)",
                if (resumeReady) StepState.SKIPPED else StepState.LATER,
                "Only if the reservoir shown is wrong: adjustStartingCassetteVolume 0x8002. Otherwise the pump keeps its record" +
                    (s.cassetteVolumeUe2?.let { " (%.2f U now).".format(it / 100.0) } ?: "."),
                if (resumeReady) listOf(Act.ADJUST_VOLUME) else emptyList(),
            )
        }
        out += verifyStep(i, after = resumeReady)
        out += resumeStep(i, ready = resumeReady && i.verifyMatch == true)
        return out
    }

    private fun verifyStep(i: Input, after: Boolean): Step = Step(
        "Verify settings",
        when {
            i.verifyMatch == true -> StepState.DONE
            after -> StepState.NOW
            else -> StepState.LATER
        },
        when (i.verifyMatch) {
            true -> "verify answered 01: the pump holds this app's settings."
            false -> "verify answered 00: the pump's settings differ from this app's. Configure (rewrite) or import the matching export."
            null -> "verifyTherapySettings 0x800F must answer 01 before basal starts."
        },
        when {
            i.verifyMatch == false -> listOf(Act.CONFIGURE, Act.IMPORT_SETTINGS, Act.VERIFY)
            after && i.verifyMatch != true -> listOf(Act.VERIFY)
            else -> emptyList()
        },
    )

    private fun resumeStep(i: Input, ready: Boolean): Step {
        val delivering = i.state.basalRunning
        return Step(
            "Start basal",
            when {
                delivering -> StepState.DONE
                ready -> StepState.NOW
                else -> StepState.LATER
            },
            if (delivering) "Basal running (%.2f U/h).".format((i.state.basalRateUe2 ?: 0) / 100.0)
            else "startBasal 0x8100 with this app's settings. Delivery-affecting: bench, saline only.",
            if (!delivering && ready) listOf(Act.START_BASAL) else emptyList(),
        )
    }

    /** `alarmNotificationBits` bit 6 `baseDetached` (cassette removed while delivering). */
    const val ALARM_BIT_BASE_DETACHED = 6

    /** `alarmNotificationBits` bit 8 `occlusion`. */
    const val ALARM_BIT_OCCLUSION = 8
}
