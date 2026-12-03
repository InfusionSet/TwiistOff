package com.applehat.twiistoff

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import android.content.Context
import android.content.Intent
import com.applehat.twiistoff.ble.ConnectionStatus
import com.applehat.twiistoff.ble.MtuPolicy
import com.applehat.twiistoff.ble.PasskeyRequest
import com.applehat.twiistoff.export.SessionExport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.applehat.twiistoff.ble.GattCharacteristicModel
import com.applehat.twiistoff.ble.GattServiceModel
import com.applehat.twiistoff.ble.NotificationEvent
import com.applehat.twiistoff.ble.PumpBleManager
import com.applehat.twiistoff.ble.ScannedDevice
import com.applehat.twiistoff.ble.WriteResult
import com.applehat.twiistoff.protocol.RawCommand
import com.applehat.twiistoff.protocol.TwiistCommand
import com.applehat.twiistoff.protocol.parseHex
import com.applehat.twiistoff.pump.ReplacementData
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.launch
import timber.log.Timber

class MainViewModel(app: Application) : AndroidViewModel(app) {

    private val ble: PumpBleManager = (app as TwiistOffApp).bleManager

    /**
     * Shared pairing/setup stage executor. The Setup screen drives it with source="ui"; the REST
     * bridge drives the same object with source="rest", so both have identical semantics/ordering.
     */
    val setupRunner: com.applehat.twiistoff.pump.SetupRunner = (app as TwiistOffApp).setupRunner
    val setupProgress: StateFlow<com.applehat.twiistoff.pump.SetupProgress.Progress> =
        setupRunner.progress.state

    /** Increments on every live-refresh poll; lets the Setup screen recompose without a manual tap. */
    private val _setupTick = MutableStateFlow(0L)
    val setupTick: StateFlow<Long> = _setupTick.asStateFlow()

    val scanning = ble.scanning
    val status: StateFlow<ConnectionStatus> = ble.status
    val gatt: StateFlow<List<GattServiceModel>> = ble.gatt
    val subscribed = ble.subscribed
    val notifications = ble.notifications
    val bondState: StateFlow<Int?> = ble.bond.state
    val passkeyRequest: StateFlow<PasskeyRequest?> = ble.bond.request

    private val _showAll = MutableStateFlow(true)
    val showAll: StateFlow<Boolean> = _showAll.asStateFlow()

    /** Live pump protocol session (shared with the debug bridge). */
    val pumpLink: com.applehat.twiistoff.pump.PumpLink = (app as TwiistOffApp).pumpLink
    val pumpState: StateFlow<com.applehat.twiistoff.pump.PumpLink.State> = pumpLink.state

    /** Persisted therapy settings: the app record that verify compares against. */
    val settings: com.applehat.twiistoff.pump.SettingsStore = (app as TwiistOffApp).pumpSettings

    /** Local store: status samples + cached pump log records. */
    val history: com.applehat.twiistoff.pump.PumpHistoryStore = (app as TwiistOffApp).pumpHistory

    private val _pumpResult = MutableStateFlow<String?>(null)
    val pumpResult: StateFlow<String?> = _pumpResult.asStateFlow()

    fun storedLtss(): String = ble.prefs.ltss

    fun saveLtss(v: String) { ble.prefs.ltss = v }

    /**
     * Imported replacement / provisioning blob (uppercase hex), persisted so an operator can review
     * and later write it without the REST bridge. Saving is local only — the pump write stays behind
     * the existing two-step confirm ([writeReplacement]).
     */
    private val _storedBlob = MutableStateFlow(ble.prefs.replacementBlobHex)
    val storedBlob: StateFlow<String> = _storedBlob.asStateFlow()

    /** Validate, normalise and persist a pasted blob. Returns false when it is not a 608-610-byte blob. */
    fun storeBlob(hex: String): Boolean {
        val blob = ReplacementData.completeBlob(hex) ?: return false
        val normalized = blob.joinToString("") { "%02X".format(it) }
        ble.prefs.replacementBlobHex = normalized
        _storedBlob.value = normalized
        return true
    }

    fun clearStoredBlob() {
        ble.prefs.replacementBlobHex = ""
        _storedBlob.value = ""
    }

    fun armPump(ltssHex: String) = viewModelScope.launch {
        saveLtss(ltssHex)
        val st = pumpLink.arm(ltssHex)
        if (st.armed) {
            setupRunner.resetAfterArm("arm")
            setupRunner.progress.record("ui", "arm", "armed startSeq=${st.startSeq}")
        }
        _pumpResult.value = if (st.armed) "armed: startSeq=${st.startSeq}" else "arm failed: ${st.error}"
    }

    fun disconnectPump() {
        setupRunner.resetStages("disconnect")
        pumpLink.reset()
        _pumpResult.value = "pump link reset"
    }

    // ---- Setup stage controls ------------------------------------------------------------------
    //
    // Every control here calls the same `SetupRunner` method as the matching REST endpoint
    // (`/setup/...`), with source="ui" so the operator can see which driver last acted. Ordering is
    // enforced by `PairingFlow.gate`, not by these wrappers.

    /** Current state as the pure state machine sees it (for the live checklist). */
    fun setupInput(): com.applehat.twiistoff.pump.PairingFlow.Input = setupRunner.input()

