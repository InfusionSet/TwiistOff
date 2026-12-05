package com.infusionset.twiistoff.bridge

import com.infusionset.twiistoff.ble.LinkState
import com.infusionset.twiistoff.ble.MtuPolicy
import com.infusionset.twiistoff.ble.NotificationEvent
import com.infusionset.twiistoff.ble.PumpBleManager
import com.infusionset.twiistoff.ble.WriteResult
import com.infusionset.twiistoff.protocol.ProtocolStatus
import com.infusionset.twiistoff.protocol.PumpMessages
import com.infusionset.twiistoff.protocol.RawWireBytes
import com.infusionset.twiistoff.protocol.SetTimePayload
import com.infusionset.twiistoff.protocol.StatusPushes
import com.infusionset.twiistoff.protocol.TempBasalStatus
import com.infusionset.twiistoff.pump.AutoReconnect
import com.infusionset.twiistoff.pump.PairingFlow
import com.infusionset.twiistoff.pump.PumpReadiness
import com.infusionset.twiistoff.pump.TherapyState
import com.infusionset.twiistoff.pump.ReplacementData
import com.infusionset.twiistoff.pump.SetupRunner
import com.infusionset.twiistoff.pump.TherapyOutcome
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder

/**
 * Minimal REST control bridge for bench automation.
 *
 * Runs a loopback-only HTTP server (default port 8090) inside the app so a host can drive the
 * pump over `adb forward tcp:8090 tcp:8090`. Debug builds only (`BuildConfig.DEBUG`).
 *
 * Route list (canonical, with request/response examples: docs/using/rest-api.md):
 *
 *   GET  /                            route index
 *   GET  /status                      connection/link state (incl. MTU), subscriptions, missing permissions
 *   GET  /permissions                 each Android permission the app needs, granted or not, and how it is fixed
 *   POST /permissions/test-notification   post a test notification
 *   GET  /files                       the data folder (logs/, exports/) and its files
 *   GET  /files/get?path=logs/NAME[&tailBytes=N]   one file's text (the end of it with tailBytes)
 *   POST /files/copy                  copy logs/ and exports/ to the folder chosen on the Permissions page
 *   GET  /devices                     current scan results
 *   GET  /setup[?blob=HEX]            live pairing/setup snapshot: stages + ordering gates + next
 *                                     action + live pump fields + last driver (same state machine
 *                                     as the Setup tab); optional blob review
 *   POST /setup/scan | /setup/connect?address= | /setup/bond?pin= | /setup/arm[?ltss=]
 *                                     stage actions; each returns the new snapshot and refuses
 *                                     out of order with a 409 "blocked at <STAGE>: reason"
 *   POST /setup/blob?blob=HEX[&confirm=true] | /setup/write-blob?confirm=true
 *   POST /setup/selfcheck | /setup/fill?units= | /setup/prime | /setup/stop-prime
 *   POST /setup/basal[?rate=&setPattern=] | /setup/cannula-fill?units= | /setup/stop-cannula-fill
 *                                     post-pairing stages; identical semantics to the Setup UI
 *   POST /setup/configure | /setup/verify | /setup/new-cassette   Configure pump (all 20 stored settings) / verify / new cassette
 *   GET  /settings | /settings/export; POST /settings/import | /settings/preset | /settings/set | /settings/write | /settings/write-limits
 *                                     the app's stored therapy settings (the only copy), edits and writes
 *   GET  /pump/conditions             active pump conditions and what each blocks (the Safety gate's table)
 *   GET  /recovery[?kind=]; POST /recovery/begin?kind= | /recovery/choice   the recovery wizards' plans and choices
 *   POST /pump/stop-basal | resume-basal | silence | battery-change | cassette-change | cassette-volume |
 *        clear-alert | clear-notice | rearm      recovery commands (same SetupRunner calls as the app)
 *   POST /setup/reconnect[?wait=true|cancel=true]   reconnect + re-arm the remembered pump (the start-up
 *                                     path, on demand); link set-up only, nothing therapeutic
 *   POST /setup/auto-reconnect?enabled=   start-up reconnect on/off; POST /setup/forget-pump
 *   POST /scan/start | /scan/stop
 *   POST /connect?address=X           connect (bond/pairing runs through BondManager)
 *   POST /connect-pump                scan, pick the first pump candidate and connect
 *   POST /disconnect | /reconnect
 *   POST /mtu?value=N                 request ATT MTU, return the granted value (247 required)
 *   GET  /gatt                        services + characteristics (with stable keys)
 *   GET  /read?key=K                  read a characteristic as hex
 *   POST /write?key=K[&resp=true]     body: hex payload
 *   POST /subscribe?key=K | /unsubscribe?key=K | /subscribe-all
 *   GET  /bond | POST /pin?value= | POST /bond/start?address= | POST /bond/forget?address=
 *   GET  /notifications?limit=N       ring buffer of received notifications
 *   GET  /pump/observed?limit=&pushes=  observe-first log: every channel/opcode counted, labelled
 *                                     frames (unsolicited/mismatch/NACK), status transitions, loop/cgm
 *   POST /pump/observed/clear         reset the observation rings and counters (no pump I/O)
 *   GET  /pump/state                  armed, salt, counters, last payload, pump clock
 *   GET  /pump/ready                  readiness: canDeliver (0x0040, no alarm, path ok) vs isDelivering (therapyState basal bits)
 *   GET  /pump/activity               the activity line: commands running now, the recent ones and their
 *                                     results, and the current failure alert (the same tracker the app shows)
 *   POST /pump/arm[?respond=false]    body = LTSS hex, or empty = the stored LTSS; (re-)establishes the session
 *                                     on the existing link (requires MTU 247)
 *   POST /pump/command?opcode=&payload=       sealed Simple/raw command (no prefix)
 *   POST /pump/command-token?opcode=&value=[&therapyNumber=]  sealed therapy command, sent ONCE (no
 *                                     auto-resend); NACK -> nack.nextTherapyNumber; timeout -> outcomeUnknown
 *   POST /pump/alarm-reset            alarmReset 0x0D00 + therapy number; only while status byte 90 = 1;
 *                                     the pump reboots and the session re-arms automatically
 *   POST /pump/stop-cannula-fill              0x8202 stopCannulaFillBolus (unverified on the bench)
 *   POST /pump/time[?epochSeconds=]   setTime 0x800B + verify against the next pumpStatus
 *   POST /pump/temp-basal?rate=&duration=      temporaryOverrideBasal 0x8102 (absolute U/h + minutes)
 *   POST /pump/temp-basal/stop                  stopTempBasal 0x8104 (cancel a running temp basal)
 *   POST /pump/replacement?blob=&confirm=     preview/review then write the 608-610-byte blob
 *   POST /pump/registration-handshake?confirm=&pauseMs=  the app's whole registration sequence
 *   GET  /pump/replacement/readback[?expectedSha256=&gatt=true]
 *                                             read the stored blob back through e5332027 notify
 *                                             packets and compare; gatt=true shows the refused ATT read
 *   POST /pump/raw-wire?hex=&confirm= write already-sealed wire bytes to e5332018 (transport experiment)
 *   GET  /pump/events?start=HEX&count=N
 *   GET  /pump/history?limit=N
 *   POST /command                     RETIRED (HTTP 410): built an unsealed, pre-crypto frame
 *
 * Keys: a characteristic's composite key, its full UUID, or the 8-hex short id
 * (e.g. `e5332024` -> `e5332024-977c-11e5-a837-0800200c9a66`).
 */
