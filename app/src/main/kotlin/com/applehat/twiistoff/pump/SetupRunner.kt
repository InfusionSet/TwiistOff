package com.applehat.twiistoff.pump

import android.bluetooth.BluetoothDevice
import com.applehat.twiistoff.ble.LinkState
import com.applehat.twiistoff.ble.PumpBleManager
import com.applehat.twiistoff.protocol.ProtocolStatus
import com.applehat.twiistoff.protocol.TwiistChannel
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
            primeVolumeUe2 = session.primeVolumeUe2,
            cassetteVolumeUe2 = session.cassetteVolumeUe2,
            registrationState = p.registrationState,
            registrationAcknowledged = p.registrationAcknowledged,
            fillDeclaredUe2 = p.fillDeclaredUe2,
            primingStarted = p.primingStarted,
            primingStopped = p.primingStopped,
            primeCompleted = p.primeCompleted,
            basalStartSent = p.basalStartSent,
            therapyVerifyMismatch = p.therapyVerifyMismatch,
            cannulaFillHandled = p.cannulaFillHandled,
            blobAvailable = isBlobValid(),
        )
    }

    fun plan(): PairingFlow.Plan = PairingFlow.plan(input())

    fun gate(action: PairingFlow.Action): PairingFlow.Gate = PairingFlow.gate(input(), action)

    fun allGates(): Map<PairingFlow.Action, PairingFlow.Gate> {
        val input = input()
        return PairingFlow.Action.entries.associateWith { PairingFlow.gate(input, it) }
    }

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
    suspend fun connect(address: String?, source: String): Result<String> {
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
        val connected = ble.connectAndAwait(target)
        return if (connected) {
            ok(source, "connect", "connected to $target${ble.status.value.name?.let { " ($it)" } ?: ""}")
        } else {
            fail(source, "connect", "connect failed: ${ble.status.value.lastError ?: "link not established"}; re-open the pump advertising window")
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
        val state = link.arm(ltss)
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
     * (`startBasal` 0x8100 with the same 42-byte record).
     *
     * [rateUe2PerHour] is optional/validated: the pump delivers the app's stored 48-slot basal
     * pattern, so a caller-supplied rate must equal the current half-hour slot in that record,
     * otherwise the request is refused with an instruction to edit Settings first. TwiistOff will
     * never start basal at a rate the record does not contain (in particular it does not silently
     * write settings from a pairing endpoint).
     */
    suspend fun basal(rateUe2PerHour: Int?, source: String): Result<String> {
        val g = gate(PairingFlow.Action.BASAL)
        if (!g.allowed) return fail(source, "basal", blocked(g))
        if (g.alreadyDone) return ok(source, "basal", "basal already started")
        val values = settings.values()
        if (rateUe2PerHour != null) {
            if (rateUe2PerHour <= 0 || rateUe2PerHour > 1500) {
                return fail(source, "basal", "rate must be 0.01-15.00 U/h")
            }
            val slot = currentHalfHourSlot()
            val recorded = values.basal[slot].toInt() and 0xFFFF
            if (recorded != rateUe2PerHour) {
                return fail(
                    source,
                    "basal",
                    "rate %.2f U/h does not match the app's stored basal pattern at slot %d (%.2f U/h); " +
                        "edit the basal pattern in Settings (0x8019) first, or omit rate=".format(
                            rateUe2PerHour / 100.0,
                            slot,
                            recorded / 100.0,
                        ),
                )
            }
        }
        val record = TherapySettings.fullRecord(values)
        val verify = link.command(VERIFY_OPCODE, record)
            .getOrElse { e -> return fail(source, "basal", "verify command failed: ${e.message}") }
        val verified = verify.opcode == 0x808F && verify.payload.isNotEmpty() && verify.payload[0].toInt() == 1
        if (!verified) {
            // Not a dead end: record the mismatch so the wizard shows the Settings detour + retry.
            val detail = "start refused: verifyTherapySettings (0x800F) did not answer 01 (opcode 0x%04x, payload %s)".format(
                verify.opcode,
                verify.payload.joinToString("") { "%02X".format(it) },
            )
            progress.record(source, "basal", detail) { it.copy(therapyVerifyMismatch = true) }
            return Result.failure(
                IllegalStateException(
                    "$detail. The pump's stored therapy settings differ from this app's record. Open Settings, " +
                        "write/confirm the therapy settings (basal pattern 0x8019 and the rest of the 42-byte " +
                        "record), then retry - the wizard offers that link and retries verification automatically.",
                ),
            )
        }
        progress.record(source, "basal", "verify=01") { it.copy(therapyVerifyMismatch = false) }
        val start = link.commandWithToken(START_BASAL_OPCODE, record)
            .getOrElse { e -> return fail(source, "basal", "startBasal failed: ${e.message}") }
        nack(start)?.let { return fail(source, "basal", "startBasal NACK: $it") }
        val text = "verify=01; startBasal accepted (0x8100); confirm basalRate in pumpStatus bytes 42-43"
        progress.record(source, "basal", text) { it.copy(basalStartSent = true) }
        return Result.success(text)
    }

    /** Optional cannula fill: startCannulaFill 0x820A (hundredths of a unit, reason 0). */
    suspend fun cannulaFill(volumeUe2: Int, source: String): Result<String> {
        if (volumeUe2 !in 1..1000) {
            return fail(source, "cannula-fill", "units must be 0.01-10.00 U")
        }
        val g = gate(PairingFlow.Action.CANNULA_FILL)
        if (!g.allowed) return fail(source, "cannula-fill", blocked(g))
        if (g.alreadyDone) return ok(source, "cannula-fill", "cannula fill already started/stopped/skipped")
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
        return Result.failure(IllegalStateException(message))
    }

    companion object {
        private val ADDRESS_RE = Regex("^([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}$")
        private val PIN_RE = Regex("^\\d{6}$")

        const val FILL_OPCODE = 0x8003
        const val RESET_PRIME_OPCODE = 0x8903
        const val PRIME_OPCODE = 0x8900
        const val STOP_PRIME_OPCODE = 0x8901
        const val PRIME_COMPLETE_OPCODE = 0x8902
        const val VERIFY_OPCODE = 0x800F
        const val START_BASAL_OPCODE = 0x8100
        const val CANNULA_FILL_OPCODE = 0x820A
        const val STOP_CANNULA_FILL_OPCODE = 0x8202
    }
}