    /** Whether the action may run now, plus the reason when blocked. */
    fun setupGate(action: com.applehat.twiistoff.pump.PairingFlow.Action) = setupRunner.gate(action)

    /**
     * Live refresh for the Setup screen: waits passively for the next `pumpStatus` broadcast (the
     * pump pushes it) and bumps [setupTick] so the checklist re-evaluates. Sends no command.
     */
    fun setupPoll() = viewModelScope.launch(Dispatchers.IO) {
        if (pumpLink.state.value.armed) pumpLink.awaitNextStatus(2_000)
        _setupTick.value = System.currentTimeMillis()
    }

    private fun runSetup(name: String, block: suspend () -> Result<String>) = viewModelScope.launch(Dispatchers.IO) {
        val r = runCatching { block() }.getOrElse { Result.failure(it) }
        _pumpResult.value = "$name: " + (r.getOrNull() ?: r.exceptionOrNull()?.message ?: "failed")
    }

    fun setupScan() = runSetup("scan") { setupRunner.scan("ui") }
    fun setupConnect(address: String?) = runSetup("connect") { setupRunner.connect(address, "ui") }
    fun setupBond(pin: String?) = runSetup("bond") { setupRunner.bond(pin, status.value.address, "ui") }
    fun setupArm(ltssHex: String) = runSetup("arm") { setupRunner.arm(ltssHex, "ui") }
    fun setupSelfCheck() = runSetup("selfcheck") { setupRunner.observeSelfCheck("ui") }
    fun setupProbeRegistration() = runSetup("registration-detect") {
        setupRunner.probeRegistration("ui").map { state -> "registration state: ${state.name}" }
    }
    fun setupAcknowledgeRegistration(alreadyRegistered: Boolean = true) = runSetup("registration-ack") {
        setupRunner.acknowledgeRegistration("ui", alreadyRegistered)
    }
    fun setupFill(volumeUe2: Int = com.applehat.twiistoff.pump.PairingFlow.FILL_300U_UE2) =
        runSetup("fill") { setupRunner.fill(volumeUe2, "ui") }
    fun setupPrime() = runSetup("prime") { setupRunner.prime("ui") }
    fun setupStopPrime() = runSetup("stop-prime") { setupRunner.stopPrime("ui") }
    fun setupPrimeComplete() = runSetup("prime-complete") { setupRunner.primeComplete("ui") }
    fun setupBasal(rateUe2PerHour: Int? = null) =
        runSetup("basal") { setupRunner.basal(rateUe2PerHour, "ui") }
    fun setupCannulaFill(volumeUe2: Int = com.applehat.twiistoff.pump.PairingFlow.CANNULA_FILL_DEFAULT_UE2) =
        runSetup("cannula-fill") { setupRunner.cannulaFill(volumeUe2, "ui") }
    fun setupStopCannulaFill() = runSetup("stop-cannula-fill") { setupRunner.stopCannulaFill("ui") }
    fun setupWriteBlob() = runSetup("write-blob") { setupRunner.writeBlob("ui") }
    fun setupImportBlob(hex: String) = runSetup("blob-import") {
        setupRunner.importBlob(hex, "ui").map { "stored ${it.size} B sha256 ${it.sha256}" }
    }
    fun setupClearBlob() {
        setupRunner.clearBlob("ui")
        _pumpResult.value = "blob: cleared"
    }
    fun setupSkipCannulaFill() {
        val r = setupRunner.skipCannulaFill("ui")
        _pumpResult.value = "skip-cannula-fill: " + (r.getOrNull() ?: r.exceptionOrNull()?.message ?: "failed")
    }

    // ---- Settings readback -------------------------------------------------------------------

    private val _loopConfig = MutableStateFlow<String?>(null)
    val loopConfig: StateFlow<String?> = _loopConfig.asStateFlow()

    /**
     * Read the pump's stored loop configuration: `loopGetConfig` (0x8701) is a Simple command with an
     * empty payload and answers 0x8781 with `safetyLimit, preMealLow, preMealHigh, workoutLow,
     * workoutHigh` (u16 LE each, mg/dL x 100). Verified live 2026-11-30.
     */
    fun readLoopConfig() = viewModelScope.launch(Dispatchers.IO) {
        pumpLink.command(0x8701, ByteArray(0)).fold(
            onSuccess = { f ->
                val p = f.payload
                if (p.size >= 10) {
                    fun u16(i: Int) = (p[i].toInt() and 0xFF) or ((p[i + 1].toInt() and 0xFF) shl 8)
                    _loopConfig.value = "safety %.0f mg/dL - pre-meal %.0f/%.0f - workout %.0f/%.0f".format(
                        u16(0) / 100.0, u16(2) / 100.0, u16(4) / 100.0, u16(6) / 100.0, u16(8) / 100.0,
                    )
                } else {
                    _loopConfig.value = "0x%04X: %s".format(f.opcode, p.joinToString("") { "%02X".format(it) })
                }
            },
            onFailure = { e -> _loopConfig.value = "read failed: ${e.message}" },
        )
    }

    // ---- Delivery stop (safety) ----------------------------------------------------------------

