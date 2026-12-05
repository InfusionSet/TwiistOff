package com.infusionset.twiistoff.pump

import android.bluetooth.BluetoothDevice
import com.infusionset.twiistoff.ble.LinkState
import com.infusionset.twiistoff.ble.PumpBleManager
import com.infusionset.twiistoff.protocol.ProtocolStatus
import com.infusionset.twiistoff.protocol.TwiistChannel
import kotlinx.coroutines.delay

/**
 * Shared executor for the pairing + new-cartridge-setup stages.
 *
 * Both drivers go through this class so they have **identical semantics**:
 *  - the Setup screen calls these methods with `source = "ui"`,
 *  - the REST bridge calls the same methods with `source = "rest"`.
 *
 * Ordering is enforced by [PairingFlow.gate] on the same [PairingFlow.Input] the checklist shows, so
 * a later stage is refused with the blocked stage's reason no matter which driver asks. Stage
 * execution updates the app-tracked [SetupProgress] flags; observable stage state (self-test %,
 * priming status, basal rate, cassette volume) comes from [PumpLink.State], which is updated from the
 * pump's sealed `pumpStatus` broadcasts.
 */
class SetupRunner(
    private val ble: PumpBleManager,
    private val link: PumpLink,
    private val settings: SettingsStore,
    val progress: SetupProgress = SetupProgress(),
) {
    private val prefs get() = ble.prefs

    // ---- State / gates ------------------------------------------------------------------------

    /** Current state as the pure state machine sees it. */
    fun input(ltssOverride: String? = null): PairingFlow.Input {
        val conn = ble.status.value
        val session = link.state.value
        val bondState = conn.address?.let { ble.bond.bondStateOf(it) }
        val ltss = ltssOverride?.takeIf { it.isNotBlank() } ?: prefs.ltss
        val p = progress.state.value
        return PairingFlow.Input(
            connected = conn.state == LinkState.CONNECTED,
            bonded = bondState == BluetoothDevice.BOND_BONDED,
            bonding = bondState == BluetoothDevice.BOND_BONDING,
            armed = session.armed,
            mtu = conn.mtu,
            ltssStored = prefs.ltss.isNotBlank(),
            ltssValid = PairingFlow.ltssHexValid(ltss),
            pumpStatusSeen = session.pumpState != null,
            pumpStateRaw = session.pumpState,
            selfTestPercent = session.selfTestPercent,
            primingStatus = session.primingStatus,
            basalRateUe2 = session.basalRateUe2,
            basalRunning = session.basalRunning,
            primeVolumeUe2 = session.primeVolumeUe2,
            cassetteVolumeUe2 = session.cassetteVolumeUe2,
            registrationState = p.registrationState,
            registrationAcknowledged = p.registrationAcknowledged,
            fillDeclaredUe2 = p.fillDeclaredUe2,
            primingStarted = p.primingStarted,
            primingStopped = p.primingStopped,
            primeCompleted = p.primeCompleted,
            basalStartSent = p.basalStartSent && System.currentTimeMillis() - p.basalStartAtMs < BASAL_START_WINDOW_MS,
            therapyVerifyMismatch = p.therapyVerifyMismatch,
            cannulaFillHandled = p.cannulaFillHandled,
            blobAvailable = isBlobValid(),
            configurationState = session.configurationState,
            lastVerifyMatch = p.lastVerifyMatch,
            configureFailures = p.configureReport.count { !it.accepted },
            newCassette = p.newCassette,
        )
    }

    fun plan(): PairingFlow.Plan = PairingFlow.plan(input())

    fun gate(action: PairingFlow.Action): PairingFlow.Gate = PairingFlow.gate(input(), action)

    fun allGates(): Map<PairingFlow.Action, PairingFlow.Gate> {
        val input = input()
        return PairingFlow.Action.entries.associateWith { PairingFlow.gate(input, it) }
    }

    /** The app's stored therapy settings (read by the REST bridge; written only through this runner). */
    fun settingsStore(): SettingsStore = settings

    fun storedBlobHex(): String = prefs.replacementBlobHex

    fun isBlobValid(): Boolean = ReplacementData.completeBlob(prefs.replacementBlobHex) != null

    fun blobPreview(): ReplacementData.Preview? =
        prefs.replacementBlobHex.takeIf { it.isNotBlank() }?.let { ReplacementData.preview(it) }

    /**
     * Read-only registration-state detection: enables the `e5332027` notify CCCD and inspects the
     * stored-blob framing (packet-255 status). 0x00 = already registered, 0x09/0x0A = fresh pump.
     * Updates [SetupProgress.registrationState] so the wizard/REST snapshot both see it.
     */
    suspend fun probeRegistration(source: String): Result<PairingFlow.RegistrationState> {
        val g = gate(PairingFlow.Action.REGISTRATION_DETECT)
        if (!g.allowed) return Result.failure(IllegalStateException(blocked(g)))
        val probe = link.probeRegistration().getOrElse { e ->
            progress.record(source, "registration-detect", "probe failed: ${e.message}")
            return Result.failure(e)
        }
        progress.record(source, "registration-detect", probe.note) { it.copy(registrationState = probe.state) }
        return Result.success(probe.state)
    }

    /** Record the operator's explicit registration decision (never a silent skip). */
    fun acknowledgeRegistration(source: String, alreadyRegistered: Boolean): Result<String> {
        val g = gate(PairingFlow.Action.REGISTRATION_ACK)
        if (!g.allowed) return fail(source, "registration-ack", blocked(g))
        val text = if (alreadyRegistered) {
            "registration step acknowledged: pump is already registered - skipping registration (continuing with the local session)"
        } else {
            "registration step acknowledged: operator confirms the official app registered this pump - continue"
        }
        progress.record(source, "registration-ack", text) { it.copy(registrationAcknowledged = true) }
        return Result.success(text)
    }

    /** Current registration decision state for the snapshot. */
    fun registrationState(): PairingFlow.RegistrationState = progress.state.value.registrationState


    fun scan(source: String): Result<String> {
        val g = gate(PairingFlow.Action.SCAN)
        if (!g.allowed) return fail(source, "scan", blocked(g))
        if (g.alreadyDone) return ok(source, "scan", "already connected; scan skipped")
        ble.startScan()
        return ok(source, "scan", "scan started; poll GET /setup for candidates, then POST /setup/connect?address=")
    }

    /** Connect to a pump address (or the first pump candidate found by a running scan). */
    suspend fun connect(address: String?, source: String, preferName: String? = null): Result<String> {
        val g = gate(PairingFlow.Action.CONNECT)
        if (!g.allowed) return fail(source, "connect", blocked(g))
        if (g.alreadyDone) {
            return ok(source, "connect", "already connected to ${ble.status.value.address}")
        }
        val target = address?.trim()?.takeIf { it.isNotBlank() }
            ?: ble.devices.value.values.firstOrNull { it.isPumpCandidate }?.address
            ?: return fail(source, "connect", "no pump candidate known - POST /setup/scan, wait, then GET /setup and pass address=")
        if (!ADDRESS_RE.matches(target)) {
            return fail(source, "connect", "address must look like AA:BB:CC:DD:EE:FF")
        }
        link.reset("setup-connect")
        val connected = ble.connectAndAwait(target, preferName = preferName)
        // Arming reads characteristics by UUID: report the link only once its services are discovered,
        // so an arm that follows straight away does not fail with "GATT not ready".
        if (connected && !ble.awaitDiscovered(GATT_DISCOVERY_MS)) {
            return fail(source, "connect", "connected to $target, but the pump's services were not discovered within ${GATT_DISCOVERY_MS / 1000} s; disconnect and connect again")
        }
        return if (connected) {
            ok(source, "connect", "connected to $target${ble.status.value.name?.let { " ($it)" } ?: ""}")
        } else {
            fail(source, "connect", "connect failed: ${ble.status.value.lastError ?: "link not established"}; check the pump is in range and not connected to another phone, then reconnect")
        }
    }

    /** Supply the label PIN and start/finish bonding. Bond state itself is asynchronous. */
    fun bond(pin: String?, address: String?, source: String): Result<String> {
        val g = gate(PairingFlow.Action.BOND)
        if (!g.allowed) return fail(source, "bond", blocked(g))
        if (g.alreadyDone) return ok(source, "bond", "already bonded")
        val target = address?.trim()?.takeIf { it.isNotBlank() } ?: ble.status.value.address
            ?: return fail(source, "bond", "not connected - POST /setup/connect first")
        val entered = pin?.trim()?.takeIf { it.isNotBlank() }
        if (entered != null && !PIN_RE.matches(entered)) {
            return fail(source, "bond", "PIN must be exactly 6 digits")
        }
        if (entered != null) {
            prefs.lastPin = entered
            prefs.inAppPasskey = true
        }
        val r = if (ble.bond.request.value != null) {
            val accepted = ble.bond.submitPin(entered ?: prefs.lastPin)
            if (accepted) "PIN submitted to Android; waiting for the pump to finish bonding (GET /setup)" else "PIN could not be submitted (in-app passkey path); use the system dialog"
        } else {
            val started = ble.bond.startBond(target)
            if (started) "bonding started; supply the 6-digit label PIN via POST /setup/bond?pin=" else "could not start bonding (already bonding or no BLE permissions)"
        }
        return ok(source, "bond", r)
    }

    /** Arm the sealed session with an LTSS (request value, else the stored one). */
    suspend fun arm(ltssHex: String?, source: String): Result<String> {
        val provided = ltssHex?.trim()?.takeIf { it.isNotBlank() }
        if (provided != null) {
            PairingFlow.ltssHexProblem(provided)?.let { return fail(source, "arm", it) }
        }
        val ltss = provided ?: prefs.ltss
        if (!PairingFlow.ltssHexValid(ltss)) {
            return fail(source, "arm", "no valid LTSS - pass ltss=<hex> or enter it in the Setup screen")
        }
        val g = PairingFlow.gate(input(ltssOverride = ltss), PairingFlow.Action.ARM)
        if (!g.allowed) return fail(source, "arm", blocked(g))
        if (g.alreadyDone) return ok(source, "arm", "already armed")
        prefs.ltss = ltss
        val state = link.arm(ltss, trigger = if (source == AUTO) RearmGuard.Trigger.RECONNECT else RearmGuard.Trigger.MANUAL)
        return if (state.armed) {
            progress.resetAfterArm("armed")
            progress.record(source, "arm", "armed startSeq=${state.startSeq}")
            ok(source, "arm", "armed (startSeq=${state.startSeq}); waiting for pumpStatus before the self-check stage can complete")
        } else {
            fail(source, "arm", "arm failed: ${state.error}")
        }
    }

    /** Import (validate + persist) a replacement blob; local only, no pump I/O. */
    fun importBlob(blobHex: String, source: String): Result<ReplacementData.Preview> {
        val g = gate(PairingFlow.Action.IMPORT_BLOB)
        if (!g.allowed) return Result.failure(IllegalStateException(blocked(g)))
        val blob = ReplacementData.completeBlob(blobHex)
            ?: return Result.failure(
                IllegalStateException("not a complete ${ReplacementData.MIN_BYTES}-${ReplacementData.MAX_BYTES}-byte blob (hex)"),
            )
        val normalized = blob.joinToString("") { "%02X".format(it) }
        prefs.replacementBlobHex = normalized
        val preview = ReplacementData.preview(normalized)
        progress.record(source, "blob-import", "stored ${preview.size} B sha256 ${preview.sha256}")
        return Result.success(preview)
    }

    fun clearBlob(source: String): Result<String> {
        prefs.replacementBlobHex = ""
        return ok(source, "blob-clear", "stored blob cleared")
    }

    /** Write the stored blob to e5332027 through the confirmed armed-session path. */
    suspend fun writeBlob(source: String): Result<String> {
        val g = gate(PairingFlow.Action.WRITE_BLOB)
        if (!g.allowed) return fail(source, "write-blob", blocked(g))
        val blob = ReplacementData.completeBlob(prefs.replacementBlobHex)
            ?: return fail(source, "write-blob", "no valid blob stored")
        return link.writeReplacement(blob).fold(
            onSuccess = { w ->
                ok(
                    source,
                    "write-blob",
                    "wrote ${w.size} B as ${w.chunks.size} chunks to ${ReplacementData.CHARACTERISTIC}; sha256 ${w.sha256}",
                )
            },
            onFailure = { e -> fail(source, "write-blob", "write failed: ${e.message}") },
        )
    }

    /**
     * Observe the pump self-check from `pumpStatus` (byte 15 + pumpState). This is a pump-driven
     * startup self-test: byte 15 ramps 10→100 % in ~12 s while pumpState is `0x0009`, then `0x0029`.
     * TwiistOff sends no command and waits for 100 %.
     */
    suspend fun observeSelfCheck(source: String, timeoutMs: Long = 15_000): Result<String> {
        val g = gate(PairingFlow.Action.SELF_CHECK)
        if (!g.allowed) return fail(source, "selfcheck", blocked(g))
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val pct = link.state.value.selfTestPercent
            if (pct != null && pct >= 100) {
                val state = link.state.value.pumpState
                return ok(
                    source,
                    "selfcheck",
                    "self-check complete: pumpStatus byte 15 = 100%" +
                        (state?.let { "; pumpState 0x%04X".format(it) } ?: ""),
                )
            }
            delay(100)
        }
        val state = link.state.value
        val msg = when {
            state.selfTestPercent == null ->
                "no pumpStatus yet - self-check needs the sealed status stream; re-check GET /setup"
            state.pumpState == 0x0009 ->
                "self-check still running: ${state.selfTestPercent}% (pumpState 0x0009); wait for 100%"
            else -> "self-check still running: pumpStatus byte 15 = ${state.selfTestPercent}%"
        }
        progress.record(source, "selfcheck", msg)
        return Result.success(msg)
    }

    /**
     * Declare the filled cassette volume: resetPrime 0x8903 then setStartingCassetteVolume 0x8003
     * (hundredths of a unit), in that order. 300 U = wire `30 75`.
     */
    suspend fun fill(volumeUe2: Int, source: String): Result<String> {
        if (volumeUe2 !in 1..30000) {
            return fail(source, "fill", "volume must be 1..30000 hundredths of a unit (0.01-300.00 U)")
        }
        val g = gate(PairingFlow.Action.FILL)
        if (!g.allowed) return fail(source, "fill", blocked(g))
        if (g.alreadyDone) return ok(source, "fill", "fill already declared")
        conditions().refusal(PumpConditions.CommandClass.FILL)?.let { return fail(source, "fill", it) }
        val reset = link.commandWithToken(RESET_PRIME_OPCODE, ByteArray(0))
            .getOrElse { e -> return fail(source, "fill", "resetPrime 0x8903 failed: ${e.message}") }
        nack(reset)?.let { return fail(source, "fill", "resetPrime 0x8903 NACK: $it") }
        val f = link.commandWithToken(FILL_OPCODE, u16Le(volumeUe2))
            .getOrElse { e -> return fail(source, "fill", "command failed: ${e.message}") }
        nack(f)?.let { return fail(source, "fill", "NACK: $it") }
        val text = "fill declared: %.2f U (0x8003, wire %s); confirm pumpStatus bytes 22-23/40 (reservoir jump, cassetteAge 0)".format(
            volumeUe2 / 100.0,
            u16Le(volumeUe2).joinToString(" ") { "%02x".format(it) },
        )
        progress.record(source, "fill", text) { it.copy(fillDeclaredUe2 = volumeUe2) }
        return Result.success(text)
    }

    /** Start cassette prime: startCassettePrime 0x8900. */
    suspend fun prime(source: String): Result<String> {
        val g = gate(PairingFlow.Action.PRIME)
        if (!g.allowed) return fail(source, "prime", blocked(g))
        if (g.alreadyDone) return ok(source, "prime", "prime already started")
        conditions().refusal(PumpConditions.CommandClass.PRIME)?.let { return fail(source, "prime", it) }
        val f = link.commandWithToken(PRIME_OPCODE, ByteArray(0))
            .getOrElse { e -> return fail(source, "prime", "command failed: ${e.message}") }
        nack(f)?.let { return fail(source, "prime", "NACK: $it") }
        val text = "prime started (0x8900); watch pumpStatus byte 79 for 2/5; keep Stop Prime ready"
        progress.record(source, "prime", text) { it.copy(primingStarted = true, primingStopped = false) }
        return Result.success(text)
    }

    /** Stop cassette prime: stopPrime 0x8901. The operator decides about primeComplete separately. */
    suspend fun stopPrime(source: String): Result<String> {
        val g = gate(PairingFlow.Action.STOP_PRIME)
        if (!g.allowed) return fail(source, "stop-prime", blocked(g))
        if (g.alreadyDone) return ok(source, "stop-prime", "prime already stopped/completed")
        val f = link.commandWithToken(STOP_PRIME_OPCODE, ByteArray(0))
            .getOrElse { e -> return fail(source, "stop-prime", "command failed: ${e.message}") }
        nack(f)?.let { return fail(source, "stop-prime", "NACK: $it") }
        val text = "prime stopped (0x8901); check for drops at the cannula, then confirm prime complete (0x8902)"
        progress.record(source, "stop-prime", text) { it.copy(primingStopped = true) }
        return Result.success(text)
    }

    /**
     * After the operator confirms drops formed at the cannula: primeComplete 0x8902 (the
     * "Prime Stopped" -> Yes step). Cannot be sent before stopPrime.
     */
    suspend fun primeComplete(source: String): Result<String> {
        val g = gate(PairingFlow.Action.PRIME_COMPLETE)
        if (!g.allowed) return fail(source, "prime-complete", blocked(g))
        if (g.alreadyDone) return ok(source, "prime-complete", "prime already completed")
        val f = link.commandWithToken(PRIME_COMPLETE_OPCODE, ByteArray(0))
            .getOrElse { e -> return fail(source, "prime-complete", "primeComplete 0x8902 failed: ${e.message}") }
        nack(f)?.let { return fail(source, "prime-complete", "primeComplete NACK: $it") }
        val text = "prime complete sent (0x8902); confirm pumpStatus byte 79 back to idle and pumpState 0x0039"
        progress.record(source, "prime-complete", text) { it.copy(primeCompleted = true) }
        return Result.success(text)
    }

    /**
     * Verify the therapy record (`verifyTherapySettings` 0x800F must answer 01) and then start basal
     * (`startBasal` 0x8100 with the same 42-byte record), from this app's stored settings.
     *
     * [rateUe2PerHour] is the rate the operator chose. The pump delivers the stored 48-slot basal
     * pattern, so a rate that differs from the pattern is refused unless [setPattern] is true: then the
     * pattern is first set to that rate all day and written (0x8019, one settings write), and only then
     * verified and started. Nothing is rewritten silently.
     */
    suspend fun basal(rateUe2PerHour: Int?, source: String, setPattern: Boolean = false): Result<String> {
        val g = gate(PairingFlow.Action.BASAL)
        if (!g.allowed) return fail(source, "basal", blocked(g))
        if (g.alreadyDone) return ok(source, "basal", "basal already running")
        conditions().refusal(PumpConditions.CommandClass.START_BASAL)?.let { return fail(source, "basal", it) }
        var current = settings.current()
        if (rateUe2PerHour != null) {
            if (rateUe2PerHour <= 0 || rateUe2PerHour > current.maxBasalUe2) {
                return fail(source, "basal", "rate must be 0.01-%.2f U/h (the max basal)".format(current.maxBasalUe2 / 100.0))
            }
            if (current.basal.any { it != rateUe2PerHour }) {
                if (!setPattern) {
                    return fail(
                        source,
                        "basal",
                        "rate %.2f U/h is not this app's basal pattern (%s); confirm setting the pattern to %.2f U/h all day " +
                            "(setPattern=true), or edit the basal pattern in Settings".format(
                            rateUe2PerHour / 100.0,
                            current.describe(PumpSettings.Setting.BASAL_PATTERN),
                            rateUe2PerHour / 100.0,
                        ),
                    )
                }
                val next = current.withPatternRange(PumpSettings.Pattern.BASAL, 0, PumpSettings.SLOTS, rateUe2PerHour)
                val written = applySettings(next, source).getOrElse { e -> return fail(source, "basal", "basal pattern write failed: ${e.message}") }
                if (!written.allAccepted) return fail(source, "basal", "basal pattern write refused: ${written.summary}")
                current = settings.current()
            }
        }
        val record = current.verifyRecord()
        val match = verifyRecord(current, source).getOrElse { e -> return fail(source, "basal", "verify command failed: ${e.message}") }
        if (!match) {
            return fail(
                source,
                "basal",
                "start refused: verifyTherapySettings (0x800F) answered 00 - the pump's stored settings differ from this " +
                    "app's. Configure (rewrite this app's settings to the pump) or import the settings this pump holds, then retry.",
            )
        }
        val start = link.commandWithToken(START_BASAL_OPCODE, record)
            .getOrElse { e -> return fail(source, "basal", "startBasal failed: ${e.message}") }
        nack(start)?.let { return fail(source, "basal", "startBasal NACK: $it") }
        val text = "verify=01; startBasal accepted (0x8100); confirm the basal rate in the next status"
        progress.record(source, "basal", text) {
            it.copy(basalStartSent = true, basalStartAtMs = System.currentTimeMillis(), newCassette = false)
        }
        return Result.success(text)
    }

    // ---- Settings: verify, configure, per-setting writes ---------------------------------------

    /**
     * `verifyTherapySettings` (0x800F, no prefix) with this app's record. Returns true for 01 (the pump
     * holds exactly these settings), false for 00. Read-only; records the answer for the wizards, and a
     * `01` clears the "not written yet" mark of every setting the record proves ([SettingsLedger.verified]).
     */
    suspend fun verify(source: String): Result<Boolean> {
        if (!link.state.value.armed) return Result.failure(IllegalStateException("not armed"))
        return verifyRecord(settings.current(), source)
    }

    private suspend fun verifyRecord(sent: PumpSettings, source: String): Result<Boolean> {
        val f = link.command(VERIFY_OPCODE, sent.verifyRecord()).getOrElse { return Result.failure(it) }
        if (f.opcode != 0x808F || f.payload.isEmpty()) {
            val text = "verify: unexpected answer 0x%04X %s".format(f.opcode, f.payload.toHexString())
            progress.record(source, "verify", text)
            return Result.failure(IllegalStateException(text))
        }
        val match = f.payload[0].toInt() == 1
        settings.markVerified(sent, match)
        progress.record(source, "verify", if (match) "verify=01: the pump holds this app's settings" else "verify=00: the pump's settings differ from this app's") {
            it.copy(lastVerifyMatch = match, therapyVerifyMismatch = !match)
        }
        return Result.success(match)
    }

    /** What a batch of settings writes did. */
    data class WriteBatch(val results: List<SettingWriteResult>, val verifyMatch: Boolean?, val configurationState: Long?) {
        val allAccepted: Boolean get() = results.all { it.accepted }
        val summary: String
            get() = results.filter { !it.skipped }.let { sent -> "${sent.count { it.accepted }}/${sent.size} writes accepted" } +
                results.filter { it.skipped }.let { kept ->
                    if (kept.isEmpty()) "" else "; " + kept.joinToString { it.setting.title } + " unchanged, not rewritten"
                } +
                results.filter { !it.accepted }.let { bad -> if (bad.isEmpty()) "" else " (refused: " + bad.joinToString { "${it.setting.title}: ${it.outcome}" } + ")" } +
                (configurationState?.let { "; configurationState 0x%04X".format(it) } ?: "") +
                when (verifyMatch) { true -> "; verify 01"; false -> "; verify 00"; null -> "" }
    }

    /**
     * Configure pump: write every stored setting (all 20, in the order that took a bench pump to
     * `configurationState 0x1FFF`), each once, then wait for the next status and re-verify.
     *
     * A refused write (NACK) is recorded and the run continues, so the report shows exactly which writes
     * landed; a write whose answer was lost (outcome unknown) ends the run, and the operator decides
     * whether to run it again. Writes the pump's firmware is too old for are skipped and reported.
     *
     * While basal runs the pump refuses the delivery-limits write (`0x13ED`), so it is handled by
     * [LimitsWrite]: not rewritten when the pump holds the value, the whole run refused (nothing sent)
     * when it does not, and settled by the closing verify when that is unknown.
     */
    suspend fun configure(source: String, onWrite: (SettingWriteResult) -> Unit = {}): Result<WriteBatch> {
        val g = gate(PairingFlow.Action.CONFIGURE)
        if (!g.allowed) {
            progress.record(source, "configure", blocked(g))
            return Result.failure(IllegalStateException(blocked(g)))
        }
        conditions().refusal(PumpConditions.CommandClass.SETTINGS_WRITE)?.let {
            progress.record(source, "configure", it)
            return Result.failure(IllegalStateException(it))
        }
        val s = settings.current()
        s.problems().takeIf { it.isNotEmpty() }?.let {
            val text = "this app's settings are invalid: " + it.joinToString("; ")
            progress.record(source, "configure", text)
            return Result.failure(IllegalStateException(text))
        }
        limitsRefusal(PumpSettings.Setting.entries)?.let {
            progress.record(source, "configure", it)
            return Result.failure(IllegalStateException(it))
        }
        progress.record(source, "configure", "configure: writing ${PumpSettings.Setting.entries.size} settings") {
            it.copy(configureReport = emptyList())
        }
        val batch = writeBatch(s, PumpSettings.Setting.entries, source, onWrite)
        progress.record(source, "configure", "configure: " + batch.summary) { it.copy(configureReport = batch.results) }
        return Result.success(batch)
    }

    /** How this batch handles the delivery-limits write on the pump as it is now. */
    private fun limitsWrite(which: Collection<PumpSettings.Setting>): LimitsWrite =
        if (PumpSettings.Setting.DELIVERY_LIMITS !in which) LimitsWrite.SEND
        else LimitsWrite.decide(PumpConditions.basalRunning(link.state.value), settings.pumpHolds(PumpSettings.Setting.DELIVERY_LIMITS))

    /** The refusal text when [which] would change the delivery limits on a delivering pump; null otherwise. */
    private fun limitsRefusal(which: Collection<PumpSettings.Setting>): String? =
        if (limitsWrite(which) == LimitsWrite.NEEDS_BASAL_STOPPED) LIMITS_NEED_BASAL_STOPPED else null

    /**
     * Write [order] of [s] (the delivery limits per [limitsWrite]), wait for the configuration state, and
     * re-verify. Callers refuse [LimitsWrite.NEEDS_BASAL_STOPPED] first ([limitsRefusal]).
     */
    private suspend fun writeBatch(
        s: PumpSettings,
        order: List<PumpSettings.Setting>,
        source: String,
        onWrite: (SettingWriteResult) -> Unit = {},
    ): WriteBatch {
        val limits = PumpSettings.Setting.DELIVERY_LIMITS
        val decision = limitsWrite(order)
        val send = if (decision == LimitsWrite.SEND) order else order - limits
        val results = writeSettings(s, send, source, onWrite).toMutableList()
        val batch = finishBatch(results, source)
        if (decision == LimitsWrite.SEND) return batch
        val value = s.encode(limits).toHexString()
        val r = when {
            decision == LimitsWrite.SKIP_UNCHANGED ->
                SettingWriteResult(limits, "unchanged: the pump already holds these limits, so they are not rewritten while basal runs", true, value, skipped = true)
            batch.verifyMatch == true ->
                SettingWriteResult(limits, "unchanged (verify 01): the pump holds these limits, so they are not rewritten while basal runs", true, value, skipped = true)
            else ->
                SettingWriteResult(
                    limits,
                    "not written: the pump refuses delivery limits while basal runs, and verify did not confirm it holds these. " +
                        "Change them with basal stopped: $LIMITS_WIZARD_HINT",
                    false,
                    value,
                )
        }
        results += r
        onWrite(r)
        progress.record(source, "settings-write", "${limits.title} (0x%04X): %s".format(limits.opcode, r.outcome))
        return batch.copy(results = results.toList())
    }

    /**
     * Store [next] and write the settings that changed (delivery limits first when they changed, because
     * the basal and carb pattern messages carry the max basal rate), then re-verify. An edit normally
     * changes exactly one setting.
     */
    suspend fun applySettings(next: PumpSettings, source: String): Result<WriteBatch> {
        next.problems().takeIf { it.isNotEmpty() }?.let {
            val text = "not saved: " + it.joinToString("; ")
            progress.record(source, "settings", text)
            return Result.failure(IllegalArgumentException(text))
        }
        val changed = SettingsStore.changedSettings(settings.current(), next)
        settings.replace(next)
        if (changed.isEmpty()) {
            return Result.success(WriteBatch(emptyList(), null, link.state.value.configurationState)).also {
                progress.record(source, "settings", "no change to write")
            }
        }
        return writeStored(changed, source)
    }

    /** Write the stored value of [which] settings (e.g. the ones still marked unwritten), then re-verify. */
    suspend fun writeStored(which: Collection<PumpSettings.Setting>, source: String): Result<WriteBatch> {
        if (!link.state.value.armed) {
            val text = "saved in the app; not written (not armed). Write it from Settings once armed."
            progress.record(source, "settings", text)
            return Result.failure(IllegalStateException(text))
        }
        conditions().refusal(PumpConditions.CommandClass.SETTINGS_WRITE)?.let {
            val text = "saved in the app; not written: $it"
            progress.record(source, "settings", text)
            return Result.failure(IllegalStateException(text))
        }
        limitsRefusal(which)?.let {
            val text = "saved in the app; not written: $it"
            progress.record(source, "settings", text)
            return Result.failure(IllegalStateException(text))
        }
        val order = which.sortedWith(compareBy({ it != PumpSettings.Setting.DELIVERY_LIMITS }, { it.ordinal }))
        val batch = writeBatch(settings.current(), order, source)
        progress.record(source, "settings", "settings: " + batch.summary) { it.copy(configureReport = batch.results) }
        return Result.success(batch)
    }

    /**
     * The "Change delivery limits" write, with basal stopped: the delivery limits plus every setting still
     * marked unwritten (the basal and carb patterns carry the max basal rate), limits first, then
     * re-verify. Refused while basal runs: the pump would refuse the limits.
     */
    suspend fun writeLimits(source: String): Result<WriteBatch> {
        if (PumpConditions.basalRunning(link.state.value)) {
            val text = "not written: basal is running, and the pump refuses delivery limits while it runs. Suspend insulin delivery first."
            progress.record(source, "settings", text)
            return Result.failure(IllegalStateException(text))
        }
        return writeStored(settings.unwritten.value + PumpSettings.Setting.DELIVERY_LIMITS, source)
    }

    private suspend fun writeSettings(
        s: PumpSettings,
        which: List<PumpSettings.Setting>,
        source: String,
        onWrite: (SettingWriteResult) -> Unit = {},
    ): List<SettingWriteResult> {
        val ris = link.state.value.risMessagesVersion
        val results = mutableListOf<SettingWriteResult>()
        for ((i, setting) in which.withIndex()) {
            val value = s.encode(setting)
            check(value.size == setting.valueLength) { "${setting.title} encodes to ${value.size} bytes, expected ${setting.valueLength}" }
            val notSent = RisGate.notSentReason(setting.opcode, ris)
            val r = if (notSent != null) {
                SettingWriteResult(setting, "skipped: $notSent", false, value.toHexString())
            } else {
                when (val o = link.sendTherapy(setting.opcode, value)) {
                    is TherapyOutcome.Accepted -> SettingWriteResult(setting, "accepted", true, value.toHexString())
                    is TherapyOutcome.Nacked -> SettingWriteResult(setting, "refused: " + o.description, false, value.toHexString())
                    is TherapyOutcome.OutcomeUnknown -> SettingWriteResult(setting, "outcome unknown (no answer)", false, value.toHexString())
                    is TherapyOutcome.Failed -> SettingWriteResult(setting, "not sent: " + o.reason, false, value.toHexString())
                }
            }
            results += r
            if (r.accepted) settings.markWritten(setting, r.valueHex)
            onWrite(r)
            progress.record(source, "settings-write", "${setting.title} (0x%04X, %d B): %s".format(setting.opcode, value.size, r.outcome)) {
                it.copy(configureReport = results.toList())
            }
            if (r.outcome.startsWith("outcome unknown") || r.outcome.startsWith("not sent")) break
            if (i < which.lastIndex) delay(WRITE_SPACING_MS)
        }
        return results
    }

    private suspend fun finishBatch(results: List<SettingWriteResult>, source: String): WriteBatch {
        // configurationState follows the writes within a status push or two.
        val deadline = System.currentTimeMillis() + CONFIG_SETTLE_MS
        while (System.currentTimeMillis() < deadline) {
            link.awaitNextStatus(2_000)
            if (link.state.value.configurationState == PumpConditions.CONFIGURED) break
        }
        val match = if (link.state.value.armed && !link.state.value.commandPath.blocksTherapy) verify(source).getOrNull() else null
        return WriteBatch(results, match, link.state.value.configurationState)
    }

    // ---- Recovery commands (shared by the recovery wizards and REST) ---------------------------

    /** Live pump conditions (the blocking table). */
    fun conditions(): PumpConditions.Result = PumpConditions.evaluate(
        PumpConditions.Input(
            connected = ble.status.value.state == LinkState.CONNECTED,
            ltssStored = PairingFlow.ltssHexValid(prefs.ltss),
            state = link.state.value,
            lowInsulinUe2 = settings.current().lowInsulinUe2,
        ),
    )

    /** Start a recovery wizard's record of choices (keeps nothing from an earlier recovery). */
    fun beginRecovery(wizard: String, source: String): Result<String> {
        progress.record(source, "recovery", "recovery started: $wizard") {
            it.copy(recovery = RecoveryChoices(wizard = wizard, resetCountAtStart = link.state.value.resetCount))
        }
        return Result.success("recovery started: $wizard")
    }

    /** Record an answer in the recovery wizard ("same cassette or new one?", "line fixed or set changed?"). */
    fun recoveryChoice(sameCassette: Boolean?, lineFixed: Boolean?, source: String): Result<String> {
        val p = progress.state.value.recovery
        val next = p.copy(sameCassette = sameCassette ?: p.sameCassette, lineFixed = lineFixed ?: p.lineFixed)
        val newSetUp = next.sameCassette == false || next.lineFixed == false
        val text = "recovery choice: " + listOfNotNull(
            next.sameCassette?.let { if (it) "same cassette" else "new cassette" },
            next.lineFixed?.let { if (it) "line fixed" else "infusion set changed" },
        ).joinToString(", ") + if (newSetUp) " -> new-cassette set-up" else ""
        progress.record(source, "recovery-choice", text) {
            val base = it.copy(recovery = next)
            // A new cassette (or a changed infusion set) needs the full set-up: same as beginNewCassette.
            if (newSetUp) base.copy(newCassette = true, fillDeclaredUe2 = null, primingStarted = false, primingStopped = false, primeCompleted = false, basalStartSent = false, cannulaFillHandled = false) else base
        }
        return Result.success(text)
    }

    /** Start a new-cassette set-up: fill and prime are needed even if the old cassette was primed. */
    fun beginNewCassette(source: String): Result<String> {
        val text = "new-cassette set-up started: attach the new cassette, then fill and prime"
        progress.record(source, "new-cassette", text) {
            it.copy(
                newCassette = true, fillDeclaredUe2 = null, primingStarted = false, primingStopped = false,
                primeCompleted = false, basalStartSent = false, cannulaFillHandled = false,
            )
        }
        return Result.success(text)
    }

    /** stopBasal 0x8103 (therapy number only). A stop: only "not armed" refuses it. */
    suspend fun stopBasal(source: String): Result<String> {
        val o = link.sendTherapy(STOP_BASAL_OPCODE, ByteArray(0))
        return outcome(source, "stop-basal", o, "stopBasal accepted (0x8103): it also ends a running temp basal, and stops a running bolus " +
            "(the pump raises 409-0003 Interrupted Bolus); confirm the basal rate 0 in the next status") {
            it.copy(basalStartSent = false, recovery = it.recovery.copy(basalStopped = true))
        }
    }

    /** Resume basal after a stop or a restart: verify then startBasal, from the stored settings. */
    suspend fun resumeBasal(source: String): Result<String> = basal(null, source)

    /**
     * alarmReset 0x0D00 (therapy number only). Accepted only while status byte 90 = 1; the pump then
     * restarts (alarm cleared) and the session re-arms on the same link by itself.
     */
    suspend fun alarmReset(source: String): Result<String> {
        conditions().refusal(PumpConditions.CommandClass.ALARM_RESET)?.let { return fail(source, "alarm-reset", it) }
        val o = link.alarmReset()
        return outcome(source, "alarm-reset", o, "alarmReset accepted (0x0D80): the pump restarts; the app re-arms on this link by itself, then the pump self-tests the cassette") {
            it.copy(recovery = it.recovery.copy(alarmResetSent = true))
        }
    }

    /**
     * silenceAlarms 0x0700 (therapy number only): silence a sounding pump alarm. Not yet sent on the
     * bench; the effect is read from status byte 91 (alarm audio bit 0x04).
     */
    suspend fun silenceAlarms(source: String): Result<String> {
        conditions().refusal(PumpConditions.CommandClass.SILENCE_ALARM)?.let { return fail(source, "silence", it) }
        val o = link.sendTherapy(SILENCE_ALARMS_OPCODE, ByteArray(0))
        return outcome(source, "silence", o, "silenceAlarms accepted (0x0780); confirm the alarm audio bit clears in status byte 91")
    }

    /**
     * Battery change, keeping the cassette: batteryChange 0x8805 (therapy number only) before the battery
     * comes out. Refused while basal runs: stop basal first. Refused on pump firmware below RIS messages
     * 13.54 ([RisGate]): nothing else is sent in its place. What 0x8805 does on the pump itself is not yet
     * confirmed on the bench.
     */
    suspend fun batteryChange(source: String): Result<String> {
        conditions().refusal(PumpConditions.CommandClass.CHANGE_MODE)?.let { return fail(source, "battery-change", it) }
        if (link.state.value.basalRunning) {
            return fail(source, "battery-change", "basal is running: stop basal (Suspend Insulin Delivery) first")
        }
        batteryChangeRefusal(link.state.value.risMessagesVersion)?.let { return fail(source, "battery-change", it) }
        val o = link.sendTherapy(BATTERY_CHANGE_OPCODE, ByteArray(0))
        return outcome(
            source, "battery-change", o,
            "batteryChange accepted (0x8805): remove the cassette, change the battery, attach the same cassette",
        ) { it.copy(recovery = it.recovery.copy(changeCommandSent = true)) }
    }

    /** cassetteChange 0x8804 (therapy number only): tell the pump a cassette change starts. Stop basal first. */
    suspend fun cassetteChange(source: String): Result<String> {
        conditions().refusal(PumpConditions.CommandClass.CHANGE_MODE)?.let { return fail(source, "cassette-change", it) }
        if (link.state.value.basalRunning) {
            return fail(source, "cassette-change", "basal is running: stop basal (Suspend Insulin Delivery) first")
        }
        val o = link.sendTherapy(CASSETTE_CHANGE_OPCODE, ByteArray(0))
        return outcome(source, "cassette-change", o, "cassetteChange accepted (0x8884): the pump enters cassette-change mode until it restarts") {
            it.copy(recovery = it.recovery.copy(changeCommandSent = true), newCassette = true)
        }
    }

    /** adjustStartingCassetteVolume 0x8002 (u16, 0.01 U): correct the declared volume of the attached cassette. */
    suspend fun adjustCassetteVolume(volumeUe2: Int, source: String): Result<String> {
        if (volumeUe2 !in 1..30000) return fail(source, "adjust-volume", "volume must be 0.01-300.00 U")
        conditions().refusal(PumpConditions.CommandClass.FILL)?.let { return fail(source, "adjust-volume", it) }
        val o = link.sendTherapy(ADJUST_VOLUME_OPCODE, u16Le(volumeUe2))
        return outcome(source, "adjust-volume", o, "adjustStartingCassetteVolume accepted (0x8082, %.2f U); confirm the reservoir in the next status".format(volumeUe2 / 100.0))
    }

    /** clearPumpAlert 0x0400 (therapy number + u16 alert mask). */
    suspend fun clearAlert(mask: Int, source: String): Result<String> {
        if (mask !in 1..0xFFFF) return fail(source, "clear-alert", "mask must be 0x0001-0xFFFF")
        val o = link.sendTherapy(CLEAR_ALERT_OPCODE, u16Le(mask))
        return outcome(source, "clear-alert", o, "clearPumpAlert accepted (mask 0x%04X)".format(mask))
    }

    /** clearPumpNotice 0x0402 (therapy number + u16 notice mask). */
    suspend fun clearNotice(mask: Int, source: String): Result<String> {
        if (mask !in 1..0xFFFF) return fail(source, "clear-notice", "mask must be 0x0001-0xFFFF")
        val o = link.sendTherapy(CLEAR_NOTICE_OPCODE, u16Le(mask))
        return outcome(source, "clear-notice", o, "clearPumpNotice accepted (mask 0x%04X)".format(mask))
    }

    /**
     * Re-arm on the existing link with the stored key (after a pump restart, or when the automatic re-arm
     * failed), then prove the command path with a read-only log read.
     */
    suspend fun rearm(source: String): Result<String> {
        val ltss = prefs.ltss
        if (!PairingFlow.ltssHexValid(ltss)) return fail(source, "rearm", "no valid key (LTSS) stored - use the New phone wizard to enter it")
        if (ble.status.value.state != LinkState.CONNECTED) return fail(source, "rearm", "not connected - reconnect first")
        // Single-flight: an automatic re-arm under way is waited for, not doubled. Then one read-only command
        // must be answered; if it is not, the app re-arms once more by itself and reports.
        val trigger = if (source == AUTO) RearmGuard.Trigger.RECONNECT else RearmGuard.Trigger.MANUAL
        val r = link.rearmAndProve(ltss, trigger)
        if (link.state.value.armed) progress.resetAfterArm("re-armed")
        return r.fold(
            onSuccess = { ok(source, "rearm", it) },
            onFailure = { fail(source, "rearm", it.message ?: "re-arm failed") },
        )
    }

    /**
     * Calculator bolus with an optional BG and carbs (bench): `0x8400` (BG only) or `0x8401` (carbs, with or
     * without a BG), sent once. The pump derives the bolus category from the fields (BG only 3, carbs only 2,
     * both 4) and logs them; they also become inputs to the pump's own loop, so keep the loop off.
     */
    suspend fun calculatorBolus(ue2: Int, bgE2: Int, carbsGrams: Int, source: String): Result<String> {
        val max = settings.current().maxBolusUe2
        com.infusionset.twiistoff.protocol.BolusPayload.amountProblem(ue2, max)?.let {
            return fail(source, "calculator-bolus", "$it; a bolus must be %.2f-%.2f U".format(
                com.infusionset.twiistoff.protocol.BolusPayload.MIN_BOLUS_UE2 / 100.0, max / 100.0))
        }
        if (bgE2 !in 0..60000) return fail(source, "calculator-bolus", "BG must be 0-600 mg/dL")
        if (carbsGrams !in 0..300) return fail(source, "calculator-bolus", "carbs must be 0-300 g")
        conditions().refusal(PumpConditions.CommandClass.BOLUS)?.let { return fail(source, "calculator-bolus", it) }
        val (opcode, value) = if (carbsGrams > 0) {
            com.infusionset.twiistoff.protocol.BolusPayload.MEAL_OPCODE to com.infusionset.twiistoff.protocol.BolusPayload.buildMealUe2(ue2, bgE2, carbsGrams)
        } else {
            0x8400 to com.infusionset.twiistoff.protocol.BolusPayload.buildUe2(ue2, bgE2 = bgE2)
        }
        val o = link.sendTherapy(opcode, value)
        return outcome(
            source, "calculator-bolus", o,
            "0x%04X accepted: %.2f U".format(opcode, ue2 / 100.0) +
                (if (bgE2 > 0) ", BG %.0f mg/dL".format(bgE2 / 100.0) else "") +
                (if (carbsGrams > 0) ", carbs $carbsGrams g" else "") + "; confirm the bolus in the next status and History",
        )
    }

    /** Store a key (LTSS) for this pump (new phone / reinstall). Local only; arm uses it next. */
    fun storeLtss(ltssHex: String, source: String): Result<String> {
        PairingFlow.ltssHexProblem(ltssHex)?.let { return fail(source, "store-key", it) }
        if (ltssHex.isBlank()) return fail(source, "store-key", "key (LTSS) required")
        prefs.ltss = PairingFlow.normalizeHex(ltssHex)
        return ok(source, "store-key", "key stored in this app (never shown again); arm to use it")
    }

    private fun outcome(
        source: String,
        action: String,
        o: TherapyOutcome,
        acceptedText: String,
        mutate: (SetupProgress.Progress) -> SetupProgress.Progress = { it },
    ): Result<String> = when (o) {
        is TherapyOutcome.Accepted -> {
            progress.record(source, action, acceptedText, mutate)
            Result.success(acceptedText)
        }
        is TherapyOutcome.Nacked -> fail(source, action, "refused: " + o.description)
        is TherapyOutcome.OutcomeUnknown -> fail(source, action, o.summary + " - read the status and the pump log before deciding; nothing was resent")
        is TherapyOutcome.Failed -> fail(source, action, "not sent: " + o.reason)
    }

    private fun ByteArray.toHexString(): String = joinToString("") { "%02X".format(it) }

    /** Optional cannula fill: startCannulaFill 0x820A (hundredths of a unit, reason 0). */
    suspend fun cannulaFill(volumeUe2: Int, source: String): Result<String> {
        if (volumeUe2 !in 1..CANNULA_FILL_MAX_UE2) {
            return fail(source, "cannula-fill", "units must be 0.01-0.70 U (the pump refuses more)")
        }
        val g = gate(PairingFlow.Action.CANNULA_FILL)
        if (!g.allowed) return fail(source, "cannula-fill", blocked(g))
        if (g.alreadyDone) return ok(source, "cannula-fill", "cannula fill already started/stopped/skipped")
        conditions().refusal(PumpConditions.CommandClass.CANNULA_FILL)?.let { return fail(source, "cannula-fill", it) }
        val f = link.commandWithToken(CANNULA_FILL_OPCODE, u16Le(volumeUe2) + byteArrayOf(0))
            .getOrElse { e -> return fail(source, "cannula-fill", "command failed: ${e.message}") }
        nack(f)?.let { return fail(source, "cannula-fill", "NACK: $it") }
        val text = "cannula fill started (0x820A, %.2f U); stop with 0x8202".format(volumeUe2 / 100.0)
        progress.record(source, "cannula-fill", text) { it.copy(cannulaFillHandled = true) }
        return Result.success(text)
    }

    /** Stop a running cannula fill: stopCannulaFillBolus 0x8202 (safety path, always allowed when armed). */
    suspend fun stopCannulaFill(source: String): Result<String> {
        val g = gate(PairingFlow.Action.STOP_CANNULA_FILL)
        if (!g.allowed) return fail(source, "stop-cannula-fill", blocked(g))
        val f = link.commandWithToken(STOP_CANNULA_FILL_OPCODE, ByteArray(0))
            .getOrElse { e -> return fail(source, "stop-cannula-fill", "command failed: ${e.message}") }
        nack(f)?.let { return fail(source, "stop-cannula-fill", "NACK: $it") }
        val text = "stop cannula fill sent (0x8202); confirm in pumpStatus/history"
        progress.record(source, "stop-cannula-fill", text) { it.copy(cannulaFillHandled = true) }
        return Result.success(text)
    }

    /** Mark the optional cannula fill as deliberately skipped (no pump command). */
    fun skipCannulaFill(source: String): Result<String> {
        val g = gate(PairingFlow.Action.CANNULA_FILL)
        if (!g.allowed) return fail(source, "skip-cannula-fill", blocked(g))
        val text = "cannula fill marked skipped"
        progress.record(source, "skip-cannula-fill", text) { it.copy(cannulaFillHandled = true) }
        return Result.success(text)
    }

    // ---- Automatic reconnect (start-up, the Reconnect button, POST /setup/reconnect) -----------

    /** The remembered pump (address, name), or null when none is remembered. */
    fun rememberedPump(): Pair<String, String?>? =
        prefs.lastPumpAddress.takeIf { it.isNotBlank() }?.let { it to prefs.lastPumpName.takeIf { n -> n.isNotBlank() } }

    /**
     * "Forget this pump": the app stops reconnecting to it by itself. The key (LTSS) and Android's bond
     * stay; Forget bond on Connect removes the bond.
     */
    fun forgetPump(source: String): Result<String> {
        prefs.forgetPump()
        return ok(source, "forget-pump", "remembered pump forgotten: the app no longer reconnects to it by itself (the key and the bond stay)")
    }

    /**
     * The automatic reconnect's steps, on this runner's own stage methods (source "auto"), so the
     * reconnect follows exactly the path the Connect page and REST take. Nothing here touches delivery.
     */
    fun reconnectSteps(permissionsGranted: () -> Boolean): AutoReconnect.Steps = object : AutoReconnect.Steps {
        override fun snapshot(): AutoReconnect.Snapshot {
            val i = input()
            val remembered = prefs.lastPumpAddress.takeIf { it.isNotBlank() }
            // The bond of the pump this run talks to: the connected one, else the address it would connect to.
            val address = ble.status.value.address?.takeIf { i.connected } ?: remembered?.let { target() }
            return AutoReconnect.Snapshot(
                enabled = prefs.autoReconnect,
                ltssValid = PairingFlow.ltssHexValid(prefs.ltss),
                rememberedAddress = remembered,
                permissionsGranted = permissionsGranted(),
                connected = i.connected,
                registrationAcknowledged = i.registrationAcknowledged,
                armed = i.armed,
                statusSeen = i.pumpStatusSeen,
                bonded = address?.let { ble.bond.bondedOrUnknown(it) },
                pairingRequested = ble.bond.request.value != null,
                offReason = prefs.autoReconnectOffReason,
                pathHeld = link.state.value.commandPath.blocksTherapy,
                pathProven = link.state.value.commandPath == CommandPath.PROVEN,
            )
        }

        private fun target(): String =
            AutoReconnect.pickAddress(prefs.lastPumpAddress, prefs.lastPumpName.takeIf { it.isNotBlank() }, ble.bond.bondedAddresses())

        override suspend fun connect(): Result<String> =
            this@SetupRunner.connect(target(), AUTO, preferName = prefs.lastPumpName.takeIf { it.isNotBlank() })

        /**
         * The pump does not match the stored session: turn the start-up reconnect off (keeping the reason),
         * decline a pending pairing request so a fresh pairing starts clean, and drop the link this run made.
         */
        override fun disableForInvalidState(reason: String) {
            prefs.turnOffAutoReconnect(reason)
            ble.bond.cancelPin()
            link.reset("auto-reconnect-off")
            ble.disconnect()
            progress.record(AUTO, "reconnect", "automatic reconnect turned itself off: $reason")
        }

        override fun acknowledgeRegistration(): Result<String> = this@SetupRunner.acknowledgeRegistration(AUTO, alreadyRegistered = true)

        override suspend fun arm(): Result<String> = this@SetupRunner.arm(null, AUTO)

        override suspend fun rearm(): Result<String> = this@SetupRunner.rearm(AUTO)

        override suspend fun provePath(): Result<String> = link.provePath().also { r ->
            progress.record(AUTO, "reconnect", r.fold({ it }, { "command path not proven: ${it.message}" }))
        }

        override suspend fun awaitStatus(timeoutMs: Long): Boolean {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                if (link.state.value.pumpState != null) return true
                link.awaitNextStatus(minOf(2_000L, timeoutMs))
            }
            return link.state.value.pumpState != null
        }

        override suspend fun readiness(): String = link.readinessDetail().verdict.also {
            progress.record(AUTO, "reconnect", "reconnected and armed: $it")
        }

        override fun needsSetUp(): Boolean = AutoReconnect.needsSetUp(link.state.value)
    }

    /** Reset the app-tracked stage story (call at a link boundary: connect / disconnect). */
    fun resetStages(reason: String) = progress.reset(reason)

    /** Reset only the post-arm stage flags, keeping the registration decision ARM needs. */
    fun resetAfterArm(reason: String) = progress.resetAfterArm(reason)

    // ---- helpers ------------------------------------------------------------------------------

    /** Half-hour slot (0..47) for the pump's current time; slot 0 when the clock is unknown. */
    private fun currentHalfHourSlot(): Int {
        val t = link.state.value.pumpTimeUtcSeconds ?: return 0
        val tz = link.state.value.timeOffsetMinutes ?: 0
        val minutes = (t / 60) + tz
        return ((minutes / 30) % 48).toInt()
    }

    private fun blocked(g: PairingFlow.Gate): String = "blocked at ${g.stage.name}: ${g.reason}"

    private fun nack(f: TwiistChannel.Frame): String? =
        if (f.opcode == 0xFF80) ProtocolStatus.describeNack(f.payload) else null

    private fun u16Le(v: Int): ByteArray =
        byteArrayOf((v and 0xFF).toByte(), ((v shr 8) and 0xFF).toByte())

    private fun ok(source: String, action: String, message: String): Result<String> {
        progress.record(source, action, message)
        return Result.success(message)
    }

    private fun fail(source: String, action: String, message: String): Result<String> {
        progress.record(source, action, message)
        // Every failure says why, on the phone too (REST-driven ones included). The automatic reconnect has
        // its own banner, so its intermediate failures do not pop up.
        if (source != AUTO) link.activity.actionFailed(action, message)
        return Result.failure(IllegalStateException(message))
    }

    companion object {
        private val ADDRESS_RE = Regex("^([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}$")
        private val PIN_RE = Regex("^\\d{6}$")

        /** The driver name the automatic reconnect records its stages under. */
        const val AUTO = "auto"

        const val FILL_OPCODE = 0x8003
        const val RESET_PRIME_OPCODE = 0x8903
        const val PRIME_OPCODE = 0x8900
        const val STOP_PRIME_OPCODE = 0x8901
        const val PRIME_COMPLETE_OPCODE = 0x8902
        const val VERIFY_OPCODE = 0x800F
        const val START_BASAL_OPCODE = 0x8100
        const val CANNULA_FILL_OPCODE = 0x820A
        const val STOP_CANNULA_FILL_OPCODE = 0x8202
        const val STOP_BASAL_OPCODE = 0x8103
        /** The pump refuses a cannula fill above 0.70 U. */
        const val CANNULA_FILL_MAX_UE2 = 70
        const val SILENCE_ALARMS_OPCODE = 0x0700
        const val BATTERY_CHANGE_OPCODE = 0x8805

        /**
         * Why a battery change is refused on pump firmware [risMessages] (below 13.54), or null when it may be
         * sent. Nothing is sent in its place.
         */
        fun batteryChangeRefusal(risMessages: Int?): String? =
            RisGate.notSentReason(BATTERY_CHANGE_OPCODE, risMessages)?.let {
                "batteryChange $it, and sends nothing in its place"
            }
        const val CASSETTE_CHANGE_OPCODE = 0x8804
        const val ADJUST_VOLUME_OPCODE = 0x8002
        const val CLEAR_ALERT_OPCODE = 0x0400
        const val CLEAR_NOTICE_OPCODE = 0x0402

        /** How long a connect waits for GATT service discovery after the link is up. */
        const val GATT_DISCOVERY_MS = 8_000L

        /** Pause between two settings writes in a batch. */
        const val WRITE_SPACING_MS = 400L

        /** How long a batch waits for configurationState to follow the writes before verifying. */
        const val CONFIG_SETTLE_MS = 12_000L

        /** A startBasal counts as done for this long, until the status shows the rate. */
        const val BASAL_START_WINDOW_MS = 20_000L

        /** Where to change the delivery limits on a delivering pump (the wizard, and its REST routes). */
        const val LIMITS_WIZARD_HINT =
            "open Change delivery limits (Recovery), or over REST: POST /pump/stop-basal, POST /settings/write-limits, " +
                "POST /pump/resume-basal."

        /** Why a batch that changes the delivery limits is refused while basal runs. */
        const val LIMITS_NEED_BASAL_STOPPED =
            "the delivery limits differ from the pump's, and the pump takes new delivery limits only with basal " +
                "stopped (it refuses setDeliveryLimits 0x800A with 0x13ED while basal runs). Nothing was sent. To change " +
                "them: $LIMITS_WIZARD_HINT"
    }
}