class RestBridge(
    private val ble: PumpBleManager,
    private val link: com.infusionset.twiistoff.pump.PumpLink,
    private val history: com.infusionset.twiistoff.pump.PumpHistoryStore? = null,
    private val setup: SetupRunner,
    /** The automatic reconnect (start-up, the Reconnect button and POST /setup/reconnect share it). */
    private val auto: AutoReconnect? = null,
    private val port: Int = 8090,
    /** Permissions and the data folder (the Permissions page shows the same). */
    private val system: com.infusionset.twiistoff.system.AppSystem? = null,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var server: ServerSocket? = null

    private val notificationRing = ArrayDeque<NotificationEvent>()
    private val maxRing = 200

    init {
        scope.launch {
            ble.notifications.collect { event ->
                synchronized(notificationRing) {
                    if (notificationRing.size >= maxRing) notificationRing.removeFirst()
                    notificationRing.addLast(event)
                }
            }
        }
    }

    fun start() {
        scope.launch {
            runCatching {
                val s = ServerSocket(port, 16, InetAddress.getByName("127.0.0.1"))
                server = s
                Timber.tag(TAG).i("REST bridge listening on 127.0.0.1:$port")
                while (true) {
                    val socket = s.accept()
                    launch { handleSafely(socket) }
                }
            }.onFailure { Timber.tag(TAG).e(it, "REST bridge stopped") }
        }
    }

    fun stop() {
        runCatching { server?.close() }
        scope.cancel()
    }

    // ---- HTTP plumbing -------------------------------------------------------------------------

    private suspend fun handleSafely(socket: Socket) {
        runCatching { handle(socket) }
            .onFailure { Timber.tag(TAG).e(it, "request failed") }
        runCatching { socket.close() }
    }

    private suspend fun handle(socket: Socket) = withContext(Dispatchers.IO) {
        val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
        val requestLine = reader.readLine() ?: return@withContext
        val parts = requestLine.split(" ")
        if (parts.size < 2) return@withContext
        val method = parts[0]
        val fullPath = parts[1]
        val (path, query) = fullPath.split("?", limit = 2).let { it[0] to (it.getOrNull(1) ?: "") }
        val q = parseQuery(query)

        var contentLength = 0
        while (true) {
            val line = reader.readLine() ?: break
            if (line.isEmpty()) break
            val lower = line.lowercase()
            if (lower.startsWith("content-length:")) {
                contentLength = lower.substringAfter(":").trim().toIntOrNull() ?: 0
            }
        }
        val body = if (contentLength > 0) {
            val buf = CharArray(contentLength)
            var read = 0
            while (read < contentLength) {
                val n = reader.read(buf, read, contentLength - read)
                if (n < 0) break
                read += n
            }
            String(buf, 0, read)
        } else ""

        val response: JSONObject = when {
            method == "GET" && path == "/" -> routeIndex()
            method == "GET" && path == "/status" -> statusJson()
            method == "GET" && path == "/permissions" -> system?.permissionsJson() ?: err("not available")
            method == "POST" && path == "/permissions/test-notification" -> {
                val why = system?.testNotification() ?: "not available".takeIf { system == null }
                if (why == null) ok() else return@withContext respond(socket, 409, err(why))
            }
            method == "GET" && path == "/files" -> system?.filesJson() ?: err("not available")
            method == "GET" && path == "/files/get" -> {
                val sys = system ?: return@withContext respond(socket, 404, err("not available"))
                val file = sys.files.resolve(q["path"])
                    ?: return@withContext respond(socket, 404, err("no such file: path is logs/NAME or exports/NAME (see GET /files)"))
                val tail = q["tailBytes"]?.toLongOrNull()?.coerceAtLeast(1)
                if (tail == null && file.length() > MAX_FILE_BYTES) {
                    return@withContext respond(
                        socket, 413,
                        err("${file.name} is ${file.length()} bytes: ask for the end with tailBytes=, or adb pull ${file.absolutePath}"),
                    )
                }
                val bytes = readTail(file, tail ?: file.length())
                return@withContext respondPlain(socket, 200, bytes)
            }
            method == "POST" && path == "/files/copy" -> {
                val sys = system ?: return@withContext respond(socket, 404, err("not available"))
                sys.copyToChosenFolder().fold(
                    onSuccess = { ok().put("copied", it).put("folder", sys.folderCopy.displayPath()) },
                    onFailure = { return@withContext respond(socket, 409, err(it.message ?: "copy failed")) },
                )
            }
            method == "GET" && path == "/devices" -> devicesJson()
            method == "GET" && path == "/setup" -> setupJson(q["blob"])
            method == "POST" && path == "/setup/blob" -> {
                // Store the operator's replacement/provisioning blob locally (no pump write).
                // Preview without confirm=true; persist with confirm=true; ?clear=true removes it.
                if (q["clear"]?.toBooleanStrictOrNull() == true) {
                    setup.clearBlob("rest")
                    return@withContext respond(
                        socket,
                        200,
                        JSONObject().put("ok", true).put("cleared", true).put("blobStored", false)
                            .put("snapshot", setupJson()),
                    )
                }
                val raw = q["blob"] ?: body.trim()
                if (raw.isBlank()) {
                    return@withContext respond(
                        socket,
                        400,
                        err("blob required (${ReplacementData.MIN_BYTES}-${ReplacementData.MAX_BYTES}-byte replacement blob as hex)"),
                    )
                }
                val preview = ReplacementData.preview(raw)
                val info = JSONObject()
                    .put("valid", preview.valid)
                    .put("size", preview.size)
                    .put("expectedSize", "${ReplacementData.MIN_BYTES}-${ReplacementData.MAX_BYTES}")
                    .put("sha256", preview.sha256)
                    .put("chunks", JSONArray(preview.chunkSizes))
                    .put("signatureBytes", preview.signatureBytes)
                    .put("derSignatureOk", preview.derSignatureOk)
                    .put("expirationUtc", preview.expirationUtc ?: JSONObject.NULL)
                if (!preview.valid) {
                    return@withContext respond(socket, 400, err(preview.error ?: "invalid blob").put("blob", info))
                }
                val confirm = q["confirm"]?.toBooleanStrictOrNull() ?: false
                if (!confirm) {
                    return@withContext respond(
                        socket,
                        200,
                        JSONObject()
                            .put("ok", true)
                            .put("stage", "preview")
                            .put("stored", false)
                            .put("requires", "confirm=true")
                            .put("blob", info)
                            .put("snapshot", setupJson())
                            .put("note", "preview only - repeat with confirm=true to save the blob in the app. " +
                                "Saving does NOT touch the pump; writing it to the pump is a separate " +
                                "two-step confirm (POST /setup/write-blob?confirm=true or the Setup screen)."),
                    )
                }
                val imported = setup.importBlob(raw, "rest")
                if (imported.isFailure) {
                    return@withContext respond(
                        socket,
                        400,
                        err(imported.exceptionOrNull()?.message ?: "blob import failed").put("blob", info),
                    )
                }
                JSONObject()
                    .put("ok", true)
                    .put("stage", "stored")
                    .put("stored", true)
                    .put("blob", info)
                    .put("snapshot", setupJson())
                    .put("note", "saved locally (uppercase hex, no pump write). It is now reviewable in " +
                        "GET /setup and the Setup tab; writing it to the pump still needs an armed " +
                        "session and POST /setup/write-blob?confirm=true.")
            }
            method == "POST" && path == "/setup/reconnect" -> {
                val a = auto ?: return@withContext respond(socket, 501, err("automatic reconnect not available"))
                if (q["cancel"]?.toBooleanStrictOrNull() == true) {
                    a.cancel("stopped over REST")
                    return@withContext respond(socket, 200, ok().put("reconnect", reconnectJson()).put("snapshot", setupJson()))
                }
                val started = a.start("rest")
                if (started.isSuccess && q["wait"]?.toBooleanStrictOrNull() == true) {
                    // Wait for this attempt to end (ready, failed, or the first back-off wait); bounded.
                    val deadline = System.currentTimeMillis() + RECONNECT_WAIT_MS
                    while (System.currentTimeMillis() < deadline) {
                        val st = a.state.value
                        if (!st.running || st.phase == AutoReconnect.Phase.BACKING_OFF) break
                        kotlinx.coroutines.delay(250)
                    }
                }
                val body = JSONObject().put("ok", started.isSuccess).put("action", "reconnect")
                started.fold({ body.put("result", it) }, { body.put("error", it.message ?: "refused") })
                return@withContext respond(
                    socket,
                    if (started.isSuccess) 200 else 409,
                    body.put("reconnect", reconnectJson()).put("snapshot", setupJson()),
                )
            }
            method == "POST" && path == "/setup/auto-reconnect" -> {
                val enabled = q["enabled"]?.toBooleanStrictOrNull()
                    ?: return@withContext respond(socket, 400, err("enabled=true|false required"))
                ble.prefs.autoReconnect = enabled // either way clears the "turned itself off" reason
                if (!enabled) auto?.cancel("automatic reconnect turned off")
                setup.progress.record("rest", "auto-reconnect", "automatic reconnect at start-up turned ${if (enabled) "on" else "off"}")
                ok().put("enabled", enabled).put("reconnect", reconnectJson())
            }
            method == "POST" && path == "/setup/forget-pump" -> {
                auto?.cancel("pump forgotten")
                val r = setup.forgetPump("rest")
                ok().put("result", r.getOrNull()).put("reconnect", reconnectJson())
            }
            method == "POST" && path == "/setup/scan" -> {
                stopAutoForManual()
                return@withContext runSetupAction(socket, "scan") { setup.scan("rest") }
            }
            method == "POST" && path == "/setup/connect" -> {
                stopAutoForManual()
                return@withContext runSetupAction(socket, "connect") { setup.connect(q["address"], "rest") }
            }
            method == "POST" && path == "/setup/bond" -> {
                stopAutoForManual()
                val pin = q["pin"] ?: body.trim().takeIf { it.isNotBlank() }
                return@withContext runSetupAction(socket, "bond") { setup.bond(pin, q["address"], "rest") }
            }
            method == "POST" && path == "/setup/registration" -> {
                // Paused registration step: detect (read-only blob probe) or acknowledge the choice.
                val detect = q["detect"]?.toBooleanStrictOrNull() == true
                val ack = q["ack"]?.toBooleanStrictOrNull() == true
                if (!detect && !ack) {
                    return@withContext respond(
                        socket,
                        400,
                        err("use ?detect=true (read-only registration-state probe) or ?ack=true&registered=<true|false> (operator decision)"),
                    )
                }
                if (detect) {
                    return@withContext runSetupAction(socket, "registration-detect") {
                        setup.probeRegistration("rest").map { state -> "registration state: ${state.name}" }
                    }
                }
                val registered = q["registered"]?.toBooleanStrictOrNull() ?: true
                return@withContext runSetupAction(socket, "registration-ack") {
                    setup.acknowledgeRegistration("rest", alreadyRegistered = registered)
                }
            }
            method == "POST" && path == "/setup/arm" -> {
                val ltss = q["ltss"] ?: body.trim().takeIf { it.isNotBlank() }
                return@withContext runSetupAction(socket, "arm") { setup.arm(ltss, "rest") }
            }
            method == "POST" && path == "/setup/write-blob" -> {
                val confirm = q["confirm"]?.toBooleanStrictOrNull() ?: false
                if (!confirm) {
                    return@withContext respond(
                        socket,
                        409,
                        JSONObject()
                            .put("ok", false)
                            .put("action", "write-blob")
                            .put("wrote", false)
                            .put("requires", "confirm=true")
                            .put("snapshot", setupJson()),
                    )
                }
                return@withContext runSetupAction(socket, "write-blob") { setup.writeBlob("rest") }
            }
            method == "POST" && path == "/setup/selfcheck" ->
                return@withContext runSetupAction(socket, "selfcheck") { setup.observeSelfCheck("rest") }
            method == "POST" && path == "/setup/fill" -> {
                val ue2 = parseUnits(q, PairingFlow.FILL_300U_UE2)
                    ?: return@withContext respond(socket, 400, err("units must be a decimal U value (e.g. units=300) or volumeUe2=<hundredths>"))
                return@withContext runSetupAction(socket, "fill") { setup.fill(ue2, "rest") }
            }
            method == "POST" && path == "/setup/prime" ->
                return@withContext runSetupAction(socket, "prime") { setup.prime("rest") }
            method == "POST" && path == "/setup/stop-prime" ->
                return@withContext runSetupAction(socket, "stop-prime") { setup.stopPrime("rest") }
            method == "POST" && path == "/setup/prime-complete" ->
                return@withContext runSetupAction(socket, "prime-complete") { setup.primeComplete("rest") }
            method == "POST" && path == "/setup/basal" -> {
                val rateUe2 = q["rate"]?.let { text ->
                    val units = text.toDoubleOrNull()
                        ?: return@withContext respond(socket, 400, err("rate must be decimal U/h (e.g. rate=2.0) or omit it"))
                    Math.round(units * 100).toInt()
                }
                val setPattern = q["setPattern"]?.toBooleanStrictOrNull() ?: false
                return@withContext runSetupAction(socket, "basal") { setup.basal(rateUe2, "rest", setPattern) }
            }
            method == "POST" && path == "/setup/cannula-fill" -> {
                val ue2 = parseUnits(q, PairingFlow.CANNULA_FILL_DEFAULT_UE2)
                    ?: return@withContext respond(socket, 400, err("units must be a decimal U value (e.g. units=0.7) or volumeUe2=<hundredths>"))
                return@withContext runSetupAction(socket, "cannula-fill") { setup.cannulaFill(ue2, "rest") }
            }
            method == "POST" && path == "/setup/stop-cannula-fill" ->
                return@withContext runSetupAction(socket, "stop-cannula-fill") { setup.stopCannulaFill("rest") }
            // ---- Therapy settings (the app's stored record; the pump cannot read it back) ----------
            method == "GET" && path == "/settings" -> settingsJson()
            method == "GET" && path == "/settings/export" ->
                return@withContext respondText(socket, 200, setup.settingsStore().exportJson())
            method == "POST" && path == "/settings/import" -> {
                // App-only: replaces the stored record. A value equal to the one the pump last confirmed stays
                // written; the rest are "unwritten" until written, or until a verify 01 proves the pump holds them.
                val r = setup.settingsStore().importJson(body)
                if (r.isFailure) return@withContext respond(socket, 400, err(r.exceptionOrNull()?.message ?: "import failed"))
                settingsJson().put("ok", true).put(
                    "note",
                    "imported into the app only; POST /settings/verify (01 clears every setting it proves), then write the rest " +
                        "with /settings/write?all=true",
                )
            }
            method == "POST" && path == "/settings/preset" -> {
                val preset = when (q["name"]) {
                    "defaults" -> com.infusionset.twiistoff.pump.PumpSettings.DEFAULTS
                    "bench-replay" -> com.infusionset.twiistoff.pump.PumpSettings.BENCH_REPLAY
                    else -> return@withContext respond(socket, 400, err("name must be defaults or bench-replay"))
                }
                val changed = setup.settingsStore().replace(preset)
                settingsJson().put("ok", true).put("changed", JSONArray(changed.map { it.name }))
                    .put("note", "loaded in the app only; nothing was written to the pump")
            }
            method == "POST" && path == "/settings/set" -> {
                // Body: a JSON object with any export fields to change (e.g. {"maxBolusUe2": 400}).
                // Stores them and writes the setting(s) that changed, then re-verifies.
                val next = com.infusionset.twiistoff.pump.PumpSettings.fromJson(body.ifBlank { "{}" }, setup.settingsStore().current(), requireHeader = false)
                    .getOrElse { return@withContext respond(socket, 400, err(it.message ?: "invalid settings")) }
                return@withContext runBatch(socket, "settings-set") { setup.applySettings(next, "rest") }
            }
            method == "POST" && path == "/settings/write" -> {
                // Write stored values: ?setting=NAME (or opcode hex), ?all=true for every unwritten one, or both.
                val store = setup.settingsStore()
                val all = q["all"]?.toBooleanStrictOrNull() == true
                val one = q["setting"]?.let { name ->
                    com.infusionset.twiistoff.pump.PumpSettings.Setting.byName(name)
                        ?: return@withContext respond(socket, 400, err("unknown setting $name"))
                }
                if (!all && one == null) return@withContext respond(socket, 400, err("use ?setting=<name|opcode>, ?all=true, or both"))
                val which = (if (all) store.unwritten.value else emptySet()) + listOfNotNull(one)
                if (which.isEmpty()) return@withContext respond(socket, 200, settingsJson().put("ok", true).put("note", "nothing to write"))
                return@withContext runBatch(socket, "settings-write") { setup.writeStored(which, "rest") }
            }
            method == "POST" && path == "/settings/write-limits" ->
                // Change delivery limits wizard: with basal stopped, write the limits and every unwritten setting.
                return@withContext runBatch(socket, "settings-write-limits") { setup.writeLimits("rest") }
            method == "POST" && (path == "/settings/configure" || path == "/setup/configure") ->
                return@withContext runBatch(socket, "configure") { setup.configure("rest") }
            method == "POST" && (path == "/settings/verify" || path == "/setup/verify") ->
                return@withContext runSetupAction(socket, "verify") {
                    setup.verify("rest").map { if (it) "verify=01: the pump holds this app's settings" else "verify=00: the pump's settings differ from this app's" }
                }

            // ---- Conditions and recovery wizards (same plan as the app's Recovery pages) -----------
            method == "GET" && path == "/pump/conditions" -> conditionsJson()
            method == "GET" && path == "/recovery" -> {
                val kind = q["kind"]?.let { k -> com.infusionset.twiistoff.pump.RecoveryWizards.Kind.entries.firstOrNull { it.name.equals(k, true) } }
                    ?: com.infusionset.twiistoff.pump.RecoveryWizards.suggest(setup.conditions())
                recoveryJson(kind)
            }
            method == "POST" && path == "/recovery/begin" -> {
                val kind = q["kind"]?.let { k -> com.infusionset.twiistoff.pump.RecoveryWizards.Kind.entries.firstOrNull { it.name.equals(k, true) } }
                    ?: return@withContext respond(socket, 400, err("kind required: " + com.infusionset.twiistoff.pump.RecoveryWizards.Kind.entries.joinToString { it.name }))
                setup.beginRecovery(kind.name, "rest")
                recoveryJson(kind).put("ok", true)
            }
            method == "POST" && path == "/recovery/choice" -> {
                val same = q["sameCassette"]?.toBooleanStrictOrNull()
                val line = q["lineFixed"]?.toBooleanStrictOrNull()
                if (same == null && line == null) return@withContext respond(socket, 400, err("use sameCassette=true|false and/or lineFixed=true|false"))
                return@withContext runSetupAction(socket, "recovery-choice") { setup.recoveryChoice(same, line, "rest") }
            }
            method == "POST" && path == "/setup/new-cassette" ->
                return@withContext runSetupAction(socket, "new-cassette") { setup.beginNewCassette("rest") }
            method == "POST" && path == "/pump/stop-basal" ->
                return@withContext runSetupAction(socket, "stop-basal") { setup.stopBasal("rest") }
            method == "POST" && path == "/pump/resume-basal" ->
                return@withContext runSetupAction(socket, "resume-basal") { setup.resumeBasal("rest") }
            method == "POST" && path == "/pump/silence" ->
                return@withContext runSetupAction(socket, "silence") { setup.silenceAlarms("rest") }
            method == "POST" && path == "/pump/battery-change" ->
                return@withContext runSetupAction(socket, "battery-change") { setup.batteryChange("rest") }
            method == "POST" && path == "/pump/cassette-change" ->
                return@withContext runSetupAction(socket, "cassette-change") { setup.cassetteChange("rest") }
            method == "POST" && path == "/pump/cassette-volume" -> {
                val ue2 = parseUnits(q, -1)?.takeIf { it > 0 }
                    ?: return@withContext respond(socket, 400, err("units=<U> or volumeUe2=<hundredths> required"))
                return@withContext runSetupAction(socket, "cassette-volume") { setup.adjustCassetteVolume(ue2, "rest") }
            }
            method == "POST" && (path == "/pump/clear-alert" || path == "/pump/clear-notice") -> {
                val mask = q["mask"]?.removePrefix("0x")?.toIntOrNull(16)
                    ?: return@withContext respond(socket, 400, err("mask=<hex u16> required"))
                return@withContext runSetupAction(socket, path.substringAfterLast('/')) {
                    if (path.endsWith("alert")) setup.clearAlert(mask, "rest") else setup.clearNotice(mask, "rest")
                }
            }
            method == "POST" && path == "/pump/rearm" ->
                return@withContext runSetupAction(socket, "rearm") { setup.rearm("rest") }
            method == "POST" && path == "/pump/calculator-bolus" -> {
                // Bench: 0x8400 with an optional BG, or 0x8401 when carbs are given. Sent once.
                val ue2 = parseUnits(q, -1)?.takeIf { it > 0 }
                    ?: return@withContext respond(socket, 400, err("units=<U> required"))
                val bgE2 = q["bg"]?.toDoubleOrNull()?.let { Math.round(it * 100).toInt() } ?: 0
                val carbs = q["carbs"]?.toIntOrNull() ?: 0
                return@withContext runSetupAction(socket, "calculator-bolus") { setup.calculatorBolus(ue2, bgE2, carbs, "rest") }
            }
            method == "POST" && path == "/scan/start" -> { stopAutoForManual(); ble.startScan(); ok() }
            method == "POST" && path == "/scan/stop" -> { ble.stopScan(); ok() }
            method == "POST" && path == "/connect" -> {
                val address = q["address"] ?: return@withContext respond(socket, 400, err("address required"))
                stopAutoForManual()
                // A new connection is a new protocol session: drop every piece of cached session
                // material BEFORE the link is (re)established. arming later starts from nothing.
                link.reset("connect")
                setup.resetStages("connect")
                val connected = ble.connectAndAwait(address)
                statusJson().put("ok", connected).put(
                    "note",
                    if (connected) {
                        "CONNECTED; the first connect after an app restart recycles any BLE link inherited " +
                            "from the previous process so the pump issues fresh session material - arm next"
                    } else {
                        "not connected; check GET /status.error and that the pump is advertising"
                    },
                )
            }
            method == "POST" && path == "/disconnect" -> {
                auto?.cancel("disconnected")
                setup.resetStages("disconnect")
                link.reset("disconnect")
                ble.disconnect()
                ok()
            }
            method == "POST" && path == "/reconnect" -> {
                val address = ble.status.value.address
                    ?: return@withContext respond(socket, 400, err("not connected - no address to reconnect to"))
                link.reset("reconnect")
                val connected = ble.connectAndAwait(address)
                statusJson().put("ok", connected)
            }
            method == "GET" && path == "/gatt" -> gattJson()
            method == "GET" && path == "/read" -> {
                val key = resolveKey(q["key"]) ?: return@withContext respond(socket, 400, err("unknown key"))
                ble.read(key).fold(
                    onSuccess = { data -> JSONObject().put("key", key).put("hex", data.toHex()) },
                    onFailure = { e -> err(e.message ?: "read failed") },
                )
            }
            method == "POST" && path == "/write" -> {
                val key = resolveKey(q["key"]) ?: return@withContext respond(socket, 400, err("unknown key"))
                val payload = parseHex(body)
                    ?: return@withContext respond(socket, 400, err("body must be hex"))
                val withResponse = q["resp"]?.toBooleanStrictOrNull() ?: true
                when (val r = ble.write(key, payload, "rest", withResponse)) {
                    is WriteResult.Sent -> JSONObject().put("ok", true).put("key", key).put("echo", r.echoed.toHex())
                    is WriteResult.Failed -> err(r.error)
                }
            }
            method == "POST" && path == "/subscribe" -> {
                val key = resolveKey(q["key"]) ?: return@withContext respond(socket, 400, err("unknown key"))
                ble.subscribe(key); ok()
            }
            method == "POST" && path == "/unsubscribe" -> {
                val key = resolveKey(q["key"]) ?: return@withContext respond(socket, 400, err("unknown key"))
                ble.unsubscribe(key); ok()
            }
            method == "POST" && path == "/subscribe-all" -> { ble.subscribeAll(); ok() }
            method == "GET" && path == "/bond" -> bondJson()
            method == "POST" && path == "/pin" -> {
                val value = q["value"] ?: return@withContext respond(socket, 400, err("value required"))
                ble.prefs.lastPin = value
                ble.prefs.inAppPasskey = true
                val pending = ble.bond.request.value != null
                if (pending) ble.bond.submitPin(value)
                ok().put("pending", pending)
            }
            method == "POST" && path == "/bond/start" -> {
                stopAutoForManual()
                val address = q["address"] ?: ble.status.value.address
                    ?: return@withContext respond(socket, 400, err("address required"))
                JSONObject().put("ok", ble.bond.startBond(address))
            }
            method == "POST" && path == "/bond/forget" -> {
                val address = q["address"] ?: ble.status.value.address
                    ?: return@withContext respond(socket, 400, err("address required"))
                JSONObject().put("ok", ble.bond.forgetBond(address))
            }
            method == "GET" && path == "/notifications" -> notificationsJson(q["limit"]?.toIntOrNull() ?: 50)
            method == "GET" && path == "/pump/observed" -> observedJson(
                limit = q["limit"]?.toIntOrNull() ?: 100,
                pushes = q["pushes"]?.toIntOrNull() ?: 10,
            )
            method == "POST" && path == "/pump/observed/clear" -> { link.observer.clear(); ok() }
            method == "GET" && path == "/pump/events" -> {
                val start = q["start"]?.toLongOrNull(16) ?: link.state.value.latestTherapyEvent
                if (start == null) return@withContext respond(socket, 409, err("no event id yet (wait for pumpStatus)"))
                val count = (q["count"]?.toIntOrNull() ?: 20).coerceIn(1, 200)
                val arr = org.json.JSONArray()
                var id = start
                repeat(count) {
                    val res = link.readEvent(id)
                    res.onSuccess { e ->
                        arr.put(
                            JSONObject()
                                .put("eventId", e.eventId)
                                .put("type", e.type)
                                .put("typeHex", "0x%04X".format(e.type))
                                .put("size", e.size)
                                .put("logfile", e.logfile)
                                .put("timestamp", e.timestamp)
                                .put("timeOffsetMinutes", e.timeOffsetMinutes)
                                .put("resetCount", e.resetCount)
                                .put("data", e.data.joinToString("") { b -> "%02X".format(b) })
                                // Same decode as the History screen (protocol/EventTypes.kt).
                                .put("name", com.infusionset.twiistoff.protocol.EventTypes.name(e.type) ?: JSONObject.NULL)
                                .put("family", com.infusionset.twiistoff.protocol.EventTypes.family(e.type).name)
                                .put(
                                    "summary",
                                    com.infusionset.twiistoff.protocol.EventTypes.summary(e.type, e.data, e.timeOffsetMinutes)
                                        ?: JSONObject.NULL,
                                ),
                        )
                    }
                    id--
                }
                JSONObject().put("from", start).put("count", arr.length()).put("events", arr)
            }
            method == "GET" && path == "/pump/history" -> {
                val rows = history?.recent(q["limit"]?.toIntOrNull() ?: 200) ?: emptyList()
                JSONObject()
                    .put("count", history?.count() ?: 0)
                    .put("samples", org.json.JSONArray(rows.map { s ->
                        JSONObject()
                            .put("timeMs", s.timeMs)
                            .put("pumpState", s.pumpState)
                            .put("alarmBits", s.alarmBits)
                            .put("alarmCode", s.alarmCode)
                            .put("alertBits", s.alertBits)
                            .put("noticeBits", s.noticeBits)
                            .put("messages", JSONArray(pumpMessages(s.alarmBits, s.alarmCode, s.alertBits, s.noticeBits).map { it.label }))
                            .put("battery", s.battery)
                            .put("selfTest", s.selfTest)
                            .put("priming", s.priming)
                            .put("therapyEvent", s.therapyEvent)
                            .put("token", s.token)
                    }))
            }
            method == "GET" && path == "/pump/activity" -> activityJson()
            method == "GET" && path == "/pump/ready" -> {
                val r = link.readinessDetail()
                JSONObject()
                    // `ready` kept as the one-line verdict ("NOT READY: …" / "CAN DELIVER; …").
                    .put("ready", r.verdict)
                    .put("canDeliver", r.canDeliver)
                    .put("pumpReady", r.pumpReady)
                    .put("isDelivering", r.isDelivering)
                    .put("basalRateUe2", r.basalRateUe2 ?: JSONObject.NULL)
                    .put("blockers", JSONArray(r.blockers))
                    .put("notes", JSONArray(r.notes))
                    .put("messages", link.state.value.let { s -> pumpMessagesJson(s.alarmBits, s.alarmCode, s.alertBits, s.noticeBits) })
                    .put("commandPath", r.commandPath.name)
                    .put("firmwareWarning", link.state.value.firmwareWarning ?: JSONObject.NULL)
                    .put("status", link.state.value.let { s ->
                        JSONObject().put("pumpState", s.pumpState ?: JSONObject.NULL)
                            .put("pumpStateBits", s.pumpState?.let { JSONArray(ProtocolStatus.pumpStateBitNames(it)) } ?: JSONObject.NULL)
                            .put("alarmBits", s.alarmBits ?: JSONObject.NULL)
                            .put("alarmCode", s.alarmCode ?: JSONObject.NULL)
                            .put("alarmResetSupported", s.alarmResetSupported ?: JSONObject.NULL)
                            .put("alertBits", s.alertBits ?: JSONObject.NULL)
                            .put("noticeBits", s.noticeBits ?: JSONObject.NULL)
                            .put("selfTest", s.selfTestPercent ?: JSONObject.NULL)
                            .put("priming", s.primingStatus ?: JSONObject.NULL)
                    })
            }
            method == "GET" && path == "/pump/state" -> {
                val s = link.state.value
                JSONObject()
                    .put("armed", s.armed)
                    .put("sessionSalt", s.sessionSalt ?: JSONObject.NULL)
                    .put("startSeq", s.startSeq ?: JSONObject.NULL)
                    .put("nextPacket", s.nextPacket)
                    .put("lastSeq", s.lastSeq)
                    .put("lastStatus", s.lastStatus ?: JSONObject.NULL)
                    .put("commands", s.commands)
                    .put("responses", s.responses)
                    .put("token", "0x%04x".format(link.currentToken()))
                    .put("lastPayloadSent", s.lastPayloadSent ?: JSONObject.NULL)
                    .put("lastReplacementSize", s.lastReplacementSize ?: JSONObject.NULL)
                    .put("lastReplacementSha256", s.lastReplacementSha256 ?: JSONObject.NULL)
                    .put("pumpTimeUtcSeconds", s.pumpTimeUtcSeconds ?: JSONObject.NULL)
                    .put("pumpTimeUtc", s.pumpTimeUtcSeconds?.let { SetTimePayload.utcIso(it) } ?: JSONObject.NULL)
                    .put("timeOffsetMinutes", s.timeOffsetMinutes ?: JSONObject.NULL)
                    .put("basalRateUe2", s.basalRateUe2 ?: JSONObject.NULL)
                    .put("therapyState", s.therapyState?.let { "0x%04X".format(it) } ?: JSONObject.NULL)
                    .put("therapyStateText", s.therapyState?.let { TherapyState.describe(it) } ?: JSONObject.NULL)
                    .put("basalRunning", s.basalRunning)
                    .put("tempBasalActive", s.tempBasalActive)
                    .put("tempBasalDurationRequestedMin", s.tempBasalDurationRequestedMin ?: JSONObject.NULL)
                    .put("tempBasalDurationRemainingMin", s.tempBasalDurationRemainingMin ?: JSONObject.NULL)
                    .put("tempBasalModifierPercent", s.tempBasalModifierPercent ?: JSONObject.NULL)
                    .put("netBasalRatePercent", s.netBasalRatePercent ?: JSONObject.NULL)
                    .put("netBasalRateUe2PerHour", s.netBasalRateUe2PerHour ?: JSONObject.NULL)
                    .put("closedLoopEnabled", s.closedLoopEnabled ?: JSONObject.NULL)
                    .put("pumpState", s.pumpState?.let { ProtocolStatus.describePumpState(it) } ?: JSONObject.NULL)
                    .put("pumpStateBits", s.pumpState?.let { JSONArray(ProtocolStatus.pumpStateBitNames(it)) } ?: JSONObject.NULL)
                    .put("alarmResetSupported", s.alarmResetSupported ?: JSONObject.NULL)
                    .put("messages", pumpMessagesJson(s.alarmBits, s.alarmCode, s.alertBits, s.noticeBits))
                    .put("notificationAudioBitField", s.notificationAudioBitField ?: JSONObject.NULL)
                    .put("resetCount", s.resetCount ?: JSONObject.NULL)
                    .put("lastBolusVolumeUe2", s.lastBolusVolumeUe2 ?: JSONObject.NULL)
                    .put("lastBolusCategory", s.lastBolusCategory?.let { ProtocolStatus.bolusCategoryName(it) } ?: JSONObject.NULL)
                    .put("commandPath", s.commandPath.name)
                    .put("commandPathDetail", s.commandPath.label)
                    .put("lastReboot", s.lastReboot ?: JSONObject.NULL)
                    .put("lastTherapyOutcome", s.lastTherapyOutcome ?: JSONObject.NULL)
                    .put("autoRearmOnReboot", link.autoRearmOnReboot)
                    .put("risMessagesVersion", s.risMessagesVersion?.let { com.infusionset.twiistoff.pump.RisGate.format(it) } ?: JSONObject.NULL)
                    .put("risEventsVersion", s.risEventsVersion?.let { com.infusionset.twiistoff.pump.RisGate.format(it) } ?: JSONObject.NULL)
                    .put("risOperatingMode", s.risOperatingMode ?: JSONObject.NULL)
                    .put("firmwareTested", com.infusionset.twiistoff.pump.RisGate.tested(s.risMessagesVersion, s.risEventsVersion) ?: JSONObject.NULL)
                    .put("firmwareWarning", s.firmwareWarning ?: JSONObject.NULL)
                    .put("lastRekeyAtMs", s.lastRekeyAtMs ?: JSONObject.NULL)
                    .put("notificationAudio", com.infusionset.twiistoff.pump.PumpConditions.audioText(s.notificationAudioBitField))
                    .put("configurationState", s.configurationState?.let { "0x%04X".format(it) } ?: JSONObject.NULL)
                    .put("mtu", ble.status.value.mtu ?: JSONObject.NULL)
                    .put("error", s.error ?: JSONObject.NULL)
            }
            method == "POST" && path == "/mtu" -> {
                val requested = q["value"]?.toIntOrNull()
                    ?: return@withContext respond(socket, 400, err("value required (decimal ATT MTU, e.g. 247)"))
                if (requested < 23 || requested > 517) {
                    return@withContext respond(socket, 400, err("value must be between 23 and 517 (ATT MTU range)"))
                }
                ble.requestMtu(requested).fold(
                    onSuccess = { granted ->
                        JSONObject()
                            .put("ok", true)
                            .put("requested", requested)
                            .put("granted", granted)
                            .put("requiredForPump", MtuPolicy.REQUIRED)
                            .put("commandChannelUsable", MtuPolicy.isUsable(granted))
                    },
                    onFailure = { e ->
                        JSONObject()
                            .put("ok", false)
                            .put("requested", requested)
                            .put("granted", JSONObject.NULL)
                            .put("error", "MTU request failed: ${e.message}")
                            .put("hint", "connect first; Android can refuse or lower the request (the pump link needs ${MtuPolicy.REQUIRED})")
                    },
                )
            }
            method == "POST" && path == "/pump/time" -> {
                val epoch = q["epochSeconds"]?.toLongOrNull()
                if (q["epochSeconds"] != null && epoch == null) {
                    return@withContext respond(socket, 400, err("epochSeconds must be decimal Unix seconds"))
                }
                // POST is used because this changes the pump; epochSeconds exists for tests/scripts.
                val nowMs = epoch?.let { it * 1000L } ?: System.currentTimeMillis()
                link.setTime(nowMs).fold(
                    onSuccess = { t ->
                        JSONObject()
                            .put("ok", true)
                            .put("opcode", "0x%04x".format(SetTimePayload.OPCODE))
                            .put("responseOpcode", "0x%04x".format(t.responseOpcode))
                            .put("targetPumpSeconds", t.targetPumpSeconds)
                            .put("targetUtc", t.targetUtc)
                            .put("timeZoneOffsetMinutes", t.timeZoneOffsetMinutes)
                            .put("oldPumpTimeUtc", t.oldUtc ?: JSONObject.NULL)
                            .put("newPumpTimeUtc", t.newUtc ?: JSONObject.NULL)
                            .put("residualSeconds", t.residualSeconds ?: JSONObject.NULL)
                            .put("payloadSent", t.payloadSentHex)
                            .put("responsePayload", t.responsePayloadHex)
                    },
                    onFailure = { e -> err(e.message ?: "setTime failed") },
                )
            }
            method == "POST" && path == "/pump/temp-basal" -> {
                // Temporary basal control. The absolute form 0x8102 was verified live on the
                // bench pump 2026-11-30: token || rate_UE2PerHour(u16 LE) || duration_minutes(u16 LE),
                // answer 0x8182, and the next pumpStatus shows the requested rate in bytes 42-43 with
                // tempBasalModifier_percent = 0. Pump limits measured: rate 0.10-22.00 U/h (or exactly
                // 0), duration 30-1440 minutes. A second command while one runs is refused (0x13ED):
                // call /pump/temp-basal/stop first.
                // Percent form (0x8101): ?percent=0..200 of the programmed pattern.
                q["percent"]?.let { pctText ->
                    val pct = pctText.toIntOrNull() ?: return@withContext respond(socket, 400, err("percent must be a whole number 0-200"))
                    val dur = q["duration"]?.toIntOrNull() ?: q["minutes"]?.toIntOrNull()
                        ?: return@withContext respond(socket, 400, err("duration required (minutes, 30-1440)"))
                    val pr = link.setTempBasalPercent(pct, dur)
                    val pf = pr.exceptionOrNull()
                    if (pf != null) return@withContext respond(socket, if (pf is IllegalArgumentException) 400 else 409, err(pf.message ?: "temp basal failed"))
                    val pc = pr.getOrThrow()
                    return@withContext respond(
                        socket, 200,
                        JSONObject().put("ok", true).put("opcode", "0x%04x".format(pc.sentOpcode))
                            .put("responseOpcode", "0x%04x".format(pc.responseOpcode))
                            .put("payloadSent", pc.payloadSentHex ?: JSONObject.NULL)
                            .put("percent", pct).put("durationMinutes", dur)
                            .put("observed", tempBasalStatusJson(pc.observed)),
                    )
                }
                val rateUe2 = q["rateUe2"]?.toIntOrNull()
                    ?: q["rate"]?.toDoubleOrNull()?.let { Math.round(it * 100).toInt() }
                    ?: return@withContext respond(
                        socket,
                        400,
                        err("rate required: rate=<U/h, e.g. 0.5> or rateUe2=<0.01 U/h, e.g. 50>"),
                    )
                val duration = q["duration"]?.toIntOrNull() ?: q["minutes"]?.toIntOrNull()
                    ?: return@withContext respond(socket, 400, err("duration required (minutes, 30-1440)"))
                val res = link.setTempBasal(rateUe2, duration)
                val failure = res.exceptionOrNull()
                if (failure != null) {
                    return@withContext respond(
                        socket,
                        if (failure is IllegalArgumentException) 400 else 409,
                        err(failure.message ?: "temp basal failed")
                            .put("rateUe2PerHour", rateUe2)
                            .put("durationMinutes", duration),
                    )
                }
                val c = res.getOrThrow()
                JSONObject()
                    .put("ok", true)
                    .put("opcode", "0x%04x".format(c.sentOpcode))
                    .put("opcodeName", ProtocolStatus.opcodeName(c.sentOpcode))
                    .put("responseOpcode", "0x%04x".format(c.responseOpcode))
                    .put("payloadSent", c.payloadSentHex ?: JSONObject.NULL)
                    .put("responsePayload", c.responsePayloadHex)
                    .put("rateUe2PerHour", c.rateUe2PerHour ?: JSONObject.NULL)
                    .put("rateUPerHour", c.rateUe2PerHour?.let { it / 100.0 } ?: JSONObject.NULL)
                    .put("durationMinutes", c.durationMinutes ?: JSONObject.NULL)
                    .put("observedInNextStatus", c.observedInNextStatus)
                    .put("confirmed", c.confirmed)
                    .put("observed", tempBasalStatusJson(c.observed))
                    .put("verifiedLive", true)
            }
            method == "POST" && path == "/pump/temp-basal/stop" -> {
                // stopTempBasal 0x8104 (token only). Verified live 2026-11-30: answer 0x8184 and the
                // next pumpStatus clears bytes 46-51 and returns to the programmed basal pattern.
                val res = link.stopTempBasal()
                val failure = res.exceptionOrNull()
                if (failure != null) {
                    return@withContext respond(
                        socket,
                        if (failure is IllegalArgumentException) 400 else 409,
                        err(failure.message ?: "temp basal stop failed"),
                    )
                }
                val c = res.getOrThrow()
                JSONObject()
                    .put("ok", true)
                    .put("opcode", "0x%04x".format(c.sentOpcode))
                    .put("opcodeName", ProtocolStatus.opcodeName(c.sentOpcode))
                    .put("responseOpcode", "0x%04x".format(c.responseOpcode))
                    .put("payloadSent", c.payloadSentHex ?: JSONObject.NULL)
                    .put("responsePayload", c.responsePayloadHex)
                    .put("observedInNextStatus", c.observedInNextStatus)
                    .put("confirmed", c.confirmed)
                    .put("observed", tempBasalStatusJson(c.observed))
                    .put("verifiedLive", true)
            }
            method == "POST" && path == "/pump/replacement" -> {
                val raw = q["blob"] ?: body.trim()
                if (raw.isBlank()) {
                    return@withContext respond(
                        socket,
                        400,
                        err("blob required (${ReplacementData.MIN_BYTES}-${ReplacementData.MAX_BYTES}-byte replacement blob as hex)"),
                    )
                }
                val blob = ReplacementData.parseHex(raw)
                    ?: return@withContext respond(socket, 400, err("blob must be valid hex bytes"))
                val preview = ReplacementData.preview(raw)
                val confirm = q["confirm"]?.toBooleanStrictOrNull() ?: false
                // ?unarmed=true = pairing-mode write path (write the blob before arming, as registration does).
                val unarmed = q["unarmed"]?.toBooleanStrictOrNull() ?: false
                val info = JSONObject()
                    .put("size", preview.size)
                    .put("expectedSize", "${ReplacementData.MIN_BYTES}-${ReplacementData.MAX_BYTES}")
                    .put("infoBytes", ReplacementData.INFO_BYTES)
                    .put("signatureBytes", preview.signatureBytes)
                    .put("derSignatureOk", preview.derSignatureOk)
                    .put("expirationUtc", preview.expirationUtc ?: JSONObject.NULL)
                    .put("sha256", preview.sha256)
                    .put("characteristic", ReplacementData.CHARACTERISTIC)
                    .put("chunkSizes", JSONArray(preview.chunkSizes))
                    .put("pumpSerial", pumpSerial() ?: JSONObject.NULL)
                    .put("armed", link.state.value.armed)
                    .put("mtu", ble.status.value.mtu ?: JSONObject.NULL)
                if (!preview.valid) {
                    return@withContext respond(socket, 400, err(preview.error ?: "invalid blob").put("blob", info))
                }
                if (!confirm) {
                    // Two-step confirm: a call without confirm=true is a dry run and writes NOTHING.
                    return@withContext respond(
                        socket,
                        200,
                        JSONObject()
                            .put("ok", true)
                            .put("stage", "preview")
                            .put("wrote", false)
                            .put("requires", "confirm=true")
                            .put(
                                "note",
                                "preview only - repeat with confirm=true to write the blob; a stale blob's " +
                                    "expiration is at info[12] (issue + ${ReplacementData.VALIDITY_DAYS} days)",
                            )
                            .put("blob", info),
                    )
                }
                link.writeReplacement(blob, allowUnarmed = unarmed).fold(
                    onSuccess = { w ->
                        val chunks = JSONArray()
                        w.chunks.forEach { c ->
                            chunks.put(
                                JSONObject()
                                    .put("index", c.index)
                                    .put("size", c.size)
                                    .put("echo", c.echoedHex)
                                    .put("echoBytes", c.echoedBytes),
                            )
                        }
                        JSONObject()
                            .put("ok", true)
                            .put("stage", "written")
                            .put("wrote", true)
                            .put("size", w.size)
                            .put("sha256", w.sha256)
                            .put("characteristic", ReplacementData.CHARACTERISTIC)
                            .put("expirationUtc", preview.expirationUtc ?: JSONObject.NULL)
                            .put("pumpSerial", pumpSerial() ?: JSONObject.NULL)
                            .put("mtu", w.mtu ?: JSONObject.NULL)
                            .put("chunks", chunks)
                            // Finalisation ack: the REAL "did the pump accept it?" signal (not the GATT write).
                            .put("adopted", w.adopted ?: JSONObject.NULL)
                            .put("responseCode", w.responseCode ?: JSONObject.NULL)
                            .put("transferResult", w.transferResult ?: JSONObject.NULL)
                            .put("ackHex", w.ackHex ?: JSONObject.NULL)
                            .put("ackNote", w.ackNote ?: JSONObject.NULL)
                    },
                    onFailure = { e -> err(e.message ?: "replacement write failed") },
                )
            }
            method == "GET" && path == "/pump/replacement/readback" -> {
                val expected = q["expectedSha256"] ?: q["sha256"]
                if (q["gatt"]?.toBooleanStrictOrNull() == true) {
                    // Diagnostic: the plain GATT read is refused by the pump. Not the real readback.
                    return@withContext link.gattReadReplacement().fold(
                        onSuccess = { r ->
                            respond(
                                socket,
                                200,
                                JSONObject()
                                    .put("ok", true)
                                    .put("readback", "gatt-attempt")
                                    .put("readable", r.readable)
                                    .put("bytes", r.bytes ?: JSONObject.NULL)
                                    .put("hex", r.hex ?: JSONObject.NULL)
                                    .put("error", r.error ?: JSONObject.NULL)
                                    .put("explanation", r.explanation),
                            )
                        },
                        onFailure = { e -> respond(socket, 200, err(e.message ?: "GATT read attempt failed")) },
                    )
                }
                // ?trigger=HEX sweeps the e5332027 write-request payload;
                // "none" skips the write (falls back to the trigger-read), "" writes an empty value.
                val trig = when (val t = q["trigger"]) {
                    null -> "00"
                    "none" -> null
                    else -> t
                }
                link.readReplacementBlob(expected, triggerHex = trig).fold(
                    onSuccess = { r ->
                        JSONObject()
                            .put("ok", true)
                            .put("readback", "notify")
                            .put("bytes", r.bytes)
                            .put("sha256", r.sha256)
                            .put("chunkSizes", JSONArray(r.chunkSizes))
                            .put("packets", r.chunkSizes.size)
                            .put("statusCode", r.statusCode ?: JSONObject.NULL)
                            .put("statusSeen", r.statusSeen)
                            .put("statusOk", r.statusOk)
                            .put("complete", r.complete)
                            .put("missingPackets", JSONArray(r.missingPackets))
                            .put("infoBytes", ReplacementData.INFO_BYTES)
                            .put("signatureBytes", r.signatureBytes)
                            .put("derSignatureOk", r.derSignatureOk)
                            .put("expirationUtc", r.expirationUtc ?: JSONObject.NULL)
                            .put("expectedSha256", r.expectedSha256 ?: JSONObject.NULL)
                            .put("matchesExpected", r.matchesExpected ?: JSONObject.NULL)
                            .put("matchesLastWrite", r.matchesLastWrite ?: JSONObject.NULL)
                            .put("hex", r.hex)
                    },
                    onFailure = { e -> err(e.message ?: "readback failed") },
                )
            }
            method == "POST" && path == "/pump/registration-handshake" -> {
                // The app's whole registration sequence in one controlled call: read SRI → read the
                // stored blob → pause → write → read back, on the unarmed pairing-mode connection.
                val blob = ReplacementData.completeBlob(body)
                    ?: return@withContext respond(
                        socket,
                        400,
                        err("body must be a ${ReplacementData.MIN_BYTES}-${ReplacementData.MAX_BYTES}-byte blob as hex"),
                    )
                val confirm = q["confirm"]?.toBooleanStrictOrNull() ?: false
                val pause = q["pauseMs"]?.toLongOrNull()?.coerceIn(0, 15_000) ?: 0L
                if (!confirm) {
                    return@withContext respond(
                        socket,
                        200,
                        JSONObject()
                            .put("ok", true)
                            .put("stage", "preview")
                            .put("wrote", false)
                            .put("requires", "confirm=true")
                            .put("sha256", ReplacementData.sha256Hex(blob))
                            .put("pauseMs", pause)
                            .put(
                                "note",
                                "reads SRI + stored blob, pauses, writes, reads back on the unarmed " +
                                    "pairing-mode connection; confirm=true to run",
                            ),
                    )
                }
                link.performRegistrationHandshake(blob, pauseMs = pause).fold(
                    onSuccess = { h ->
                        JSONObject()
                            .put("ok", true)
                            .put("stage", "handshake")
                            .put("verdict", h.verdict)
                            .put("adopted", h.adopted)
                            .put("pauseMs", h.pauseMs)
                            .put("sriHex", h.sriHex ?: JSONObject.NULL)
                            .put("beforeSha256", h.blobBefore.sha256)
                            .put("beforeBytes", h.blobBefore.bytes)
                            .put("beforeExpirationUtc", h.blobBefore.expirationUtc ?: JSONObject.NULL)
                            .put("writeSha256", h.write.sha256)
                            .put("writeRejected", h.write.rejected ?: JSONObject.NULL)
                            .put("writeAckCodes", JSONArray(h.write.ackCodes))
                            .put("writePushPackets", h.write.pushPackets)
                            .put("writeResponseCode", h.write.responseCode ?: JSONObject.NULL)
                            .put("writeTransferResult", h.write.transferResult ?: JSONObject.NULL)
                            .put("writeAckNote", h.write.ackNote ?: JSONObject.NULL)
                            .put("afterSha256", h.blobAfter.sha256)
                            .put("afterBytes", h.blobAfter.bytes)
                            .put("afterExpirationUtc", h.blobAfter.expirationUtc ?: JSONObject.NULL)
                    },
                    onFailure = { e -> err(e.message ?: "registration handshake failed") },
                )
            }
            method == "POST" && path == "/pump/raw-wire" -> {
                val raw = q["hex"] ?: q["wire"] ?: body.trim()
                val bytes = RawWireBytes.parse(raw)
                RawWireBytes.rejectReason(bytes)?.let { why ->
                    return@withContext respond(socket, 400, err(why))
                }
                val confirm = q["confirm"]?.toBooleanStrictOrNull() ?: false
                if (!confirm) {
                    // Two-step confirm: the bytes are written verbatim and can carry ANY opcode.
                    return@withContext respond(
                        socket,
                        409,
                        JSONObject()
                            .put("ok", false)
                            .put("wrote", false)
                            .put("requires", "confirm=true")
                            .put("bytes", bytes!!.size)
                            .put("armed", link.state.value.armed)
                            .put("error", "raw-wire requires confirm=true: sealed bytes are written verbatim to ${RawWireBytes.COMMAND_CHARACTERISTIC}"),
                    )
                }
                val withResponse = q["resp"]?.toBooleanStrictOrNull() ?: false
                link.rawWire(raw, withResponse).fold(
                    onSuccess = { w ->
                        JSONObject()
                            .put("ok", true)
                            .put("wrote", true)
                            .put("bytes", w.bytes)
                            .put("hex", w.hex)
                            .put("decrypted", w.decrypted)
                            .put("opcode", w.opcode?.let { "0x%04x".format(it) } ?: JSONObject.NULL)
                            .put("opcodeName", w.opcodeName ?: JSONObject.NULL)
                            .put("seq", w.seq ?: JSONObject.NULL)
                            .put("packet", w.packet ?: JSONObject.NULL)
                            .put("payload", w.payloadHex ?: JSONObject.NULL)
                            .put("authOk", w.authOk ?: JSONObject.NULL)
                            .put("crcOk", w.crcOk ?: JSONObject.NULL)
                            .put("wroteWithResponse", w.wroteWithResponse)
                            .put("counterAdvanced", w.counterAdvanced)
                            .put("note", w.note)
                    },
                    onFailure = { e -> err(e.message ?: "raw-wire failed") },
                )
            }
            method == "POST" && path == "/connect-pump" -> {
                stopAutoForManual()
                ble.startScan()
                var pump: com.infusionset.twiistoff.ble.ScannedDevice? = null
                val deadline = System.currentTimeMillis() + 12_000
                while (System.currentTimeMillis() < deadline) {
                    pump = ble.devices.value.values.firstOrNull { it.isPumpCandidate }
                    if (pump != null) break
                    kotlinx.coroutines.delay(250)
                }
                ble.stopScan()
                if (pump == null) {
                    err("no pump found in scan")
                } else {
                    link.reset("connect-pump")
                    val connected = ble.connectAndAwait(pump.address)
                    JSONObject().put("ok", connected).put("address", pump.address).put("name", pump.name ?: "")
                }
            }
            method == "POST" && path == "/pump/arm" -> {
                // Empty body / no ltss = re-arm with the STORED LTSS (prefs.ltss). Re-arming on the
                // existing link is how the command path comes back after a pump reboot
                // (docs/driver/ble-and-session.md §2).
                val (ltss, ltssSource) = PumpReadiness.resolveArmLtss(q["ltss"] ?: body, ble.prefs.ltss)
                    .getOrElse { return@withContext respond(socket, 400, err(it.message ?: "ltss required")) }
                // Persist so the Dev screen's arm field is pre-filled next launch (the UI path does
                // this via MainViewModel).
                if (ltssSource == "request") ble.prefs.ltss = ltss
                val answer = runCatching { StatusPushes.answerSet(q["answer"]) }
                    .getOrElse { return@withContext respond(socket, 400, err(it.message ?: "bad answer list")) }
                link.respondToStatus = q["respond"]?.toBooleanStrictOrNull() ?: false
                link.answerOpcodes = answer
                val s = link.arm(ltss)
                if (s.armed) {
                    // Keep the registration decision ARM needs; reset only post-arm stage flags.
                    setup.resetAfterArm("arm")
                    setup.progress.record("rest", "arm", "armed startSeq=${s.startSeq} (LTSS from $ltssSource)")
                } else {
                    setup.progress.record("rest", "arm", "arm failed: ${s.error}")
                }
                JSONObject()
                    .put("armed", s.armed)
                    .put("ltssSource", ltssSource)
                    .put("commandPath", s.commandPath.name)
                    .put("sessionSalt", s.sessionSalt ?: JSONObject.NULL)
                    .put("startSeq", s.startSeq ?: JSONObject.NULL)
                    .put("error", s.error ?: JSONObject.NULL)
                    .put("snapshot", setupJson())
            }
            method == "POST" && path == "/pump/command-token" -> {
                val opcode = q["opcode"]?.toIntOrNull(16)
                    ?: return@withContext respond(socket, 400, err("opcode required (hex)"))
                // `value` is the documented parameter (the payload AFTER the therapy-number prefix);
                // `payload` is accepted as an alias for the same reason as on /pump/command - a
                // wrong name silently sent an empty payload for a week.
                val value = (q["value"] ?: q["payload"])?.let { parseHex(it) } ?: ByteArray(0)
                // Optional deliberate therapy number (e.g. a NACK's nack.nextTherapyNumber). Without it
                // the session's running number is used. Nothing is ever resent automatically.
                val therapyNumber = q["therapyNumber"]?.let { raw ->
                    raw.removePrefix("0x").toIntOrNull(16)?.takeIf { it in 0..0xFFFF }
                        ?: return@withContext respond(socket, 400, err("therapyNumber must be 4 hex digits"))
                }
                // 0x0D00 alarmReset is gated on status byte 90 inside sendTherapy (same rule as /pump/alarm-reset).
                therapyOutcomeJson(link.sendTherapy(opcode, value, therapyNumber = therapyNumber))
                    .put("valueSent", value.toHex())
            }
            method == "POST" && path == "/pump/alarm-reset" -> {
                // alarmReset 0x0D00 = therapy number only. Accepted only while pumpStatus byte 90
                // alarmResetSupported = 1; the pump then REBOOTS (alarm cleared, resetCount +1) and the
                // session re-arms on this link automatically (watch commandPath in GET /pump/state).
                therapyOutcomeJson(link.alarmReset())
                    .put(
                        "note",
                        "when accepted the pump reboots; expect commandPath AWAITING_REBOOT -> REBOOTED -> REARMING -> " +
                            "UNPROVEN_AFTER_REARM -> PROVEN (one re-arm), then re-check GET /pump/ready (basal is not " +
                            "resumed). A second alarm reset is refused until the restart is seen.",
                    )
            }
            method == "POST" && path == "/pump/stop-cannula-fill" -> {
                // stopCannulaFillBolus (0x8202), a Therapy command: payload is the therapy number only.
                // 0x8201 is stopExtendedBolus, 0x8202 stopCannulaFillBolus. Verified on the bench: answers 0x8282 and stops the fill (pump log 0x0060 = delivered, requested, id).
                link.commandWithToken(0x8202, ByteArray(0)).fold(
                    onSuccess = { f ->
                        JSONObject()
                            .put("ok", true)
                            .put("opcode", "0x%04x".format(0x8202))
                            .put("opcodeName", "stopCannulaFillBolus")
                            .put("responseOpcode", "0x%04x".format(f.opcode))
                            .put("seq", f.seq)
                            .put("packet", link.state.value.lastSentPacket)
                            .put("token", "0x%04x".format(link.currentToken()))
                            .put("payloadSent", link.state.value.lastPayloadSent ?: JSONObject.NULL)
                            .put("authOk", f.authOk)
                            .put("crcOk", f.crcOk)
                            .put("payload", f.payload.toHex())
                            .put("verifiedLive", true)
                            .put(
                                "note",
                                "the pump log record 0x0060 carries the delivered and requested volume. " +
                                    "If the fill continues, remove the pump battery - that always stops delivery.",
                            )
                    },
                    onFailure = { e -> err(e.message ?: "stop cannula fill failed") },
                )
            }
            method == "POST" && path == "/pump/command" -> {
                val opcode = q["opcode"]?.toIntOrNull(16)
                    ?: return@withContext respond(socket, 400, err("opcode required (hex)"))
                // Accept both `payload` (documented) and `value` (alias) so a wrong param name
                // cannot silently send an empty body again.
                val payload = (q["payload"] ?: q["value"])?.let { parseHex(it) } ?: ByteArray(0)
                if (opcode == 0x0D00) {
                    PumpReadiness.alarmResetRefusal(link.state.value)?.let {
                        return@withContext respond(socket, 409, err("alarmReset refused: $it"))
                    }
                }
                val r = link.command(opcode, payload)
                r.fold(
                    onSuccess = { f ->
                        JSONObject()
                            .put("ok", true)
                            .put("opcode", "0x%04x".format(f.opcode))
                            .put("seq", f.seq)
                            .put("packet", link.state.value.lastSentPacket)
                            .put("payloadSent", link.state.value.lastPayloadSent ?: payload.joinToString("") { b -> "%02X".format(b) })
                            .put("authOk", f.authOk)
                            .put("crcOk", f.crcOk)
                            .put("payload", f.payload.toHex())
                            .put("nack", if (f.opcode == 0xFF80) nackJson(f.payload) else JSONObject.NULL)
                    },
                    onFailure = { e -> err(e.message ?: "command failed") },
                )
            }
            method == "POST" && path == "/command" -> {
                // RETIRED. This route built `len/seq/opcode/payload/auth/CRC` but never sealed the
                // frame (it predates the solved channel crypto), so the pump ignores everything it
                // produces. Kept as an explanatory error rather than deleted, so callers that still
                // reference it get a reason instead of a bare 404.
                return@withContext respond(
                    socket,
                    410,
                    JSONObject()
                        .put("ok", false)
                        .put("deprecated", true)
                        .put("error", "/command is retired: it builds an UNSEALED frame (pre-crypto) and the pump ignores it")
                        .put(
                            "use",
                            JSONArray(
                                listOf(
                                    "POST /pump/command?opcode=&payload=  (sealed; requires an armed session)",
                                    "POST /pump/command-token?opcode=&value=  (sealed; therapy number prefixed)",
                                    "POST /pump/raw-wire?hex=&confirm=true  (fully pre-sealed wire bytes)",
                                ),
                            ),
                        ),
                )
            }
            else -> return@withContext respond(socket, 404, err("no route $method $path"))
        }
        respond(socket, 200, response)
    }

    /** Serial-number-shaped BLE device name if there is one, else the connected address. */
    private fun pumpSerial(): String? {
        val st = ble.status.value
        return st.name ?: st.address
    }

    private fun respond(socket: Socket, code: Int, json: JSONObject) {
        val payload = json.toString().toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 $code ${if (code == 200) "OK" else "Error"}\r\n" +
            "Content-Type: application/json\r\n" +
            "Content-Length: ${payload.size}\r\n" +
            "Connection: close\r\n\r\n"
        OutputStreamHelper(socket).use { it.write(head.toByteArray()); it.write(payload) }
    }

    private class OutputStreamHelper(socket: Socket) : AutoCloseable {
        val output: OutputStream = socket.getOutputStream()
        fun write(bytes: ByteArray) = output.write(bytes)
        override fun close() = output.flush()
    }

    // ---- Serialisers ---------------------------------------------------------------------------

    private fun routeIndex(): JSONObject = JSONObject()
        .put("service", "twiistoff-rest")
        .put("note", "Debug-build-only loopback bridge. Full request/response reference: docs/using/rest-api.md")
        .put("routes", JSONArray(
            listOf(
                // link / scan / bond / setup
                "GET /", "GET /status", "GET /devices", "GET /setup[?blob=]",
                // phone: permissions and the data folder
                "GET /permissions", "POST /permissions/test-notification",
                "GET /files", "GET /files/get?path=&tailBytes=", "POST /files/copy",
                "POST /setup/scan", "POST /setup/connect?address=", "POST /setup/bond?pin=",
                "POST /setup/reconnect[?wait=true|cancel=true]", "POST /setup/auto-reconnect?enabled=",
                "POST /setup/forget-pump",
                "POST /setup/registration?detect=true", "POST /setup/registration?ack=true&registered=",
                "POST /setup/arm[?ltss=]", "POST /setup/blob?blob=&confirm=", "POST /setup/blob?clear=true",
                "POST /setup/write-blob?confirm=true", "POST /setup/selfcheck",
                "POST /setup/fill?units=", "POST /setup/prime", "POST /setup/stop-prime",
                "POST /setup/prime-complete",
                "POST /setup/configure", "POST /setup/verify", "POST /setup/new-cassette",
                "POST /setup/basal[?rate=&setPattern=]", "POST /setup/cannula-fill?units=",
                "POST /setup/stop-cannula-fill",
                "POST /scan/start", "POST /scan/stop",
                "POST /connect?address=", "POST /connect-pump", "POST /disconnect", "POST /reconnect",
                "POST /mtu?value=",
                "GET /gatt", "GET /read?key=", "POST /write?key=&resp=",
                "POST /subscribe?key=", "POST /unsubscribe?key=", "POST /subscribe-all",
                "GET /notifications?limit=", "GET /pump/observed?limit=&pushes=", "POST /pump/observed/clear",
                "GET /bond", "POST /pin?value=", "POST /bond/start?address=", "POST /bond/forget?address=",
                // therapy settings, conditions, recovery
                "GET /settings", "GET /settings/export", "POST /settings/import  (body = export JSON)",
                "POST /settings/preset?name=defaults|bench-replay", "POST /settings/set  (body = JSON fields)",
                "POST /settings/write?setting=|all=true", "POST /settings/write-limits", "POST /settings/configure", "POST /settings/verify",
                "GET /pump/conditions", "GET /recovery[?kind=]", "POST /recovery/begin?kind=",
                "POST /recovery/choice?sameCassette=&lineFixed=",
                "POST /pump/stop-basal", "POST /pump/resume-basal", "POST /pump/silence",
                "POST /pump/battery-change", "POST /pump/cassette-change", "POST /pump/cassette-volume?units=",
                "POST /pump/clear-alert?mask=", "POST /pump/clear-notice?mask=", "POST /pump/rearm",
                "POST /pump/calculator-bolus?units=&bg=&carbs=",
                // pump protocol
                "GET /pump/state", "GET /pump/ready", "GET /pump/activity", "POST /pump/arm[?respond=]  (empty body = stored LTSS)",
                "POST /pump/command?opcode=&payload=",
                "POST /pump/command-token?opcode=&value=[&therapyNumber=]",
                "POST /pump/alarm-reset",
                "POST /pump/stop-cannula-fill",
                "POST /pump/temp-basal?rate=&duration=",
                "POST /pump/temp-basal/stop",
                "POST /pump/time[?epochSeconds=]",
                "POST /pump/replacement?blob=&confirm=",
                "POST /pump/registration-handshake?confirm=&pauseMs=",
                "GET /pump/replacement/readback[?expectedSha256=&gatt=true]",
                "POST /pump/raw-wire?hex=&confirm=&resp=",
                "GET /pump/events?start=&count=", "GET /pump/history?limit=",
                // retired
                "POST /command  [410 Gone - unsealed pre-crypto frame]",
            ),
        ))

    /** Bond state of the connected device (or the first bonded one) + the stored PIN prefs. */
    private fun bondJson(): JSONObject {
        val address = ble.status.value.address
        val state = address?.let { ble.bond.bondStateOf(it) }
        val pending = ble.bond.request.value
        return JSONObject()
            .put("address", address)
            .put("bondState", state)
            .put("bondConfirmed", ble.bond.bondConfirmed())
            .put("hasStoredPin", ble.prefs.lastPin.isNotEmpty())
            .put("inAppPasskey", ble.prefs.inAppPasskey)
            .put("pendingPasskeyRequest", pending != null)
            .put("bondedDevices", JSONArray(ble.bond.bondedDevicesSummary()))
    }

    private fun statusJson(): JSONObject {
        val st = ble.status.value
        return JSONObject()
            .put("state", st.state.name)
            .put("address", st.address)
            .put("name", st.name)
            .put("mtu", st.mtu)
            .put("error", st.lastError)
            .put("subscribed", JSONArray(ble.subscribed.value.toList()))
            .put("reconnect", reconnectJson())
            .put("firmwareWarning", link.state.value.firmwareWarning ?: JSONObject.NULL)
            .put("permissionsMissing", system?.let { s ->
                JSONArray(com.infusionset.twiistoff.system.AppPermissions.missing(s.permissions()).map { it.id.name })
            } ?: JSONObject.NULL)
    }

    /** The last [count] bytes of [file] (the whole file when it is shorter). */
    private fun readTail(file: java.io.File, count: Long): ByteArray =
        java.io.RandomAccessFile(file, "r").use { raf ->
            val n = minOf(count, raf.length(), MAX_FILE_BYTES).toInt()
            raf.seek(raf.length() - n)
            ByteArray(n).also { raf.readFully(it) }
        }

    private fun respondPlain(socket: Socket, code: Int, payload: ByteArray) {
        val head = "HTTP/1.1 $code ${if (code == 200) "OK" else "Error"}\r\n" +
            "Content-Type: text/plain; charset=utf-8\r\n" +
            "Content-Length: ${payload.size}\r\n" +
            "Connection: close\r\n\r\n"
        OutputStreamHelper(socket).use { it.write(head.toByteArray()); it.write(payload) }
    }

    /**
     * The automatic reconnect: setting, remembered pump, and where the current or last run is. The
     * remembered pump's key is never returned, only whether one is stored.
     */
    /**
     * A manual scan / connect / bond takes over the link: stop a running automatic reconnect (or its
     * pending retry) so the two do not fight over the pump. The setting itself is unchanged.
     */
    private fun stopAutoForManual() {
        auto?.cancel("stopped: a manual scan, connect or bond took over")
    }

    private fun reconnectJson(): JSONObject {
        val st = auto?.state?.value ?: AutoReconnect.State()
        val remembered = setup.rememberedPump()
        val stages = JSONArray()
        AutoReconnect.Stage.entries.forEach { s ->
            stages.put(
                JSONObject().put("id", s.name).put("title", s.title).put(
                    "state",
                    when {
                        s in st.stagesDone -> "DONE"
                        s == st.stage -> "NOW"
                        else -> "PENDING"
                    },
                ),
            )
        }
        return JSONObject()
            .put("enabled", ble.prefs.autoReconnect)
            .put("offReason", ble.prefs.autoReconnectOffReason.takeIf { it.isNotBlank() } ?: JSONObject.NULL)
            .put("rememberedPump", remembered?.let { JSONObject().put("address", it.first).put("name", it.second ?: JSONObject.NULL) } ?: JSONObject.NULL)
            .put("phase", st.phase.name)
            .put("phaseLabel", st.phase.label)
            .put("running", st.running)
            .put("trigger", st.trigger ?: JSONObject.NULL)
            .put("attempt", st.attempt)
            .put("maxAttempts", st.maxAttempts)
            .put("stage", st.stage?.name ?: JSONObject.NULL)
            .put("stages", stages)
            .put("detail", st.detail)
            .put("lastError", st.lastError ?: JSONObject.NULL)
            .put("nextAttemptInMs", st.nextAttemptAtMs?.let { maxOf(0L, it - System.currentTimeMillis()) } ?: JSONObject.NULL)
            .put("verdict", st.verdict ?: JSONObject.NULL)
            .put("needsSetUp", st.needsSetUp)
    }

    /**
     * Read-only pairing checklist and next action, derived by the same pure state machine as the
     * app's Setup tab ([PairingFlow]). `blob` is optional: when present it is only *reviewed*
     * (size/SHA-256/expiry) — this route never writes anything.
     *
     * The LTSS value itself is never returned, only whether one is stored/valid. A pump has to be
     * registered with its official app to get an LTSS; see `docs/using/pairing-and-setup.md`.
     */
    private fun setupJson(blobHex: String? = null): JSONObject {
        val input = setup.input()
        val plan = PairingFlow.plan(input)
        val session = link.state.value
        val st = ble.status.value
        val bondState = st.address?.let { ble.bond.bondStateOf(it) }
        val stages = JSONArray()
        plan.steps.forEach { s ->
            stages.put(
                JSONObject()
                    .put("id", s.id.name)
                    .put("title", s.title)
                    .put("state", s.state.name)
                    .put("detail", s.detail)
                    .put("optional", s.optional),
            )
        }
        // Every drivable action and its gate: the single source of ordering truth for scripts too.
        val actions = JSONObject()
        setup.allGates().forEach { (action, g) ->
            actions.put(
                action.name,
                JSONObject()
                    .put("stage", g.stage.name)
                    .put("allowed", g.allowed)
                    .put("alreadyDone", g.alreadyDone)
                    .put("reason", g.reason),
            )
        }
        var blobValid = false
        var blobError: String? = null
        var blobJson: JSONObject? = null
        val storedBlobHex = ble.prefs.replacementBlobHex
        // Review the blob passed in the request, else the one persisted in the app (metadata only —
        // the blob itself is never returned by this route).
        val reviewHex = if (!blobHex.isNullOrBlank()) blobHex else storedBlobHex
        if (reviewHex.isNotBlank()) {
            val p = ReplacementData.preview(reviewHex)
            blobValid = p.valid
            blobError = p.error
            blobJson = JSONObject()
                .put("source", if (!blobHex.isNullOrBlank()) "request" else "stored")
                .put("valid", p.valid)
                .put("size", p.size)
                .put("sha256", p.sha256)
                .put("chunks", JSONArray(p.chunkSizes))
                .put("signatureBytes", p.signatureBytes)
                .put("derSignatureOk", p.derSignatureOk)
                .put("expirationUtc", p.expirationUtc ?: JSONObject.NULL)
                .put("error", p.error ?: JSONObject.NULL)
        }
        val provision = PairingFlow.provisionPlan(blobValid, blobError, input.bonded, input.armed)
        val provisionJson = JSONObject()
            .put("readiness", provision.readiness.name)
            .put("title", provision.title)
            .put("detail", provision.detail)
            .put("canWriteNow", provision.canWriteNow)
            .put("steps", JSONArray(provision.steps))
        blobJson?.let { provisionJson.put("blob", it) }
        val progress = setup.progress.state.value
        val (done, total) = plan.progress()
        val pump = JSONObject()
            .put("pumpState", session.pumpState ?: JSONObject.NULL)
            .put("pumpStateHex", session.pumpState?.let { "0x%04X".format(it) } ?: JSONObject.NULL)
            .put("selfTestPercent", session.selfTestPercent ?: JSONObject.NULL)
            .put("primingStatus", session.primingStatus ?: JSONObject.NULL)
            .put("primeVolumeUe2", session.primeVolumeUe2 ?: JSONObject.NULL)
            .put(
                "primingName",
                session.primingStatus?.let {
                    com.infusionset.twiistoff.protocol.ProtocolStatus.PRIMING_STATUS.getOrElse(it) { "status $it" }
                } ?: JSONObject.NULL,
            )
            .put("basalRateUe2", session.basalRateUe2 ?: JSONObject.NULL)
            .put("cassetteVolumeUe2", session.cassetteVolumeUe2 ?: JSONObject.NULL)
            .put("battery", session.batteryPercent ?: JSONObject.NULL)
            .put("latestTherapyEvent", session.latestTherapyEvent ?: JSONObject.NULL)
            .put("armed", session.armed)
            .put("sessionSaltPresent", session.sessionSalt != null)
            .put("pumpStatusSeen", input.pumpStatusSeen)
        val devices = JSONArray()
        ble.devices.value.values.sortedByDescending { it.rssi }.forEach { d ->
            devices.put(
                JSONObject()
                    .put("address", d.address)
                    .put("name", d.name ?: JSONObject.NULL)
                    .put("rssi", d.rssi)
                    .put("isPumpCandidate", d.isPumpCandidate),
            )
        }
        return JSONObject()
            .put("connected", input.connected)
            .put("address", st.address ?: JSONObject.NULL)
            .put("name", st.name ?: JSONObject.NULL)
            .put("bondState", bondState ?: JSONObject.NULL)
            .put("bonded", input.bonded)
            .put("bonding", input.bonding)
            .put("mtu", st.mtu ?: JSONObject.NULL)
            .put("armed", input.armed)
            .put("pumpStatusSeen", input.pumpStatusSeen)
            .put("ltssStored", input.ltssStored)
            .put("ltssValid", input.ltssValid)
            .put("blobStored", storedBlobHex.isNotBlank())
            .put("wizardStep", plan.wizardStep())
            .put("wizardStepCount", PairingFlow.WIZARD_STEP_COUNT)
            .put(
                "registration",
                JSONObject()
                    .put("detectedState", progress.registrationState.name)
                    .put("acknowledged", progress.registrationAcknowledged),
            )
            .put("therapyVerifyMismatch", progress.therapyVerifyMismatch)
            .put("stage", plan.currentStage.name)
            .put("stageIndex", PairingFlow.STAGE_ORDER.indexOf(plan.currentStage))
            .put("stageCount", PairingFlow.STAGE_ORDER.size)
            .put("progress", "$done/$total")
            .put("complete", plan.complete)
            .put("blockedReason", plan.next?.takeIf { it.state == PairingFlow.StepState.BLOCKED }?.detail ?: JSONObject.NULL)
            .put("nextAction", plan.nextAction)
            .put("stages", stages)
            .put("actions", actions)
            .put("autoReconnectEnabled", ble.prefs.autoReconnect)
            .put("reconnect", reconnectJson())
            .put("pump", pump)
            .put(
                "bond",
                JSONObject()
                    .put("pendingPasskeyRequest", ble.bond.request.value != null)
                    .put("inAppPasskey", ble.prefs.inAppPasskey)
                    .put("hasStoredPin", ble.prefs.lastPin.isNotEmpty()),
            )
            .put("devices", devices)
            .put(
                "driver",
                JSONObject()
                    .put("lastAction", progress.lastAction ?: JSONObject.NULL)
                    .put("lastSource", progress.lastSource ?: JSONObject.NULL)
                    .put("lastResult", progress.lastResult ?: JSONObject.NULL)
                    .put("lastAtMs", progress.lastAtMs.takeIf { it > 0 } ?: JSONObject.NULL),
            )
            .put(
                "import",
                JSONObject()
                    .put("blob", "POST /setup/blob?blob=<608-610-byte hex>&confirm=true")
                    .put("ltss", "POST /setup/arm  (body or ?ltss= = LTSS hex, 16 or 32 bytes)")
                    .put(
                        "note",
                        "The blob and the LTSS come from registering the pump with the official app, " +
                            "outside TwiistOff. Fill them " +
                            "via these endpoints or the Setup screen fields; never commit them to the " +
                            "repo. No route returns either value.",
                    ),
            )
            .put("provisioning", provisionJson)
            .put(
                "note",
                "snapshot only: this GET never writes. Use the POST /setup/* stage actions, which return " +
                    "this same snapshot after each step; ordering is enforced by the state machine " +
                    "(409 with a \"blocked at <STAGE>\" error).",
            )
    }

    /** The app's stored settings: each setting's value in words and on the wire, and which are unwritten. */
    private fun settingsJson(): JSONObject {
        val store = setup.settingsStore()
        val s = store.current()
        val unwritten = store.unwritten.value
        val arr = JSONArray()
        com.infusionset.twiistoff.pump.PumpSettings.Setting.entries.forEach { st ->
            arr.put(
                JSONObject()
                    .put("name", st.name)
                    .put("opcode", "0x%04X".format(st.opcode))
                    .put("title", st.title)
                    .put("value", s.describe(st))
                    .put("wire", s.encode(st).toHex())
                    .put("length", st.valueLength)
                    .put("inVerifyRecord", st.inVerifyRecord)
                    .put("editable", st.editable)
                    .put("provenByVerify", st.provenByVerify)
                    .put("pumpHolds", store.pumpHolds(st) ?: JSONObject.NULL)
                    .put("unwritten", st in unwritten),
            )
        }
        val p = setup.progress.state.value
        return JSONObject()
            .put("settings", arr)
            .put("problems", JSONArray(s.problems()))
            .put("verifyRecord", s.verifyRecord().toHex())
            .put("lastVerifyMatch", p.lastVerifyMatch ?: JSONObject.NULL)
            .put("configurationState", link.state.value.configurationState?.let { "0x%04X".format(it) } ?: JSONObject.NULL)
            .put("lastWrites", JSONArray(p.configureReport.map { r ->
                JSONObject().put("setting", r.setting.name).put("accepted", r.accepted).put("skipped", r.skipped)
                    .put("outcome", r.outcome).put("valueSent", r.valueHex)
            }))
            .put("export", JSONObject(s.toJson()))
    }

    /** Run a settings batch (configure / write / set) and answer with what landed. */
    private suspend fun runBatch(socket: Socket, action: String, block: suspend () -> Result<SetupRunner.WriteBatch>) {
        val r = runCatching { block() }.getOrElse { Result.failure(it) }
        val body = JSONObject().put("action", action)
        r.fold(
            onSuccess = { b ->
                body.put("ok", b.allAccepted && b.verifyMatch != false)
                    .put("result", b.summary)
                    .put("writes", JSONArray(b.results.map { w ->
                        JSONObject().put("setting", w.setting.name).put("opcode", "0x%04X".format(w.setting.opcode))
                            .put("accepted", w.accepted).put("skipped", w.skipped).put("outcome", w.outcome).put("valueSent", w.valueHex)
                    }))
                    .put("verifyMatch", b.verifyMatch ?: JSONObject.NULL)
                    .put("configurationState", b.configurationState?.let { "0x%04X".format(it) } ?: JSONObject.NULL)
            },
            onFailure = { body.put("ok", false).put("error", it.message ?: "failed") },
        )
        respond(socket, if (r.isFailure) 409 else 200, body)
    }

    /** Active pump conditions and, per command kind, whether it is allowed and why not. */
    private fun conditionsJson(): JSONObject {
        val c = setup.conditions()
        val allows = JSONObject()
        com.infusionset.twiistoff.pump.PumpConditions.CommandClass.entries.forEach { cmd ->
            allows.put(cmd.name, c.refusal(cmd) ?: "allowed")
        }
        return JSONObject()
            .put("conditions", JSONArray(c.active.map { a ->
                JSONObject().put("condition", a.condition.name).put("severity", a.severity.name)
                    .put("text", a.text).put("action", a.action).put("recovery", a.recovery?.name ?: JSONObject.NULL)
            }))
            .put("commands", allows)
            .put("suggestedWizard", com.infusionset.twiistoff.pump.RecoveryWizards.suggest(c)?.name ?: JSONObject.NULL)
    }

    /** One recovery wizard's plan (null kind = none suggested: list the wizards). */
    private fun recoveryJson(kind: com.infusionset.twiistoff.pump.RecoveryWizards.Kind?): JSONObject {
        val out = JSONObject().put("wizards", JSONArray(com.infusionset.twiistoff.pump.RecoveryWizards.Kind.entries.map { it.name }))
        if (kind == null) return out.put("kind", JSONObject.NULL).put("note", "no wizard suggested by the current conditions; pass kind=")
        val p = setup.progress.state.value
        val steps = com.infusionset.twiistoff.pump.RecoveryWizards.plan(
            kind,
            com.infusionset.twiistoff.pump.RecoveryWizards.Input(
                connected = ble.status.value.state == LinkState.CONNECTED,
                bonded = ble.status.value.address?.let { ble.bond.bondStateOf(it) } == android.bluetooth.BluetoothDevice.BOND_BONDED,
                ltssStored = PairingFlow.ltssHexValid(ble.prefs.ltss),
                state = link.state.value,
                choices = p.recovery,
                verifyMatch = p.lastVerifyMatch,
                maxBasalUe2 = setup.settingsStore().current().maxBasalUe2,
                maxBolusUe2 = setup.settingsStore().current().maxBolusUe2,
                limitsHeld = setup.settingsStore().pumpHolds(com.infusionset.twiistoff.pump.PumpSettings.Setting.DELIVERY_LIMITS),
            ),
        )
        val current = com.infusionset.twiistoff.pump.RecoveryWizards.current(steps)
        return out.put("kind", kind.name).put("title", kind.title)
            .put("current", current?.title ?: JSONObject.NULL)
            .put("steps", JSONArray(steps.map { s ->
                JSONObject().put("title", s.title).put("state", s.state.name).put("text", s.text)
                    .put("actions", JSONArray(s.actions.map { it.name }))
            }))
            .put("choices", JSONObject()
                .put("sameCassette", p.recovery.sameCassette ?: JSONObject.NULL)
                .put("lineFixed", p.recovery.lineFixed ?: JSONObject.NULL)
                .put("changeCommandSent", p.recovery.changeCommandSent)
                .put("alarmResetSent", p.recovery.alarmResetSent))
    }

    private fun respondText(socket: Socket, code: Int, text: String) {
        val payload = text.toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 $code ${if (code == 200) "OK" else "Error"}\r\n" +
            "Content-Type: application/json\r\n" +
            "Content-Length: ${payload.size}\r\n" +
            "Connection: close\r\n\r\n"
        OutputStreamHelper(socket).use { it.write(head.toByteArray()); it.write(payload) }
    }

    /** Run one stage action, then answer with the new snapshot (scriptable chaining). */
    private suspend fun runSetupAction(socket: Socket, action: String, block: suspend () -> Result<String>) {
        val result = runCatching { block() }.getOrElse { Result.failure(it) }
        val body = JSONObject().put("ok", result.isSuccess).put("action", action)
        result.fold(
            onSuccess = { body.put("result", it) },
            onFailure = { body.put("error", it.message ?: "failed") },
        )
        body.put("snapshot", setupJson())
        val message = result.exceptionOrNull()?.message.orEmpty()
        val code = when {
            result.isFailure && message.startsWith("blocked") -> 409
            else -> 200
        }
        respond(socket, code, body)
    }

    /** Parse `?units=` (U, decimal) or `?volumeUe2=` (hundredths); null on malformed input. */
    /**
     * The temp-basal block observed in the pump's next `pumpStatus` broadcast, or null when no fresh
     * broadcast arrived. `active`/`absoluteOverride` are computed from the same fields the Home card
     * uses, so a REST client and the UI cannot disagree about whether a temp basal is running.
     */
    private fun tempBasalStatusJson(s: TempBasalStatus?): Any {
        if (s == null) return JSONObject.NULL
        return JSONObject()
            .put("active", s.active)
            .put("absoluteOverride", s.absoluteOverride)
            .put("basalRateUe2", s.basalRateUe2)
            .put("basalRateUPerHour", s.basalRateUe2 / 100.0)
            .put("durationRequestedMin", s.requestedMinutes)
            .put("durationRemainingMin", s.remainingMinutes)
            .put("modifierPercent", s.modifierPercent)
            .put("netBasalRatePercent", s.netBasalRatePercent)
            .put("netBasalRateUe2PerHour", s.netBasalRateUe2PerHour)
            .put("netBasalRateUPerHour", s.netBasalRateUe2PerHour / 100.0)
    }

    private fun parseUnits(q: Map<String, String>, defaultUe2: Int): Int? {
        q["volumeUe2"]?.let { return it.toIntOrNull() }
        q["units"]?.let { text ->
            val units = text.toDoubleOrNull() ?: return null
            return Math.round(units * 100).toInt()
        }
        return defaultUe2
    }

    private fun devicesJson(): JSONObject {
        val arr = JSONArray()
        ble.devices.value.values.sortedByDescending { it.rssi }.forEach { d ->
            arr.put(
                JSONObject()
                    .put("address", d.address)
                    .put("name", d.name)
                    .put("rssi", d.rssi)
                    .put("isPumpCandidate", d.isPumpCandidate)
                    .put("mfg", d.twiistMfgData?.toHex()),
            )
        }
        return JSONObject().put("devices", arr)
    }

    private fun gattJson(): JSONObject {
        val services = JSONArray()
        ble.gatt.value.forEach { s ->
            val chars = JSONArray()
            s.characteristics.forEach { c ->
                chars.put(
                    JSONObject()
                        .put("key", c.key)
                        .put("uuid", c.uuid.toString())
                        .put("name", c.name)
                        .put("canRead", c.canRead)
                        .put("canWrite", c.canWrite)
                        .put("canWriteNoResponse", c.canWriteNoResponse)
                        .put("canNotify", c.canNotify)
                        .put("canIndicate", c.canIndicate),
                )
            }
            services.put(
                JSONObject()
                    .put("service", s.uuid.toString())
                    .put("name", s.name)
                    .put("characteristics", chars),
            )
        }
        return JSONObject().put("services", services)
    }

    /**
     * Observe-first instrumentation (docs/driver/state-model.md): per-characteristic and
     * per-opcode counters with arrival intervals, the labelled event ring (responses, NACKs,
     * unsolicited / mismatched frames, undecryptable frames, raw traffic on non-command
     * characteristics, status transitions, session markers), the latest status pushes, and the
     * decoded loopStatus / cgmStatus. Read-only: sends nothing to the pump.
     */
    private fun observedJson(limit: Int, pushes: Int): JSONObject {
        val snap = link.observer.snapshot.value
        val s = link.state.value
        fun stats(st: com.infusionset.twiistoff.pump.observe.PumpObserver.Stats) = JSONObject()
            .put("count", st.count)
            .put("firstMs", st.firstMs ?: JSONObject.NULL)
            .put("lastMs", st.lastMs ?: JSONObject.NULL)
            .put("minIntervalMs", st.minIntervalMs ?: JSONObject.NULL)
            .put("meanIntervalMs", st.meanIntervalMs ?: JSONObject.NULL)
            .put("maxIntervalMs", st.maxIntervalMs ?: JSONObject.NULL)
            .put("lastLength", st.lastLength ?: JSONObject.NULL)
            .put("lastHex", st.lastHex ?: JSONObject.NULL)
        fun obs(o: com.infusionset.twiistoff.pump.observe.PumpObserver.Observation) = JSONObject()
            .put("timeMs", o.timeMs)
            .put("channel", o.channel)
            .put("kind", o.kind.name)
            .put("opcode", o.opcode?.let { "0x%04X".format(it) } ?: JSONObject.NULL)
            .put("opcodeName", o.opcodeName ?: JSONObject.NULL)
            .put("seq", o.seq ?: JSONObject.NULL)
            .put("packet", o.packet ?: JSONObject.NULL)
            .put("payloadHex", o.payloadHex ?: JSONObject.NULL)
            .put("rawHex", o.rawHex ?: JSONObject.NULL)
            .put("note", o.note ?: JSONObject.NULL)
        val channels = JSONObject()
        snap.channels.forEach { (k, v) -> channels.put(k, stats(v)) }
        val opcodes = JSONObject()
        snap.opcodes.forEach { (k, v) ->
            opcodes.put("0x%04X".format(k), stats(v).put("name", ProtocolStatus.opcodeName(k)))
        }
        val kinds = JSONObject()
        snap.kindCounts.forEach { (k, v) -> kinds.put(k.name, v) }
        val loop = s.loopStatus?.let { l ->
            JSONObject()
                .put("atMs", s.loopStatusAtMs ?: JSONObject.NULL)
                .put("length", l.length)
                .put("expectedLength", l.expectedLength)
                .put("ringColor", l.ringColor ?: JSONObject.NULL)
                .put("ringGrayReason", l.ringGrayReason ?: JSONObject.NULL)
                .put("calculationStage", l.calculationStage ?: JSONObject.NULL)
                .put("loopError", l.loopError ?: JSONObject.NULL)
                .put("lastLoopCompletePumpSeconds", l.lastLoopCompletePumpSeconds ?: JSONObject.NULL)
                .put("notificationAudioBits", l.notificationAudioBits ?: JSONObject.NULL)
                .put("middleHex", l.middleHex ?: JSONObject.NULL)
                .put("ringColorName", l.ringColorName ?: JSONObject.NULL)
                .put("grayReasonName", l.grayReasonName ?: JSONObject.NULL)
                .put("calculationStageName", l.calculationStageName ?: JSONObject.NULL)
                .put("noticeBits", l.noticeBits ?: JSONObject.NULL)
                .put("alertBits", l.alertBits ?: JSONObject.NULL)
                .put("urgentAlertBits", l.urgentAlertBits ?: JSONObject.NULL)
                .put("workoutPresetActive", l.workoutPresetActive ?: JSONObject.NULL)
                .put("preMealActive", l.preMealActive ?: JSONObject.NULL)
                .put("targetOverrideMinutes", l.targetOverrideMinutes ?: JSONObject.NULL)
                .put("payloadHex", l.payloadHex)
                .put("provisional", true)
        } ?: JSONObject.NULL
        val cgm = s.cgmStatus?.let { c ->
            JSONObject()
                .put("atMs", s.cgmStatusAtMs ?: JSONObject.NULL)
                .put("length", c.length)
                .put("expectedLength", c.expectedLength)
                .put("matchesNoCgmIdlePattern", c.matchesNoCgmIdlePattern)
                .put("payloadHex", c.payloadHex)
        } ?: JSONObject.NULL
        return JSONObject()
            .put("channels", channels)
            .put("opcodes", opcodes)
            .put("kindCounts", kinds)
            .put("configurationState", s.configurationState?.let { "0x%08X".format(it) } ?: JSONObject.NULL)
            .put("pumpState", s.pumpState?.let { ProtocolStatus.describePumpState(it) } ?: JSONObject.NULL)
            .put("loopStatus", loop)
            .put("cgmStatus", cgm)
            .put("events", JSONArray(snap.events.takeLast(limit.coerceIn(1, 300)).map(::obs)))
            .put("pushes", JSONArray(snap.pushes.takeLast(pushes.coerceIn(0, 60)).map(::obs)))
    }

    private fun notificationsJson(limit: Int): JSONObject {
        val arr = JSONArray()
        synchronized(notificationRing) {
            notificationRing.toList().takeLast(limit.coerceIn(1, maxRing)).forEach { n ->
                arr.put(
                    JSONObject()
                        .put("key", n.characteristicKey)
                        .put("uuid", n.characteristicUuid.toString())
                        .put("hex", n.value.toHex())
                        .put("decoded", n.decoded.toString())
                        .put("timeMs", n.timeMs),
                )
            }
        }
        return JSONObject().put("notifications", arr)
    }

    // ---- Helpers ------------------------------------------------------------------------------

    private fun ok(): JSONObject = JSONObject().put("ok", true)

    /** Active alarms, then alerts, then notices. */
    private fun pumpMessages(alarmBits: Int?, alarmCode: Int?, alertBits: Int?, noticeBits: Int?): List<PumpMessages.Active> =
        PumpMessages.alarms(alarmBits, alarmCode) + PumpMessages.alerts(alertBits) + PumpMessages.notices(noticeBits)

    /** `[{"type":"alarm","bit":6,"id":"106-9411","key":"pump_alarm_baseDetached","title":…,"message":…}]`. */
    private fun pumpMessagesJson(alarmBits: Int?, alarmCode: Int?, alertBits: Int?, noticeBits: Int?): JSONArray =
        JSONArray(pumpMessages(alarmBits, alarmCode, alertBits, noticeBits).map { a ->
            JSONObject()
                .put("type", a.family.key)
                .put("bit", a.bit)
                .put("id", a.label.substringBefore(' '))
                .put("key", a.entry?.key ?: JSONObject.NULL)
                .put("title", a.entry?.title ?: a.label.substringAfter(' '))
                .put("message", a.entry?.message ?: JSONObject.NULL)
        })

    private fun err(message: String): JSONObject = JSONObject().put("ok", false).put("error", message)

    /** Decoded 0xFF80 NACK: code, meaning, app case name, and the pump's next therapy number (bytes 4-5). */
    private fun nackJson(payload: ByteArray): JSONObject {
        val code = ProtocolStatus.nackCode(payload)
        return JSONObject()
            .put("code", code?.let { "0x%04X".format(it) } ?: JSONObject.NULL)
            .put("name", code?.let { ProtocolStatus.nackName(it) } ?: JSONObject.NULL)
            .put("meaning", code?.let { ProtocolStatus.NACK_CODES_BY_RAW[it] ?: "unknown" } ?: JSONObject.NULL)
            .put("nextTherapyNumber", ProtocolStatus.nackNextTherapyNumber(payload)?.let { "0x%04X".format(it) } ?: JSONObject.NULL)
            .put("description", ProtocolStatus.describeNack(payload))
    }

    /**
     * JSON for one therapy command. `outcome` is ACCEPTED / NACKED / OUTCOME_UNKNOWN / NOT_SENT; `ok` is
     * true only for ACCEPTED. Nothing is ever resent automatically.
     */
    private fun therapyOutcomeJson(o: TherapyOutcome): JSONObject {
        val st = link.state.value
        val j = JSONObject()
            .put("opcodeSent", "0x%04X".format(o.opcode))
            .put("opcodeName", ProtocolStatus.opcodeName(o.opcode))
            .put("therapyNumberSent", o.therapyNumberSent?.let { "0x%04X".format(it) } ?: JSONObject.NULL)
            .put("resent", false)
        when (o) {
            is TherapyOutcome.Accepted -> j.put("ok", true).put("outcome", "ACCEPTED").put("late", o.late)
                .put("opcode", "0x%04x".format(o.frame.opcode)).put("seq", o.frame.seq)
                .put("authOk", o.frame.authOk).put("crcOk", o.frame.crcOk).put("payload", o.frame.payload.toHex())
            is TherapyOutcome.Nacked -> j.put("ok", false).put("outcome", "NACKED").put("late", o.late)
                .put("opcode", "0x%04x".format(o.frame.opcode)).put("seq", o.frame.seq)
                .put("payload", o.frame.payload.toHex())
                .put("nack", nackJson(o.frame.payload))
                .put("error", o.description)
            is TherapyOutcome.OutcomeUnknown -> j.put("ok", false).put("outcome", "OUTCOME_UNKNOWN")
                .put("error", o.summary)
                .put("freshStatusSeen", o.freshStatusSeen)
                .put("therapyNumberAdvanced", o.therapyNumberAdvanced ?: JSONObject.NULL)
                .put("pumpLogAdvanced", o.pumpLogAdvanced ?: JSONObject.NULL)
                .put("bolusIdChanged", o.bolusIdChanged ?: JSONObject.NULL)
            is TherapyOutcome.Failed -> j.put("ok", false).put("outcome", "NOT_SENT").put("error", o.reason)
        }
        return j
            .put("packet", st.lastSentPacket)
            .put("payloadSent", st.lastPayloadSent ?: JSONObject.NULL)
            .put("token", "0x%04x".format(link.currentToken()))
            .put("commandPath", st.commandPath.name)
    }

    private fun parseQuery(raw: String): Map<String, String> {
        if (raw.isBlank()) return emptyMap()
        return raw.split("&").mapNotNull { pair ->
            val (k, v) = pair.split("=", limit = 2).let { it[0] to (it.getOrNull(1) ?: "") }
            if (k.isBlank()) null else URLDecoder.decode(k, "UTF-8") to URLDecoder.decode(v, "UTF-8")
        }.toMap()
    }

    /** Accepts a composite key, a full UUID, or an 8-hex short id. */
    private fun resolveKey(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val all = ble.gatt.value.flatMap { it.characteristics }
        if (all.any { it.key == raw }) return raw
        val want = expandUuid(raw) ?: return null
        val matches = all.filter { it.uuid.toString().equals(want, ignoreCase = true) }
        return when (matches.size) {
            1 -> matches[0].key
            else -> matches.firstOrNull()?.key
        }
    }

    private fun expandUuid(raw: String): String? {
        val s = raw.trim()
        if (s.length >= 32) return s
        if (s.length == 8 && s.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) {
            // Twiist characteristics share the service suffix: e5332XXX-977c-11e5-a837-0800200c9a66
            return "${s.lowercase()}-977c-11e5-a837-0800200c9a66"
        }
        return null
    }

    private fun parseHex(text: String): ByteArray? {
        val cleaned = text.replace(Regex("[\\s,:_-]"), "")
        if (cleaned.isEmpty()) return ByteArray(0)
        if (cleaned.length % 2 != 0) return null
        return runCatching {
            ByteArray(cleaned.length / 2) { i ->
                cleaned.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
        }.getOrNull()
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02X".format(it) }

    /** `GET /pump/activity`: what the activity line and the failure alert show. */
    private fun activityJson(): JSONObject {
        val a = link.activity.snapshot()
        fun entry(e: com.infusionset.twiistoff.pump.CommandActivity.Entry) = JSONObject()
            .put("id", e.id)
            .put("name", e.name)
            .put("opcode", e.opcode?.let { "0x%04X".format(it) } ?: JSONObject.NULL)
            .put("result", e.result.name)
            .put("detail", e.detail)
            .put("text", e.text)
            .put("startedAtMs", e.startedAtMs)
            .put("finishedAtMs", e.finishedAtMs ?: JSONObject.NULL)
        return JSONObject()
            .put("line", link.activity.line())
            .put("running", JSONArray(a.running.map { entry(it) }))
            .put("last", a.last?.let { entry(it) } ?: JSONObject.NULL)
            .put("recent", JSONArray(a.recent.map { entry(it) }))
            .put("alert", a.alert?.let { al ->
                JSONObject()
                    .put("id", al.id)
                    .put("kind", al.kind.name)
                    .put("title", al.title)
                    .put("plain", al.plain)
                    .put("pumpMessage", al.pumpMessage ?: JSONObject.NULL)
                    .put("technical", al.technical)
                    .put("action", al.action ?: JSONObject.NULL)
                    .put("atMs", al.atMs)
            } ?: JSONObject.NULL)
            .put("commandPath", link.state.value.commandPath.name)
            .put("commandPathDetail", link.state.value.commandPath.label)
    }

    companion object {
        private const val TAG = "RestBridge"
        /** The most `GET /files/get` returns in one answer; ask for the end of a bigger file with tailBytes. */
        private const val MAX_FILE_BYTES = 8L * 1024 * 1024

        /** How long `POST /setup/reconnect?wait=true` waits for the attempt to end. */
        private const val RECONNECT_WAIT_MS = 120_000L
    }
}