    /**
     * Stop basal delivery: `stopBasal` (0x8103), a Therapy command whose payload is only the therapy
     * number. Verified live 2026-11-30: basal rate went 2.00 U/h -> 0, answer 0x8183.
     */
    fun stopBasal() = viewModelScope.launch(Dispatchers.IO) {
        pumpLink.commandWithToken(0x8103, ByteArray(0)).fold(
            onSuccess = { f -> _pumpResult.value = "stopBasal 0x%04X".format(f.opcode) },
            onFailure = { e -> _pumpResult.value = "stopBasal failed: ${e.message}" },
        )
    }

    /**
     * Resume basal after a suspend: verify the therapy record (`verifyTherapySettings` 0x800F must
     * answer 01) then `startBasal` (0x8100) with the same 42-byte record. Runs both in ONE coroutine
     * so the two commands are serialised on the shared channel (firing them as separate launches would
     * race on the pending-response channel). Reuses [PumpLink]; adds no protocol.
     */
    fun resumeBasal() = viewModelScope.launch(Dispatchers.IO) {
        val record = com.applehat.twiistoff.pump.TherapySettings.fullRecord(settings.values())
        val verify = pumpLink.command(0x800F, record).getOrElse { e ->
            _pumpResult.value = "resume basal: verify failed: ${e.message}"
            return@launch
        }
        val ok = verify.opcode == 0x808F && verify.payload.isNotEmpty() && verify.payload[0].toInt() == 1
        if (!ok) {
            _pumpResult.value = "resume basal REFUSED: verify (0x800F) did not answer 01 - the pump's stored " +
                "settings differ from the app's record. Open Set Up -> therapy settings, write/confirm them, then retry."
            return@launch
        }
        pumpLink.commandWithToken(0x8100, record).fold(
            onSuccess = { f ->
                _pumpResult.value = if (f.opcode == 0xFF80) {
                    "resume basal NACK: " + com.applehat.twiistoff.protocol.ProtocolStatus.describeNack(f.payload)
                } else {
                    "resume basal: startBasal accepted (0x%04X); confirm basalRate in the next status".format(f.opcode)
                }
            },
            onFailure = { e -> _pumpResult.value = "resume basal: startBasal failed: ${e.message}" },
        )
    }

    /**
     * Stop a running bolus: `stopNormalBolus` (0x8200), Therapy command, payload = therapy number.
     * Verified live 2026-11-30: a 5.00 U bolus stopped after 0.04 U delivered, answer 0x8280.
     */
    fun stopBolus() = viewModelScope.launch(Dispatchers.IO) {
        pumpLink.commandWithToken(0x8200, ByteArray(0)).fold(
            onSuccess = { f -> _pumpResult.value = "stopBolus 0x%04X".format(f.opcode) },
            onFailure = { e -> _pumpResult.value = "stopBolus failed: ${e.message}" },
        )
    }

    /**
     * Stop a running cannula fill: `stopCannulaFillBolus` (0x8202), a Therapy command whose payload
     * is only the therapy number. **Not yet exercised on the bench**, so
     * treat "the pump answered" as success and confirm the effect in the next status/history.
     */
    fun stopCannulaFill() = viewModelScope.launch(Dispatchers.IO) {
        pumpLink.commandWithToken(0x8202, ByteArray(0)).fold(
            onSuccess = { f -> _pumpResult.value = "stopCannulaFill 0x%04X".format(f.opcode) },
            onFailure = { e -> _pumpResult.value = "stopCannulaFill failed: ${e.message}" },
        )
    }

    // ---- Temporary basal (set / cancel) -------------------------------------------------------

    /**
     * Result of the last temp-basal action, shown under the Home card. Plain language on purpose:
     * the Home surface is the non-engineer path, and a pump NACK must read as an actionable message
     * ("pump settings need preparing") rather than a protocol code.
     */
    private val _tempBasalResult = MutableStateFlow<String?>(null)
    val tempBasalResult: StateFlow<String?> = _tempBasalResult.asStateFlow()

    /**
     * Set an absolute temporary basal (`0x8102 temporaryOverrideBasal`, rate in 0.01 U/h + minutes).
     * Verified live on the bench 2026-11-30; see [PumpLink.setTempBasal] for the payload/ranges.
     */
    fun setTempBasal(rateUe2PerHour: Int, durationMinutes: Int) = viewModelScope.launch(Dispatchers.IO) {
        _tempBasalResult.value = "Sending temp basal..."
        pumpLink.setTempBasal(rateUe2PerHour, durationMinutes).fold(
            onSuccess = { c ->
                val observed = c.observed
                _tempBasalResult.value = when {
                    c.confirmed && observed != null ->
                        "Temp basal set: %.2f U/h for %d min (pump confirms %.2f U/h, %d min left)".format(
                            (c.rateUe2PerHour ?: 0) / 100.0,
                            c.durationMinutes ?: 0,
                            observed.basalRateUe2 / 100.0,
                            observed.remainingMinutes,
                        )
                    observed != null ->
                        "Pump answered (0x%04X) but the next status shows %.2f U/h, %d min - re-check the Delivery card".format(
                            c.responseOpcode,
                            observed.basalRateUe2 / 100.0,
                            observed.remainingMinutes,
                        )
                    else ->
                        "Pump answered (0x%04X); waiting for the next status broadcast to confirm".format(c.responseOpcode)
                }
            },
            onFailure = { e -> _tempBasalResult.value = "Temp basal NOT set: ${e.message}" },
        )
    }

    /** Cancel a running temp basal (`0x8104 stopTempBasal`). Verified live on the bench 2026-11-30. */
    fun cancelTempBasal() = viewModelScope.launch(Dispatchers.IO) {
        _tempBasalResult.value = "Cancelling temp basal..."
        pumpLink.stopTempBasal().fold(
            onSuccess = { c ->
                _tempBasalResult.value = if (c.confirmed) {
                    "Temp basal cancelled - basal is back to the programmed rate"
                } else {
                    "Cancel sent (0x%04X); the next status will show the basal rate".format(c.responseOpcode)
                }
            },
            onFailure = { e -> _tempBasalResult.value = "Cancel FAILED: ${e.message}" },
        )
    }

    /** Clear the temp-basal message (e.g. after the operator acknowledged it). */
    fun clearTempBasalResult() {
        _tempBasalResult.value = null
    }

    // ---- CGM state ---------------------------------------------------------------------------

    private val _cgm = MutableStateFlow<String?>(null)
    val cgm: StateFlow<String?> = _cgm.asStateFlow()

    /**
     * Ask the pump whether a CGM is paired. `getCgmInfo` (0x830F) returns an all-zero record when
     * there is none, and `getCgmStatus` (0x8305) returns an all-zero/0xFF status. Verified live
     * 2026-11-30 (no CGM on this pump -> both all zeros).
     */
    fun readCgm() = viewModelScope.launch(Dispatchers.IO) {
        // Retry once: this runs on connect, which may be before the session is armed.
        var info = pumpLink.command(0x830F, ByteArray(0))
        if (info.isFailure) {
            kotlinx.coroutines.delay(1500)
            info = pumpLink.command(0x830F, ByteArray(0))
        }
        val status = pumpLink.command(0x8305, ByteArray(0))
        val infoBytes = info.getOrNull()?.payload ?: ByteArray(0)
        val statusBytes = status.getOrNull()?.payload ?: ByteArray(0)
        // getCgmInfo carries the CGM configuration (address/serial/model): all zeros means none paired.
        // getCgmStatus is NOT all zeros when idle (it holds a state byte and 0xFFFFFFFF), so it is only
        // used for the "did the pump answer" check.
        _cgm.value = when {
            infoBytes.isEmpty() && statusBytes.isEmpty() -> "no answer from pump"
            infoBytes.all { it == 0.toByte() } -> "No CGM paired"
            else -> "CGM paired (info ${infoBytes.size} B)"
        }
    }

    // ---- Settings readback from the pump log ---------------------------------------------------

    private val _settingsLog = MutableStateFlow<String?>(null)
    val settingsLog: StateFlow<String?> = _settingsLog.asStateFlow()

    /**
     * Reconstruct the pump's settings from its own log records (see docs/driver/index.md).
     * The pump writes a settings block on every settings write, at boot and at local midnight, so the
     * newest block is usually within a few hundred records of the head of the log.
     */
    fun readSettingsFromLog(maxRecords: Int = 1200) = viewModelScope.launch(Dispatchers.IO) {
        val start = pumpLink.state.value.latestTherapyEvent
        if (start == null) {
            _settingsLog.value = "waiting for pump status"
            return@launch
        }
        _settingsLog.value = "scanning log..."
        val collected = ArrayList<com.applehat.twiistoff.pump.PumpLink.PumpEvent>(maxRecords)
        var id = start
        var snap: com.applehat.twiistoff.pump.SettingsLogReader.Snapshot? = null
        var done = false
        var i = 0
        while (i < maxRecords && !done) {
            pumpLink.readEvent(id).getOrNull()?.let { e ->
                collected.add(e)
                val s = com.applehat.twiistoff.pump.SettingsLogReader.read(collected)
                if (s.complete) { snap = s; done = true }
            }
            id--
            i++
            if (i % 25 == 0 && !done) _settingsLog.value = "scanned $i records..."
        }
        val s = snap
        _settingsLog.value = when {
            s == null -> "no complete settings block in the last $maxRecords records"
            else -> "${s.summary()}\n(found after ${s.recordsScanned} records)"
        }
    }

    // ---- Settings confirmation ---------------------------------------------------------------

    private val _settingsCheck = MutableStateFlow<String?>(null)
    val settingsCheck: StateFlow<String?> = _settingsCheck.asStateFlow()

    /**
     * Ask the pump to compare its stored therapy settings against the app's record:
     * `verifyTherapySettings` (0x800F, Simple command, 42-byte record, no prefix). `01` means every
     * field matches; `00` means at least one differs. This is the closest thing to a settings readback
     * for the full record (there is no getter).
     */
    fun confirmSettings() = viewModelScope.launch(Dispatchers.IO) {
        val record = com.applehat.twiistoff.pump.TherapySettings.fullRecord(settings.values())
        pumpLink.command(0x800F, record).fold(
            onSuccess = { f ->
                _settingsCheck.value = when {
                    f.opcode != 0x808F -> "unexpected answer 0x%04X".format(f.opcode)
                    f.payload.isEmpty() -> "empty answer"
                    f.payload[0].toInt() == 1 -> "Pump matches the app's settings"
                    else -> "MISMATCH - the pump's stored settings differ from the app"
                }
            },
            onFailure = { e -> _settingsCheck.value = "check failed: ${e.message}" },
        )
    }

    // ---- User-facing data for the Home / History screens -------------------------------------

    private val _events = MutableStateFlow<List<com.applehat.twiistoff.pump.PumpLink.PumpEvent>>(emptyList())
    val events: StateFlow<List<com.applehat.twiistoff.pump.PumpLink.PumpEvent>> = _events.asStateFlow()

    private val _eventsLoading = MutableStateFlow(false)
    val eventsLoading: StateFlow<Boolean> = _eventsLoading.asStateFlow()

    private val _syncText = MutableStateFlow<String?>(null)
    val syncText: StateFlow<String?> = _syncText.asStateFlow()

    /** Instant load of cached pump events (before hitting the pump). */
    fun loadCachedEvents() {
        if (_events.value.isNotEmpty()) return
        val cached = history.recentEvents(200)
        if (cached.isEmpty()) return
        _events.value = cached.map { c ->
            com.applehat.twiistoff.pump.PumpLink.PumpEvent(
                eventId = c.eventId,
                type = c.type,
                size = c.data.size,
                logfile = 0,
                timestamp = c.timestamp,
                timeOffsetMinutes = c.timeOffsetMinutes,
                resetCount = c.resetCount,
                data = c.data,
            )
        }
        _syncText.value = "cached ${cached.size} events"
    }

    /** Walk the pump''s therapy log backwards from the latest event id in [com.applehat.twiistoff.pump.PumpLink.state]. */
    fun refreshEvents(count: Int = 40) = viewModelScope.launch(Dispatchers.IO) {
        val start = pumpLink.state.value.latestTherapyEvent
        if (start == null) {
            _syncText.value = "waiting for pump status"
            return@launch
        }
        _eventsLoading.value = true
        val out = ArrayList<com.applehat.twiistoff.pump.PumpLink.PumpEvent>(count)
        var id = start
        var failures = 0
        for (i in 0 until count) {
            val r = pumpLink.readEvent(id)
            r.onSuccess { out.add(it) }
            if (r.isFailure) { failures++; if (failures > 3) break }
            id--
        }
        // Cache so the History tab is instant next time and survives restarts.
        runCatching {
            history.insertEvents(out.map { e ->
                com.applehat.twiistoff.pump.PumpHistoryStore.PumpEventRow(
                    eventId = e.eventId,
                    type = e.type,
                    timestamp = e.timestamp,
                    timeOffsetMinutes = e.timeOffsetMinutes,
                    resetCount = e.resetCount,
                    data = e.data,
                )
            })
        }
        if (out.isNotEmpty()) _events.value = out
        _eventsLoading.value = false
        _syncText.value = if (out.isEmpty()) "no events read" else "read ${out.size} events to 0x%X".format(out.last().eventId)
    }

    /** Send a control command; payload is "token + value" and the token is auto-recovered on NACK. */
    /**
     * Write a settings value and immediately read the fresh settings block the pump logs at the head
     * of its log. Because a block is written after every settings write, the readback is cheap right
     * after saving (unlike scanning for an old block, which costs ~0.4 s per record).
     */
    fun saveSettingAndReadBack(opcode: Int, valueHex: String) = viewModelScope.launch(Dispatchers.IO) {
        val value = runCatching { parseHex(valueHex) ?: ByteArray(0) }.getOrDefault(ByteArray(0))
        val res = pumpLink.commandWithToken(opcode, value)
        _pumpResult.value = res.fold(
            onSuccess = { f -> "0x%04x  %s".format(f.opcode, f.payload.joinToString("") { "%02X".format(it) }) },
            onFailure = { e -> "ERROR: ${e.message}" },
        )
        if (res.isSuccess) {
            kotlinx.coroutines.delay(800)
            readSettingsFromLogNow(80)
        }
    }

    private suspend fun readSettingsFromLogNow(maxRecords: Int) {
        val start = pumpLink.state.value.latestTherapyEvent ?: return
        val collected = ArrayList<com.applehat.twiistoff.pump.PumpLink.PumpEvent>(maxRecords)
        var id = start
        var snap: com.applehat.twiistoff.pump.SettingsLogReader.Snapshot? = null
        var i = 0
        while (i < maxRecords && snap?.complete != true) {
            pumpLink.readEvent(id).getOrNull()?.let { e ->
                collected.add(e)
                snap = com.applehat.twiistoff.pump.SettingsLogReader.read(collected)
            }
            id--
            i++
        }
        val found = snap
        _settingsLog.value = if (found == null || found.summary() == "no settings records decoded") {
            "no settings records in the last $maxRecords records"
        } else {
            "${found.summary()}\n($maxRecords records after save; chunk counts ${found.chunks})"
        }
    }

    fun pumpCommand(opcode: Int, valueHex: String) = viewModelScope.launch {
        val value = runCatching { parseHex(valueHex) ?: ByteArray(0) }.getOrDefault(ByteArray(0))
        pumpLink.commandWithToken(opcode, value).fold(
            onSuccess = { f ->
                _pumpResult.value = "0x%04x  %s".format(f.opcode, f.payload.joinToString("") { "%02X".format(it) })
            },
            onFailure = { e -> _pumpResult.value = "ERROR: ${e.message}" },
        )
    }

    /**
     * Hex of the 42-byte `VerifyTherapySettingsMessage` record (basal CRC + digest) for
     * [com.applehat.twiistoff.pump.TherapySettings]. Used raw for verify (0x800F, Simple command)
     * and with a therapy-number prefix for startBasal (0x8100, Therapy command).
     */
    fun therapyDigestHex(): String =
        com.applehat.twiistoff.pump.TherapySettings.fullRecord(settings.values())
            .joinToString("") { "%02X".format(it) }

    /** Send a raw frame payload (no token), e.g. getPumpIdentification or getLogRecord. */
    fun pumpCommandRaw(opcode: Int, payloadHex: String) = viewModelScope.launch {
        val payload = runCatching { parseHex(payloadHex) ?: ByteArray(0) }.getOrDefault(ByteArray(0))
        pumpLink.command(opcode, payload).fold(
            onSuccess = { f ->
                _pumpResult.value = "0x%04x  %s".format(f.opcode, f.payload.joinToString("") { "%02X".format(it) })
            },
            onFailure = { e -> _pumpResult.value = "ERROR: ${e.message}" },
        )
    }

    /** Scan results: pump candidates first, then strongest signal; optionally candidates only. */
    val devices: StateFlow<List<ScannedDevice>> =
        combine(ble.devices, _showAll) { map, all ->
            map.values.filter { all || it.isPumpCandidate }
                .sortedWith(compareByDescending<ScannedDevice> { it.isPumpCandidate }.thenByDescending { it.rssi })
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** Characteristic chosen as the target for command-console writes. */
    private val _writeTarget = MutableStateFlow<String?>(null)
    val writeTarget: StateFlow<String?> = _writeTarget.asStateFlow()

    private val _lastNotification = MutableStateFlow<NotificationEvent?>(null)
    val lastNotification: StateFlow<NotificationEvent?> = _lastNotification.asStateFlow()

    private val _lastResult = MutableStateFlow<String?>(null)
    val lastResult: StateFlow<String?> = _lastResult.asStateFlow()

    private val _disclaimerAccepted = MutableStateFlow(ble.prefs.disclaimerAccepted)
    val disclaimerAccepted: StateFlow<Boolean> = _disclaimerAccepted.asStateFlow()

    init {
        viewModelScope.launch { ble.notifications.collect { _lastNotification.value = it } }
    }

    fun acceptDisclaimer() {
        ble.prefs.disclaimerAccepted = true
        _disclaimerAccepted.value = true
    }

    // ---- Bonding -------------------------------------------------------------------------------

    val lastPin: String get() = ble.bond.lastPin
    val inAppPasskey = MutableStateFlow(ble.bond.inAppPasskey)

    fun setInAppPasskey(v: Boolean) { ble.bond.inAppPasskey = v; inAppPasskey.value = v }
    fun submitPin(pin: String) {
        val ok = ble.bond.submitPin(pin)
        _lastResult.value = if (ok) "PIN sent to Android; waiting for the pump to finish bonding" else "PIN could not be sent (see Log)"
    }
    fun cancelPin() = ble.bond.cancelPin()
    fun startBond() { status.value.address?.let { ble.bond.startBond(it) } }
    fun forgetBond() {
        val addr = status.value.address ?: return
        val ok = ble.bond.forgetBond(addr)
        _lastResult.value = if (ok) "bond removed" else "could not remove bond from the app; remove the pump in Android Bluetooth settings"
    }
    fun reconnect() = ble.reconnect()
    fun subscribeAll() = ble.subscribeAll()

    // ---- Dev capabilities: clock sync, raw command/raw wire, replacement (blob) data ----------

    private val _devBusy = MutableStateFlow(false)
    /** True while a Dev-panel write is in flight; keeps raw/replacement commands serialised. */
    val devBusy: StateFlow<Boolean> = _devBusy.asStateFlow()

    private val _rawResult = MutableStateFlow<String?>(null)
    val rawResult: StateFlow<String?> = _rawResult.asStateFlow()

    private val _rawReadiness = MutableStateFlow<String?>(null)
    val rawReadiness: StateFlow<String?> = _rawReadiness.asStateFlow()

    /** Refresh the `pump/ready` precondition shown by the Dev "Raw command" panel. */
    fun refreshReadiness() = viewModelScope.launch(Dispatchers.IO) {
        _rawReadiness.value = pumpLink.readiness()
    }

    /**
     * Send an arbitrary opcode through the sealed channel with an explicit prefix policy.
     *
     * Same paths as the REST bridge: Simple -> `PumpLink.command` (raw payload, `/pump/command`),
     * Therapy -> `PumpLink.commandWithToken` (therapy number prefixed, `/pump/command-token`).
     * Reports the payload actually sent (prefix included) and the response hex.
     */
    fun runRawCommand(opcode: Int, payloadHex: String, prefixMode: String) = viewModelScope.launch(Dispatchers.IO) {
        if (!_devBusy.compareAndSet(false, true)) return@launch
        try {
            val payload = parseHex(payloadHex)
            if (payload == null) {
                _rawResult.value = "invalid payload hex (use e.g. 0000 or 30 75)"
                return@launch
            }
            val mode = RawCommand.PrefixMode.parse(prefixMode) ?: RawCommand.PrefixMode.AUTO
            val assembly = RawCommand.assemble(opcode, payload, mode, pumpLink.currentToken())
            val res = if (assembly.effective == RawCommand.PrefixMode.THERAPY) {
                pumpLink.commandWithToken(opcode, payload)
            } else {
                pumpLink.command(opcode, payload)
            }
            _rawResult.value = res.fold(
                onSuccess = { f ->
                    buildString {
                        append(RawCommand.describe(opcode))
                        append("  family=").append(assembly.effective.wire)
                        append("  token=").append(assembly.token?.let { "0x%04X".format(it) } ?: "-")
                        append("  packet=").append(pumpLink.state.value.lastSentPacket)
                        append("\npayloadSent=").append(pumpLink.state.value.lastPayloadSent ?: "<empty>")
                        append("\nresponse=").append("0x%04X".format(f.opcode))
                        append("  seq=").append(f.seq)
                        append("  authOk=").append(f.authOk)
                        append("  crcOk=").append(f.crcOk)
                        val hex = f.payload.joinToString("") { "%02X".format(it) }
                        append("\n").append(hex.ifEmpty { "<empty payload>" })
                        if (f.opcode == 0xFF80) {
                            append("\n").append(com.applehat.twiistoff.protocol.ProtocolStatus.describeNack(f.payload))
                        }
                    }
                },
                onFailure = { e -> "ERROR: ${e.message}" },
            )
            _rawReadiness.value = pumpLink.readiness()
        } finally {
            _devBusy.value = false
        }
    }

    /**
     * Write already-sealed wire bytes to `e5332018` (counter-replay / transport experiment).
     * The UI asks for confirmation before calling this.
     */
    fun runRawWire(hexText: String) = viewModelScope.launch(Dispatchers.IO) {
        if (!_devBusy.compareAndSet(false, true)) return@launch
        try {
            _rawResult.value = pumpLink.rawWire(hexText).fold(
                onSuccess = { w ->
                    buildString {
                        append("raw-wire: wrote ${w.bytes} B to e5332018 (write type: ")
                            .append(if (w.wroteWithResponse) "with response" else "no response").append(")\n")
                        append("decrypted=").append(w.decrypted)
                        w.opcode?.let { append("  ").append(RawCommand.describe(it)) }
                        if (w.packet != null) append("\npacket=").append(w.packet).append("  seq=").append(w.seq)
                        if (w.payloadHex != null) append("\npayload=").append(w.payloadHex)
                        append("\n").append(w.note)
                    }
                },
                onFailure = { e -> "raw-wire failed: ${e.message}" },
            )
        } finally {
            _devBusy.value = false
        }
    }

    private val _replacementResult = MutableStateFlow<String?>(null)
    val replacementResult: StateFlow<String?> = _replacementResult.asStateFlow()

    /**
     * Write a replacement/provisioning blob (608-610 bytes: 538 info + 70-72-byte DER signature) to
     * `e5332027` in 243-byte writes derived from its actual length. The UI asks for the two-step
     * confirm before calling this.
     *
     * SAFETY: bench pump only. A wrong blob can de-provision the unit.
     */
    fun writeReplacement(blobHex: String) = viewModelScope.launch(Dispatchers.IO) {
        if (!_devBusy.compareAndSet(false, true)) return@launch
        try {
            val blob = ReplacementData.completeBlob(blobHex)
            if (blob == null) {
                _replacementResult.value =
                    "not a complete ${ReplacementData.MIN_BYTES}-${ReplacementData.MAX_BYTES}-byte blob (hex)"
                return@launch
            }
            _replacementResult.value = "writing ${ReplacementData.chunks(blob).map { it.size }} chunks to ${ReplacementData.CHARACTERISTIC}..."
            _replacementResult.value = pumpLink.writeReplacement(blob).fold(
                onSuccess = { w ->
                    buildString {
                        append("WROTE ${w.size} bytes as ${w.chunks.size} chunks to ${ReplacementData.CHARACTERISTIC}\n")
                        append("sha256 ").append(w.sha256).append("\n")
                        w.chunks.forEach { c ->
                            append("chunk ").append(c.index).append(": ").append(c.size)
                                .append(" B echo=").append(c.echoedHex.ifEmpty { "<none>" }).append("\n")
                        }
                        append("mtu=").append(w.mtu ?: "?")
                    }
                },
                onFailure = { e -> "replacement write FAILED: ${e.message}" },
            )
        } finally {
            _devBusy.value = false
        }
    }

    /**
     * Read the pump's stored replacement blob back through e5332027 notifications and compare it
     * with [expectedSha256] (the reviewed blob) and with the blob written this session. Read-only.
     */
    fun readReplacement(expectedSha256: String? = null) = viewModelScope.launch(Dispatchers.IO) {
        if (!_devBusy.compareAndSet(false, true)) return@launch
        try {
            _replacementResult.value = pumpLink.readReplacementBlob(expectedSha256).fold(
                onSuccess = { r ->
                    buildString {
                        append("STORED blob: ").append(r.bytes).append(" B\n")
                        append("sha256 ").append(r.sha256).append("\n")
                        append("chunks ").append(r.chunkSizes.joinToString(" + "))
                            .append("  status=").append(r.statusCode).append("\n")
                        if (r.missingPackets.isNotEmpty()) {
                            append("MISSING packets ").append(r.missingPackets.joinToString(",")).append("\n")
                        }
                        append("expiration ").append(r.expirationUtc ?: "unknown").append("\n")
                        append("signature ").append(r.signatureBytes).append(" B  DER=").append(r.derSignatureOk).append("\n")
                        when (r.matchesExpected) {
                            true -> append("MATCHES the reviewed blob\n")
                            false -> append("DOES NOT match the reviewed blob\n")
                            null -> Unit
                        }
                        when (r.matchesLastWrite) {
                            true -> append("MATCHES the blob written this session\n")
                            false -> append("differs from the blob written this session\n")
                            null -> Unit
                        }
                        if (!r.complete) append("INCOMPLETE readback (size/chunking outside 538 + 70-72)")
                    }
                },
                onFailure = { e -> "readback FAILED: ${e.message}" },
            )
        } finally {
            _devBusy.value = false
        }
    }

    private val _timeSync = MutableStateFlow<String?>(null)
    val timeSync: StateFlow<String?> = _timeSync.asStateFlow()

    /**
     * `setTime` (0x800B): set the pump clock to host UTC and verify against the pump's next status
     * broadcast (`pumpStatus` bytes 8-11). Also exposed as `POST /pump/time`.
     */
    fun syncPumpClock() = viewModelScope.launch(Dispatchers.IO) {
        if (!_devBusy.compareAndSet(false, true)) return@launch
        try {
            _timeSync.value = pumpLink.setTime().fold(
                onSuccess = { t ->
                    buildString {
                        append("sent 0x800B payload=").append(t.payloadSentHex)
                            .append(" (utc + tz ").append(t.timeZoneOffsetMinutes).append(" min)\n")
                        append("target ").append(t.targetUtc).append(" (pump #").append(t.targetPumpSeconds).append(")\n")
                        t.oldUtc?.let { append("was ").append(it).append("\n") }
                        if (t.newUtc != null) {
                            append("pump now ").append(t.newUtc)
                            t.residualSeconds?.let { r -> append("  (residual ").append(r).append(" s)") }
                        } else {
                            append("not confirmed: no fresh pumpStatus after the write")
                        }
                    }
                },
                onFailure = { e -> "clock sync FAILED: ${e.message}" },
            )
        } finally {
            _devBusy.value = false
        }
    }

    // ---- Export --------------------------------------------------------------------------------

    /** Builds the single-file share-sheet intent for the whole session. */
    suspend fun buildShareIntent(ctx: Context): Intent = withContext(Dispatchers.IO) {
        SessionExport.buildShareIntent(ctx, ble)
    }

    suspend fun buildClipboardText(): String = withContext(Dispatchers.IO) { SessionExport.buildForClipboard(ble) }

    fun setShowAll(v: Boolean) { _showAll.value = v }
    fun startScan() = ble.startScan()
    fun stopScan() = ble.stopScan()

    /**
     * Connect from the UI. Uses [PumpBleManager.connectAndAwait] so the first connection after the
     * app process started recycles any BLE link inherited from the previous process (an app update /
     * reinstall restarts the process while the pump link is up). Without that recycle the pump keeps
     * serving the previous protocol session and arming reports the old salt as a fresh session.
     */
    fun connect(address: String) = viewModelScope.launch { ble.connectAndAwait(address) }
    fun disconnect() = ble.disconnect()
    fun selectWriteTarget(c: GattCharacteristicModel) { _writeTarget.value = c.key }
    fun subscribe(key: String) = ble.subscribe(key)
    fun unsubscribe(key: String) = ble.unsubscribe(key)

    /** Pump serial is the advertised BLE name (shape `00000000M`); fall back to the address. */
    fun pumpSerial(): String? = status.value.name ?: status.value.address

    /**
     * Request the ATT MTU from the Device tab. Reports the granted value: the command channel
     * requires 247, and before this was silent a lower MTU just looked like "the pump never
     * answers". The same request is exposed to scripts as `POST /mtu?value=247`.
     */
    fun requestMtu(value: Int = MtuPolicy.REQUIRED) = viewModelScope.launch {
        ble.requestMtu(value).fold(
            onSuccess = { granted ->
                _lastResult.value = MtuPolicy.grantedErrorMessage(granted) ?: "MTU granted: $granted (required: ${MtuPolicy.REQUIRED})"
            },
            onFailure = { e -> _lastResult.value = "MTU request failed: ${e.message}" },
        )
    }

    fun read(key: String) = viewModelScope.launch {
        ble.read(key).fold(
            onSuccess = { _lastResult.value = "read ok: ${it.size} bytes" },
            onFailure = { _lastResult.value = "read failed: ${it.message}" },
        )
    }

    /** Raw write from the GATT explorer. The UI confirms before calling this. */
    fun writeRaw(key: String, hex: String, withResponse: Boolean) = viewModelScope.launch {
        val bytes = parseHex(hex)
        if (bytes == null) { _lastResult.value = "invalid hex"; return@launch }
        report(ble.write(key, bytes, "raw write ${bytes.size}B", withResponse))
    }

    /** Console command via the placeholder codec. The UI confirms delivery-affecting ones before calling this. */
    fun sendCommand(command: TwiistCommand) = viewModelScope.launch {
        val key = _writeTarget.value
        if (key == null) {
            _lastResult.value = "select a write characteristic first"
            Timber.tag("Console").w(_lastResult.value)
            return@launch
        }
        report(ble.send(key, command))
    }

    private fun report(r: WriteResult) {
        _lastResult.value = when (r) {
            is WriteResult.Sent -> "sent"
            is WriteResult.Failed -> "failed: ${r.error}"
        }
    }

    override fun onCleared() {
        ble.disconnect()
        super.onCleared()
    }
}




