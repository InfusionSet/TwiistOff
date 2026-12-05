package com.infusionset.twiistoff.pump

import timber.log.Timber

import com.infusionset.twiistoff.ble.LinkState
import com.infusionset.twiistoff.ble.MtuPolicy
import com.infusionset.twiistoff.ble.NotificationEvent
import com.infusionset.twiistoff.ble.PumpBleManager
import com.infusionset.twiistoff.protocol.ProtocolStatus
import com.infusionset.twiistoff.protocol.RawWireBytes
import com.infusionset.twiistoff.protocol.SetTimePayload
import com.infusionset.twiistoff.protocol.StatusPushes
import com.infusionset.twiistoff.pump.observe.FrameClassifier
import com.infusionset.twiistoff.pump.observe.FrameKind
import com.infusionset.twiistoff.pump.observe.InFlightRequest
import com.infusionset.twiistoff.pump.observe.PumpObserver
import com.infusionset.twiistoff.pump.observe.StatusFields
import com.infusionset.twiistoff.pump.observe.StatusTransitions
import com.infusionset.twiistoff.protocol.TempBasalPayload
import com.infusionset.twiistoff.protocol.TempBasalStatus
import com.infusionset.twiistoff.protocol.TwiistChannel
import com.infusionset.twiistoff.protocol.TwiistProtocolFrame
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Live pump session: arms the encrypted command channel, answers the pump's status broadcasts
 * (which the protocol requires), and sends commands with correct packet/seq numbering.
 *
 * Verified against the pump 2026-11-29.
 */
class PumpLink(private val ble: PumpBleManager, private val history: PumpHistoryStore? = null) {

    data class State(
        val armed: Boolean = false,
        val sessionSalt: String? = null,
        val startSeq: Long? = null,
        val nextPacket: Long = 0,
        val lastSeq: Long = 0,
        val lastStatus: String? = null,
        /**
         * Wall-clock ms when the most recent `pumpStatus` broadcast decoded. Null until the first one.
         * Lets the UI detect a stale status (the pump pushes status roughly every ~2 s, so a gap means
         * the sealed stream stalled). Additive only — no protocol/transport change.
         */
        val lastStatusAtMs: Long? = null,
        val statusToken: Int? = null,
        val statusFlags: Int? = null,
        /**
         * Historically named `statusCounter`: it decodes `pumpStatus` payload bytes 8-11, which the
         * protocol reference documents as `currentTimeDate_UTC` (pump clock, 2008 epoch). Kept for
         * compatibility; [pumpTimeUtcSeconds] is the clear name and is read by clock sync.
         */
        val statusCounter: Long? = null,
        /** Pump clock from `pumpStatus` bytes 8-11: seconds since 2008-01-01 UTC. */
        val pumpTimeUtcSeconds: Long? = null,
        /** Pump timezone offset in minutes (i16 LE) from `pumpStatus` bytes 84-85, e.g. -360. */
        val timeOffsetMinutes: Int? = null,
        /** Decoded pumpStatus safety fields (alarm/alert/notice/state), updated on every broadcast. */
        val pumpState: Int? = null,
        val alarmBits: Int? = null,
        val alarmCode: Int? = null,
        val alertBits: Int? = null,
        val noticeBits: Int? = null,
        val primingStatus: Int? = null,
        val selfTestPercent: Int? = null,
        val batteryPercent: Int? = null,
        val latestTherapyEvent: Long? = null,
        /** Cassette volume remaining in 0.01 U units (pumpStatus bytes 22-23). */
        val cassetteVolumeUe2: Int? = null,
        /** Insulin remaining in the reservoir, percent (byte 40). */
        val insulinRemainingPercent: Int? = null,
        /** Current basal rate in 0.01 U/h (bytes 42-43). During a temp basal this is the delivered rate. */
        val basalRateUe2: Int? = null,
        /** `therapyState` (bytes 26-29), the bit set of what is running ([TherapyState]); null until a status decodes. */
        val therapyState: Long? = null,
        /** Requested temp-basal duration in minutes (bytes 46-47; 0 when no temp basal is active). */
        val tempBasalDurationRequestedMin: Int? = null,
        /** Remaining temp-basal duration in minutes (bytes 48-49; counts down, 0 when finished). */
        val tempBasalDurationRemainingMin: Int? = null,
        /** Percent modifier (bytes 50-51): 0 for an absolute `0x8102` override, e.g. 120 for a +20 % `0x8101`. */
        val tempBasalModifierPercent: Int? = null,
        /** Signed net basal rate delta vs the programmed pattern in percent (byte 41). */
        val netBasalRatePercent: Int? = null,
        /** Signed net basal rate delta vs the programmed pattern in 0.01 U/h (bytes 68-69). */
        val netBasalRateUe2PerHour: Int? = null,
        /** True while the pump reports a running temp basal (requested and remaining duration > 0). */
        val tempBasalActive: Boolean = false,
        /** Volume delivered by a running cassette prime, 0.01 U (bytes 80-81; live prime display). */
        val primeVolumeUe2: Int? = null,
        /** Last bolus volume in 0.01 U (bytes 70-71). */
        val lastBolusVolumeUe2: Int? = null,
        /** Last bolus time, seconds since 2008-01-01 UTC (bytes 72-75). */
        val lastBolusTimeUtc: Long? = null,
        /**
         * `BolusCategory` of the last ended bolus (byte 76): 5 = manualBolus, 1 = oneButtonBolus
         * ([ProtocolStatus.bolusCategoryName]). Changes only when a bolus ends; cannula fills never
         * update it.
         */
        val lastBolusCategory: Int? = null,
        /**
         * The pump's closed loop is ENABLED when `closedLoopLocked` (byte 44) is 0.
         * Verified live 2026-11-30: setClosedLoop(1) -> byte 44 = 0, setClosedLoop(0) -> byte 44 = 1.
         */
        val closedLoopEnabled: Boolean? = null,
        /** closedLoopLockedReasonBitfield (byte 45). */
        val closedLoopLockedReason: Int? = null,
        /** Active normal-bolus / cannula-prime id (bytes 52-53). */
        val normalBolusId: Int? = null,
        /** Requested volume in 0.01 U (bytes 54-55). */
        val normalBolusRequestedUe2: Int? = null,
        /** Delivered volume in 0.01 U (bytes 56-57). */
        val normalBolusDeliveredUe2: Int? = null,
        /** Wall-clock ms when the delivered volume last changed (used to detect a running bolus). */
        val bolusDeliveredAtMs: Long? = null,
        /** Most recent decrypted frames (newest last), for the bench view. */
        val recentFrames: List<String> = emptyList(),
        val error: String? = null,
        val commands: Int = 0,
        val responses: Int = 0,
        val lastSentPacket: Long = 0,
        /** Full payload of the most recent command as actually sent (therapy-number prefix included). */
        val lastPayloadSent: String? = null,
        /** Size of the last replacement blob this session wrote (null until a write happened). */
        val lastReplacementSize: Int? = null,
        /** SHA-256 (lowercase hex) of the last replacement blob this session wrote. */
        val lastReplacementSha256: String? = null,
        /**
         * `PumpStatusConfigurationState` u32 bit set, `pumpStatus` bytes 86-89 (96-byte variant and
         * the 92-byte one both carry it). `0x1FFF` = fully configured; `0x0000` after a battery reset
         * (delivery refused with NACK 0x13ED until settings are re-announced — docs/driver/setup-and-recovery.md §6).
         * Read-only addition; not yet used as a gate.
         */
        val configurationState: Long? = null,
        /** Latest decoded `loopStatus` (0x8705) push; null until one arrives (no push without a loop/CGM context). */
        val loopStatus: StatusPushes.LoopStatus? = null,
        val loopStatusAtMs: Long? = null,
        /** Latest `cgmStatus` (0x8304) push (raw + corpus-pattern check only; layout widths not recovered). */
        val cgmStatus: StatusPushes.CgmStatus? = null,
        val cgmStatusAtMs: Long? = null,
        /**
         * `pumpStatus` byte 90 `alarmResetSupported`: true while an alarm `alarmReset` (0x0D00) can clear
         * is active. `alarmReset` is accepted only then (refused 0x13ED otherwise). Null until a status
         * long enough to carry it.
         */
        val alarmResetSupported: Boolean? = null,
        /** `pumpStatus` byte 91 `notificationAudioBitField` (raw; 4 seen while the pump sounded an alarm). */
        val notificationAudioBitField: Int? = null,
        /** `pumpStatus` bytes 30-31 `resetCount` (+1 on every pump reboot; equals sessionID 24-25). */
        val resetCount: Int? = null,
        /** Whether the command path of this session is known to work (held after a pump reboot). */
        val commandPath: CommandPath = CommandPath.UNKNOWN,
        /** Why the most recent pump reboot was detected, e.g. "resetCount 47 -> 48"; null if none this session. */
        val lastReboot: String? = null,
        /** Summary of the most recent therapy command outcome (accepted / NACK / OUTCOME UNKNOWN). */
        val lastTherapyOutcome: String? = null,
        /** Pump RIS messages version from `e5332001` (major * 1000 + minor, e.g. 13076 = 13.76); null until seen. */
        val risMessagesVersion: Int? = null,
        /** Pump RIS events version from `e5332001` (e.g. 14032 = 14.32); null until seen. */
        val risEventsVersion: Int? = null,
        /** `e5332001` operating mode: 0 = bootloader, 1 = full application. */
        val risOperatingMode: Int? = null,
        /** Wall-clock ms of the last `e5332023` session re-key notification; null if none this session. */
        val lastRekeyAtMs: Long? = null,
    ) {
        /** Basal is running (pattern, also in a 0.00 U/h slot, temp or loop override): [TherapyState.basalRunning]. */
        val basalRunning: Boolean get() = TherapyState.basalRunning(therapyState, basalRateUe2)

        /** "untested pump firmware 13.53 / 14.09 (tested: 13.76 / 14.32)" off the tested firmware; else null. */
        val firmwareWarning: String? get() = RisGate.firmwareWarning(risMessagesVersion, risEventsVersion)
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    /**
     * Every piece of per-session material (channel/keys, message sequence, therapy token, status
     * counter, in-flight flag). Cleared at each link/session boundary - see [SessionMaterial] and
     * [reset].
     */
    private val session = SessionMaterial()

    /**
     * Non-push frames, matched to their command by seq + opcode. A frame that is not the reply to
     * the waiting command is dropped and logged here; it can never become a later command's reply.
     */
    private val replies = ReplyRouter { f, why ->
        observer.marker("dropped frame: $why")
        Timber.tag("PUMP").w("DROPPED op=0x%04X seq=%d payload=%s: %s".format(f.opcode, f.seq, f.payload.toHex(), why))
    }

    /**
     * One command at a time on the session: a command holds this from building its frame until
     * its reply, timeout, or (for therapy commands) the post-timeout settle. Two callers can therefore
     * never race for the same seq or for each other's reply.
     */
    private val commandMutex = Mutex()
    /**
     * Notifications from the replacement-data characteristic `e5332027`. Enabling its notify CCCD
     * makes the pump push the stored blob as `[packetNum(1B) | up to 243B data]`, packets 1..N then
     * packet 255 with a 1-byte status. [readReplacementBlob] consumes this channel.
     */
    private val replacementEvents = Channel<NotificationEvent>(Channel.BUFFERED)

    /**
     * Observe-first instrumentation (docs/driver/state-model.md): every notification on
     * every characteristic, every decoded frame and every status transition, labelled. Read-only.
     */
    val observer = PumpObserver()

    /**
     * The command currently awaiting its response (seq + opcode), used to LABEL incoming frames in
     * [observer]. Matching itself happens in [replies] against the request the waiting command holds.
     */
    @Volatile
    private var inFlightRequest: InFlightRequest? = null
    private var lastHistoryMs = 0L
    private var lastHistoryKey = ""

    /** Persist a decoded status sample (throttled: at least 2 s apart or when anything changes). */
    private fun recordHistory(p: ByteArray) {
        val store = history ?: return
        if (p.size < 84) return
        fun u16(i: Int) = (p[i].toInt() and 0xFF) or ((p[i + 1].toInt() and 0xFF) shl 8)
        val sample = PumpHistoryStore.Sample(
            timeMs = System.currentTimeMillis(),
            // pumpState is the u16 bit set at bytes 0-1 (docs/driver/status-fields.md §5). Rows stored by older
            // builds hold only its high byte.
            pumpState = u16(0),
            alarmBits = u16(2),
            alarmCode = u16(6),
            alertBits = u16(4),
            noticeBits = u16(82),
            battery = p[14].toInt() and 0xFF,
            selfTest = p[15].toInt() and 0xFF,
            priming = p[79].toInt() and 0xFF,
            therapyEvent = u16(16),
            token = u16(12),
        )
        val key = "${sample.pumpState}/${sample.alarmBits}/${sample.alertBits}/${sample.noticeBits}/${sample.priming}/${sample.battery}/${sample.selfTest}/${sample.therapyEvent}"
        val now = System.currentTimeMillis()
        if (key == lastHistoryKey && now - lastHistoryMs < 2000) return
        lastHistoryKey = key
        lastHistoryMs = now
        runCatching { store.insert(sample) }
    }

    /** Whether to answer the pump''s status broadcasts with op+0x80 (experimental). */
    @Volatile
    var respondToStatus: Boolean = false

    /** Which pushes are answered when [respondToStatus] is on: see [StatusPushes.shouldAnswer]. */
    @Volatile
    var answerOpcodes: Set<Int> = StatusPushes.PUSH_OPCODES

    /**
     * Serialises [send]: the packet number is read, sealed, written and advanced as one step. Answers to
     * pushes are sent from their own coroutines, outside [commandMutex], so without this an answer and a
     * command (or two answers) could seal the same packet number.
     */
    private val sendMutex = Mutex()

    /** The session's packet counter; [State.nextPacket] only mirrors it for display. See [PacketCounter]. */
    private val packets = PacketCounter()

    /**
     * Re-arm automatically on the existing link when the status stream shows a pump reboot (status `seq`
     * restart / `resetCount` change). After an `alarmReset` reboot the old session keeps decrypting status
     * but no longer answers commands (docs/driver/ble-and-session.md §2).
     */
    @Volatile
    var autoRearmOnReboot: Boolean = true

    private val rebootDetector = RebootDetector()

    /** Single-flight bookkeeping for every arm on this link (automatic, manual, reconnect). */
    private val rearmGuard = RearmGuard()

    /** `alarmReset` once per alarm: a second one only lands in the restart window. */
    private val alarmResetGuard = AlarmResetGuard()

    /**
     * What is being sent right now, what the last command did, and the last failure in plain words. Feeds
     * the activity line under the bottom buttons, the failure alert and `GET /pump/activity`.
     */
    val activity = CommandActivity()

    /** True while [arm] runs: an `e5332023` notification then belongs to our own handshake. */
    @Volatile
    private var arming = false

    /** When the last [arm] finished, and the session material it read (to tell a real re-key from an echo). */
    @Volatile
    private var armedAtMs = 0L

    @Volatile
    private var armedRisHex: String? = null

    init {
        scope.launch {
            ble.notifications.collect { onNotification(it) }
        }
        // ANY link transition invalidates every piece of session material. A new connection attempt
        // gets new session salt/start sequence/packet chain from the pump, and an app restart can
        // leave a previous link alive that the new process attaches to (see
        // PumpBleManager.connectAndAwait) - so the app must never carry a channel, counter or token
        // across a link boundary. Clearing here means a command can never be "sent" on a stale
        // channel after a racing connect, and arming always starts from nothing.
        scope.launch {
            ble.status.collect { st ->
                when (st.state) {
                    LinkState.CONNECTING ->
                        if (!session.isEmpty() || _state.value.armed) reset("link CONNECTING")
                    LinkState.DISCONNECTED ->
                        if (!session.isEmpty() || _state.value.armed) reset("link DISCONNECTED")
                    else -> Unit
                }
            }
        }
    }

    /** Expand a short UUID (e.g. e5332024) to the full 128-bit form used by the GATT tree. */
    private fun expand(raw: String): String {
        val s = raw.trim().lowercase()
        return if (s.length == 8) "$s-977c-11e5-a837-0800200c9a66" else s
    }

    /** Composite GATT key for a short characteristic UUID, or null when not discovered. */
    private fun keyFor(short: String): String? {
        val want = expand(short)
        return ble.gatt.value.flatMap { it.characteristics }
            .firstOrNull { it.uuid.toString().equals(want, ignoreCase = true) }
            ?.key
    }

    /**
     * Read the session salt + start seq, derive keys, subscribe, write the arm byte, and only report
     * `armed` once the pump has **sent a frame sealed with the new session keys**.
     *
     * Arming always begins by [reset]ting every piece of cached session material. That is the whole
     * point of a handshake: an arm must never reuse a channel, packet counter, message sequence,
     * therapy token or salt from an earlier session (see [SessionMaterial] for the live failure this
     * prevents - a previous session reported as fresh after an app reinstall).
     */
    suspend fun arm(
        ltssHex: String,
        afterReboot: Boolean = false,
        trigger: RearmGuard.Trigger = RearmGuard.Trigger.MANUAL,
    ): State {
        // Single-flight: never a second arm while one runs (stacked arms after one restart left a session
        // that answered nothing on the bench).
        when (val d = rearmGuard.request(trigger, _state.value.resetCount)) {
            is RearmGuard.Decision.Drop -> {
                observer.marker("arm (${trigger.label}) not started: ${d.reason}")
                activity.note("arm", null, CommandActivity.Result.NOT_SENT, "not started: ${d.reason}")
                return _state.value.copy(armed = false, error = "arm not started: ${d.reason}")
            }
            is RearmGuard.Decision.GiveUp -> return _state.value.copy(armed = false, error = d.reason)
            RearmGuard.Decision.Run -> Unit
        }
        val act = activity.begin("arm", null, trigger.label)
        try {
            val st = armOnce(ltssHex, afterReboot)
            activity.end(
                act,
                if (st.armed) CommandActivity.Result.DONE else CommandActivity.Result.FAILED,
                if (st.armed) "armed (startSeq ${st.startSeq})" else (st.error ?: "arm failed"),
            )
            return st
        } finally {
            rearmGuard.finished(_state.value.resetCount)
        }
    }

    /** One arm, outside the guard (the caller holds it). */
    private suspend fun armOnce(ltssHex: String, afterReboot: Boolean): State {
        arming = true
        try {
            val st = armInner(ltssHex, afterReboot)
            if (st.armed) {
                // Remember the armed pump so the app can reconnect to it by itself on the next start.
                ble.status.value.let { runCatching { ble.prefs.rememberPump(it.address, it.name) } }
                readRisVersions()
            }
            return _state.value
        } finally {
            arming = false
            armedAtMs = System.currentTimeMillis()
        }
    }

    /**
     * Best-effort read of the pump's RIS version block on `e5332001` (plain GATT read, five u16). It
     * feeds the firmware gates ([RisGate]); a failed read leaves the version unknown (nothing gated).
     */
    private suspend fun readRisVersions() {
        val key = keyFor("e5332001") ?: return
        val v = ble.read(key).getOrNull()?.let { RisGate.decode(it) } ?: return
        _state.value = _state.value.copy(risMessagesVersion = v.messages, risEventsVersion = v.events, risOperatingMode = v.operatingMode)
    }

    private suspend fun armInner(ltssHex: String, afterReboot: Boolean): State {
        // A re-arm that follows a pump reboot (automatic, or a manual POST /pump/arm while the path is
        // held) must end "unproven" until a read-only command is answered (docs/driver/ble-and-session.md §2).
        val prev = _state.value
        // Any held path (a restart, an unanswered command) ends "unproven" after the arm until a read-only
        // command is answered.
        val rebootContext = afterReboot || prev.commandPath.blocksTherapy
        val lastReboot = prev.lastReboot
        reset("arm")
        // Keep therapy held through the handshake window (reset() returned the path to UNKNOWN).
        if (rebootContext) _state.value = _state.value.copy(commandPath = CommandPath.REARMING, lastReboot = lastReboot)
        fun failArm(message: String): State {
            session.clear()
            _state.value = _state.value.copy(
                armed = false, sessionSalt = null, startSeq = null, error = message,
                commandPath = if (rebootContext) CommandPath.REARM_FAILED else CommandPath.UNKNOWN,
                lastReboot = lastReboot,
            )
            return _state.value
        }
        val link = ble.status.value.state
        if (link != LinkState.CONNECTED) {
            return failArm("BLE link is $link, not CONNECTED - POST /connect first")
        }
        val ltss = hex(ltssHex)
        if (ltss.size != 16 && ltss.size != 32) {
            return failArm("LTSS must be 16 or 32 bytes")
        }
        session.armedLtss = ltssHex
        // The arm write is silently ignored below MTU 247, which looks exactly like "the pump never
        // answers". Request it and fail loudly (see MtuPolicy and docs/using/rest-api.md POST /mtu).
        val mtuResult = ble.requestMtu(MtuPolicy.REQUIRED)
        val granted = mtuResult.getOrNull()
        MtuPolicy.grantedErrorMessage(granted)?.let { mtuError -> return failArm(mtuError) }
        ble.subscribeAll()
        val saltKey = keyFor("e5332024")
        val risKey = keyFor("e5332023")
        if (saltKey == null || risKey == null) {
            return failArm("GATT not ready (characteristics not discovered)")
        }
        val salt = ble.read(saltKey).getOrElse {
            return failArm("read e5332024 failed: ${it.message}")
        }
        val ris = ble.read(risKey).getOrElse {
            return failArm("read e5332023 failed: ${it.message}")
        }
        if (ris.size < 20) {
            return failArm("e5332023 short read (${ris.size})")
        }
        val startSeq = ByteBuffer.wrap(ris, 16, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
        armedRisHex = ris.copyOf(20).toHex()
        val ch = TwiistChannel(ltss, salt, ris.copyOf(16), startSeq)
        session.channel = ch
        session.appSeq = startSeq
        // arm: 1-byte 0x01 write to e5332023. Frames that arrive from here are decrypted with the new
        // keys; that is how the handshake below is proven.
        val before = session.pushCount
        ble.write(risKey, byteArrayOf(0x01), "pumplink-arm", true)
        // A real handshake means the pump STREAMS sealed frames for this session. If no frame
        // decrypts, the salt/keys we read do not match the pump's live session (an inherited BLE
        // link still serving the previous session, or an ignored arm write) - say so instead of
        // reporting a previous session as freshly armed.
        val deadline = System.currentTimeMillis() + HANDSHAKE_TIMEOUT_MS
        while (session.pushCount == before && session.channel === ch &&
            System.currentTimeMillis() < deadline
        ) {
            kotlinx.coroutines.delay(50)
        }
        if (session.channel !== ch) {
            return failArm("BLE link dropped during the arm handshake - reconnect and arm again")
        }
        var provenByCommand = false
        if (session.pushCount == before) {
            // A pump whose pushes have all been answered sends nothing until its next status (about every
            // 5 min), so no push is a normal outcome there. Prove the new keys with one read-only command
            // instead: any reply, a NACK included, decrypts only with them.
            val probe = probePath()
            provenByCommand = probe.isSuccess && session.channel === ch
            Timber.tag("PUMP").i(
                "arm: no push within ${HANDSHAKE_TIMEOUT_MS} ms; read-only probe " +
                    if (provenByCommand) "answered: keys proven" else "not answered: ${probe.exceptionOrNull()?.message}",
            )
        }
        if (session.pushCount == before && !provenByCommand) {
            return failArm(
                "arm handshake not confirmed within ${HANDSHAKE_TIMEOUT_MS} ms: no push (pumpStatus, " +
                    "cgmStatus or loopStatus) sealed with the new session keys arrived and a read-only command got no " +
                    "answer. The BLE link may " +
                    "still be serving a previous session - POST /disconnect, reconnect and arm again.",
            )
        }
        if (session.statusCount == 0L && session.pushCount > before && !respondToStatus) {
            Timber.tag("PUMP").w(
                "armed on a cgmStatus/loopStatus push: the pump is resending an unanswered push and sends " +
                    "no pumpStatus until it is answered - arm with answering on (respond=true) to clear it",
            )
        }
        _state.value = _state.value.copy(
            armed = true,
            sessionSalt = salt.toHex(),
            startSeq = startSeq,
            error = null,
            commandPath = if (rebootContext) CommandPath.UNPROVEN_AFTER_REARM else CommandPath.UNKNOWN,
            lastReboot = lastReboot,
        )
        return _state.value
    }

    /**
     * Ask [rearmGuard] whether to re-arm for [trigger]. On a drop the reason is logged and nothing changes;
     * on give-up the path is failed and the operator is told. True = run [runRearm] now.
     */
    private fun decideRearm(trigger: RearmGuard.Trigger, resetCount: Int?, reason: String): Boolean =
        when (val d = rearmGuard.request(trigger, resetCount)) {
            RearmGuard.Decision.Run -> true
            is RearmGuard.Decision.Drop -> {
                Timber.tag("PUMP").i("re-arm trigger dropped (%s: %s): %s", trigger.label, reason, d.reason)
                observer.marker("re-arm trigger dropped (${trigger.label}: $reason): ${d.reason}")
                activity.note("re-arm", null, CommandActivity.Result.DONE, "not repeated (${trigger.label}): ${d.reason}")
                false
            }
            is RearmGuard.Decision.GiveUp -> {
                rearmFailed(d.reason)
                false
            }
        }

    /** No more automatic re-arms: hold the path as failed and tell the operator why. */
    private fun rearmFailed(why: String) {
        _state.value = _state.value.copy(commandPath = CommandPath.REARM_FAILED, error = why)
        Timber.tag("PUMP").w("re-arm FAILED: %s", why)
        observer.marker("re-arm FAILED: $why")
        activity.raise(
            CommandActivity.AlertKind.REARM,
            "The pump does not answer commands",
            "The app re-armed on the same link and the pump still does not answer. Press Reconnect (it re-arms " +
                "and checks the pump answers), or use the Re-arm wizard. Delivery already running on the pump " +
                "carries on by itself.",
            why,
        )
    }

    /**
     * Re-arm on the existing link with the key of this session, then prove the path with one read-only
     * command. Runs only after [decideRearm] said so (single-flight). An arm that fails, or a probe left
     * unanswered, asks for the one extra re-arm ([RearmGuard.Trigger.UNANSWERED]); after that the guard gives up.
     */
    private suspend fun runRearm(trigger: RearmGuard.Trigger, reason: String) {
        val act = activity.begin("re-arm", null, "${trigger.label}: $reason")
        var outcome: String
        var notProven = false
        try {
            val ltss = session.armedLtss.ifBlank { ble.prefs.ltss }
            if (!PairingFlow.ltssHexValid(ltss)) {
                outcome = "no key (LTSS) held to re-arm"
                activity.end(act, CommandActivity.Result.FAILED, outcome)
                rearmGuard.finished(_state.value.resetCount)
                rearmFailed("$reason; $outcome")
                return
            }
            _state.value = _state.value.copy(commandPath = CommandPath.REARMING)
            observer.marker("re-arming on the existing link (${trigger.label}: $reason)")
            // The pump may be booting (self-test ~10 s): give it a moment before the handshake.
            kotlinx.coroutines.delay(REARM_DELAY_MS)
            if (ble.status.value.state != LinkState.CONNECTED) {
                outcome = "the Bluetooth link is down - reconnect"
                activity.end(act, CommandActivity.Result.FAILED, outcome)
                rearmGuard.finished(_state.value.resetCount)
                return
            }
            val st = armOnce(ltss, afterReboot = true)
            if (!st.armed) {
                notProven = true
                outcome = "arm failed: ${st.error}"
            } else {
                // Any answer, a NACK included, proves the path ([commandLocked] moves it to PROVEN).
                val probe = probePath()
                if (probe.isSuccess) {
                    outcome = "re-armed (startSeq ${st.startSeq}); a read-only log read was answered"
                } else {
                    notProven = true
                    outcome = "re-armed (startSeq ${st.startSeq}), but the read-only log read was not answered: " +
                        (probe.exceptionOrNull()?.message ?: "no answer")
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            rearmGuard.finished(_state.value.resetCount)
            throw e
        }
        rearmGuard.finished(_state.value.resetCount)
        observer.marker("re-arm (${trigger.label}): $outcome -> command path ${_state.value.commandPath}")
        activity.end(act, if (notProven) CommandActivity.Result.FAILED else CommandActivity.Result.DONE, outcome)
        if (notProven) {
            // A command left unanswered after an arm: the path is not proven. One extra re-arm, by itself.
            if (_state.value.armed) _state.value = _state.value.copy(commandPath = CommandPath.UNANSWERED)
            if (decideRearm(RearmGuard.Trigger.UNANSWERED, _state.value.resetCount, outcome)) {
                runRearm(RearmGuard.Trigger.UNANSWERED, outcome)
            }
        }
    }

    /** One read-only command (getLogRecord of the pump-log head) to prove the path. No unanswered hook. */
    private suspend fun probePath(): Result<TwiistChannel.Frame> {
        val head = _state.value.latestTherapyEvent ?: 0L
        val payload = le16(0) + byteArrayOf(
            (head and 0xFF).toByte(), ((head shr 8) and 0xFF).toByte(),
            ((head shr 16) and 0xFF).toByte(), ((head shr 24) and 0xFF).toByte(),
        )
        return commandMutex.withLock { commandLocked(GET_LOG_RECORD_OPCODE, payload, PROBE_TIMEOUT_MS) }
    }

    /**
     * A command went unanswered on an armed session: the path is not proven, whatever answered before.
     * Hold therapy and re-arm on the same link once by itself (or give up, when the extra re-arm was used).
     * Not while a restart is expected or a re-arm already runs: those own the path.
     */
    private fun onUnanswered(opcode: Int, why: String) {
        val s = _state.value
        val reason = "no answer to %s 0x%04X".format(ProtocolStatus.opcodeName(opcode), opcode)
        when (UnansweredRule.decide(s.armed && session.channel != null, s.commandPath, rearmGuard.runningTrigger != null, autoRearmOnReboot)) {
            UnansweredRule.Action.IGNORE -> {
                observer.marker("$reason while the command path is ${s.commandPath}: no further re-arm")
                return
            }
            UnansweredRule.Action.HOLD -> {
                observer.marker("$reason: command path not proven ($why); automatic re-arm is off")
                _state.value = s.copy(commandPath = CommandPath.UNANSWERED)
                return
            }
            UnansweredRule.Action.REARM -> observer.marker("$reason: command path not proven ($why)")
        }
        if (decideRearm(RearmGuard.Trigger.UNANSWERED, s.resetCount, reason)) {
            _state.value = _state.value.copy(commandPath = CommandPath.UNANSWERED)
            scope.launch { runRearm(RearmGuard.Trigger.UNANSWERED, reason) }
        }
    }

    /** True while an automatic re-arm runs or a restart is still expected. */
    private fun rearmSettling(): Boolean {
        val p = _state.value.commandPath
        return rearmGuard.runningTrigger != null || p == CommandPath.AWAITING_REBOOT || p == CommandPath.REBOOTED ||
            p == CommandPath.UNANSWERED || p == CommandPath.REARMING
    }

    /** Wait (bounded) for an automatic re-arm or an expected restart to finish. True if one was waited for. */
    private suspend fun awaitRearmSettled(maxMs: Long): Boolean {
        if (!rearmSettling()) return false
        val deadline = System.currentTimeMillis() + maxMs
        while (rearmSettling() && System.currentTimeMillis() < deadline) kotlinx.coroutines.delay(250)
        return true
    }

    /**
     * Prove the command path of the armed session with one read-only command (a reconnect whose link is
     * already up and armed). Unanswered: the app re-arms once more by itself; this waits for that and
     * reports whether the path is proven afterwards.
     */
    suspend fun provePath(): Result<String> {
        if (!_state.value.armed) return Result.failure(IllegalStateException("not armed"))
        awaitRearmSettled(AUTO_REARM_WAIT_MS)
        if (_state.value.commandPath == CommandPath.PROVEN) return Result.success("command path proven")
        if (_state.value.commandPath == CommandPath.REARM_FAILED) {
            return Result.failure(IllegalStateException("command path: " + CommandPath.REARM_FAILED.label))
        }
        val act = activity.begin("check the pump answers", GET_LOG_RECORD_OPCODE)
        val probe = probePath()
        if (probe.isSuccess) {
            activity.end(act, CommandActivity.Result.ANSWERED, "the pump answers commands")
            return Result.success("a read-only log read was answered: command path proven")
        }
        activity.end(act, CommandActivity.Result.NO_ANSWER, "no answer to a read-only log read")
        onUnanswered(GET_LOG_RECORD_OPCODE, probe.exceptionOrNull()?.message ?: "no answer")
        awaitRearmSettled(AUTO_REARM_WAIT_MS)
        return if (_state.value.commandPath == CommandPath.PROVEN) {
            Result.success("not answered at first; the app re-armed on the same link and the path is now proven")
        } else {
            Result.failure(IllegalStateException("the pump does not answer commands (command path: ${_state.value.commandPath.label})"))
        }
    }

    /**
     * Re-arm on the existing link and prove the path: the Re-arm wizard, `POST /pump/rearm`, and a reconnect
     * that finds the link up but the path held. An automatic re-arm (or an expected restart) that is under
     * way is waited for instead of starting a second arm.
     */
    suspend fun rearmAndProve(ltssHex: String, trigger: RearmGuard.Trigger): Result<String> {
        if (ble.status.value.state != LinkState.CONNECTED) return Result.failure(IllegalStateException("not connected - reconnect first"))
        if (awaitRearmSettled(AUTO_REARM_WAIT_MS) && _state.value.commandPath == CommandPath.PROVEN) {
            return Result.success("an automatic re-arm finished first and the pump answers: no second arm")
        }
        val st = arm(ltssHex, afterReboot = true, trigger = trigger)
        if (!st.armed) return Result.failure(IllegalStateException("re-arm failed: ${st.error}"))
        return provePath().map { "re-armed on the existing link (startSeq ${st.startSeq}); $it" }
    }

    /**
     * An `e5332023` notification is a re-key when the session is armed, no arm of ours is running or
     * just finished (our own handshake touches that characteristic), the material differs from what the
     * arm read, and the path is not already being re-armed.
     */
    private fun isRekey(value: ByteArray): Boolean = RekeyRule.isRekey(
        armed = _state.value.armed,
        arming = arming || rearmGuard.runningTrigger != null,
        msSinceArm = System.currentTimeMillis() - armedAtMs,
        armedMaterialHex = armedRisHex,
        notifiedHex = value.copyOf(minOf(value.size, 20)).toHex(),
        pathAlreadyHeld = _state.value.commandPath.rearmUnderway,
    )

    /** A restart signal that is not part of a status update (the `e5332023` re-key, no restart seen). */
    private fun onPumpReboot(reason: String, trigger: RearmGuard.Trigger) {
        Timber.tag("PUMP").w("pump restart signal: %s", reason)
        observer.marker("pump restart signal: $reason (old session: commands unanswered until re-armed)")
        if (!autoRearmOnReboot) {
            _state.value = _state.value.copy(commandPath = CommandPath.REBOOTED, lastReboot = reason)
            return
        }
        if (!decideRearm(trigger, _state.value.resetCount, reason)) {
            // Nothing will re-arm for this signal: do not leave the path waiting for a restart.
            if (_state.value.commandPath == CommandPath.AWAITING_REBOOT && rearmGuard.runningTrigger == null) {
                _state.value = _state.value.copy(commandPath = CommandPath.UNKNOWN)
            }
            return
        }
        _state.value = _state.value.copy(commandPath = CommandPath.REBOOTED, lastReboot = reason)
        scope.launch { runRearm(trigger, reason) }
    }

    /**
     * `alarmReset` was accepted (or its answer was lost): the pump restarts. Hold therapy until the restart
     * is seen ([RebootDetector] then re-arms once); if none is seen in [ALARM_RESET_RESTART_WAIT_MS], re-arm anyway.
     */
    private fun onAlarmResetSent() {
        alarmResetGuard.sent(System.currentTimeMillis(), _state.value.resetCount)
        val p = _state.value.commandPath
        if (p == CommandPath.UNKNOWN || p == CommandPath.PROVEN || p == CommandPath.UNANSWERED) {
            _state.value = _state.value.copy(commandPath = CommandPath.AWAITING_REBOOT)
        }
        scope.launch {
            kotlinx.coroutines.delay(ALARM_RESET_RESTART_WAIT_MS)
            if (_state.value.commandPath == CommandPath.AWAITING_REBOOT) {
                onPumpReboot("no restart seen within ${ALARM_RESET_RESTART_WAIT_MS / 1000} s after the alarm reset", RearmGuard.Trigger.NO_RESTART_SEEN)
            }
        }
    }

    private fun onNotification(ev: NotificationEvent) {
        val channel = shortChannelId(ev)
        // Observe-first (docs/driver/state-model.md): count EVERY notification on EVERY characteristic before any
        // routing decision. Until 2026-12-02 everything except e533201c/e5332027 returned early below
        // without reaching PumpLink at all (PumpBleManager logged the raw hex to logcat, and the
        // /notifications ring held the last 200, but nothing was counted, timed or decoded).
        observer.recordChannel(channel, ev.value, ev.timeMs)
        // Replacement-data readback arrives on e5332027 as plain packet-numbered chunks (not
        // sealed frames); hand it to the readback collector and return.
        if (ev.characteristicKey.contains(ReplacementData.CHARACTERISTIC)) {
            observer.record(rawObservation(ev, channel, "replacement-data packet (routed to the readback/ack collector)"))
            replacementEvents.trySend(ev)
            return
        }
        if (!ev.characteristicKey.contains("e533201c")) {
            when {
                // e5332001: the RIS version block (five u16). Re-announced when the pump restarts.
                channel == "e5332001" -> {
                    RisGate.decode(ev.value)?.let { v ->
                        _state.value = _state.value.copy(risMessagesVersion = v.messages, risEventsVersion = v.events, risOperatingMode = v.operatingMode)
                    }
                    observer.record(rawObservation(ev, channel, "RIS versions (messages, events, operating mode)"))
                }
                // e5332023: new session material from the pump (16 bytes + u32 starting sequence). The pump
                // re-keys the session when it restarts without dropping the link; commands under the old
                // session go unanswered. Hold therapy and re-arm on this link at once, instead of waiting
                // for the status-seq restart (docs/driver/ble-and-session.md §2.1).
                channel == "e5332023" -> {
                    val rekey = isRekey(ev.value)
                    observer.record(rawObservation(ev, channel, if (rekey) "session re-keyed by the pump: re-arming" else "session material (own arm)"))
                    if (rekey) {
                        _state.value = _state.value.copy(lastRekeyAtMs = ev.timeMs)
                        onPumpReboot("the pump re-keyed the session (e5332023 notification)", RearmGuard.Trigger.REKEY)
                    }
                }
                else -> observer.record(rawObservation(ev, channel, null))
            }
            Timber.tag("PUMP").i("OBSERVE %s %dB %s".format(channel, ev.value.size, ev.value.toHex()))
            return
        }
        val ch = session.channel
        if (ch == null) {
            observer.record(rawObservation(ev, channel, "sealed frame with no armed session (cannot open)", PumpObserver.Kind.NOT_ARMED))
            return
        }
        val pt = ch.open(ev.value)
        if (pt == null) {
            // Previously a silent `return`. A sealed frame that does not authenticate with the live
            // session keys is a session-mismatch signal (inherited link, re-key), not noise.
            observer.record(rawObservation(ev, channel, "AEAD open failed with the current session keys", PumpObserver.Kind.UNDECRYPTABLE))
            Timber.tag("PUMP").w("OBSERVE undecryptable %dB on %s".format(ev.value.size, channel))
            return
        }
        val frame = ch.parse(pt)
        if (frame == null) {
            observer.record(rawObservation(ev, channel, "decrypted (${pt.size}B) but the frame codec rejected it", PumpObserver.Kind.UNPARSEABLE))
            Timber.tag("PUMP").w("OBSERVE unparseable frame %dB on %s".format(pt.size, channel))
            return
        }
        val packet = ch.packetOf(ev.value)
        observer.recordOpcode(frame.opcode, frame.payload, ev.timeMs)
        val inFlight = inFlightRequest
        val frameKind = FrameClassifier.classify(frame.opcode, frame.seq, frame.payload, inFlight)
        observer.record(
            PumpObserver.Observation(
                timeMs = ev.timeMs,
                channel = channel,
                kind = PumpObserver.Kind.of(frameKind),
                rawHex = null, // ciphertext is not useful once decrypted; payload below is the content
                packet = packet,
                seq = frame.seq,
                opcode = frame.opcode,
                opcodeName = ProtocolStatus.opcodeName(frame.opcode),
                payloadHex = frame.payload.toHex(),
                note = frameNote(frameKind, frame, inFlight),
            ),
        )
        if (frameKind == FrameKind.UNSOLICITED || frameKind == FrameKind.RESPONSE_MISMATCH) {
            Timber.tag("PUMP").w(
                "OBSERVE %s op=0x%04X seq=%d (in flight: %s) payload=%s".format(
                    frameKind, frame.opcode, frame.seq,
                    inFlight?.let { "0x%04X seq %d".format(it.opcode, it.seq) } ?: "none",
                    frame.payload.toHex(),
                ),
            )
        }
        Timber.tag("PUMP").i(
            "RX op=0x%04X payload=%s".format(
                frame.opcode, frame.payload.joinToString("") { "%02X".format(it) },
            ),
        )
        // Baseline for transition detection: the previous decoded pumpStatus of THIS session (State is
        // reset at every session boundary, so the first push after arming is a baseline, not an event).
        val prevFields = if (frame.opcode == 0x0200 && _state.value.pumpState != null) statusFieldsOf(_state.value) else null
        val line = "pkt %d  seq %d  0x%04x  %s".format(
            packet, frame.seq, frame.opcode,
            frame.payload.take(24).joinToString("") { "%02X".format(it) },
        )
        _state.value = _state.value.copy(
            nextPacket = packets.raise(packet + 1),
            lastSeq = frame.seq,
            lastStatus = if (frame.isResponseToStatus) "0x%02x seq %d".format(frame.opcode, frame.seq) else _state.value.lastStatus,
            recentFrames = (_state.value.recentFrames + line).takeLast(30),
        )
        if (frame.isResponseToStatus) {
            session.pushCount += 1
            _state.value = _state.value.copy(lastStatus = "0x%04x seq %d".format(frame.opcode, frame.seq))
            // pumpStatus carries the running message token at payload offset 12..13 (LE).
            // It only seeds the chain before the first control command; afterwards responses own it.
            if (frame.opcode == 0x0200 && frame.payload.size >= 84) {
                val p = frame.payload
                fun u16(i: Int) = (p[i].toInt() and 0xFF) or ((p[i + 1].toInt() and 0xFF) shl 8)
                // Pump reboot (alarmReset / battery): status seq restarts at 1 and resetCount +1, both on the
                // FIRST post-reboot frame. Decide before publishing it, so no reader ever sees the rebooted
                // status with the old session's command path. The old session keeps decrypting status
                // but stops answering commands -> re-arm on this link, once per restart (RearmGuard).
                val rebootReason = rebootDetector.onStatus(frame.seq, u16(30))
                if (rebootReason != null) {
                    Timber.tag("PUMP").w("pump reboot detected: %s", rebootReason)
                    observer.marker("pump reboot detected: $rebootReason (old session: commands unanswered until re-armed)")
                }
                // Hold the path only when a re-arm will follow; a dropped duplicate leaves it as it is.
                val rearmNow = rebootReason != null && autoRearmOnReboot &&
                    decideRearm(RearmGuard.Trigger.REBOOT, u16(30), rebootReason)
                val holdPath = rearmNow || (rebootReason != null && !autoRearmOnReboot)
                _state.value = _state.value.copy(
                    commandPath = if (holdPath) CommandPath.REBOOTED else _state.value.commandPath,
                    lastReboot = rebootReason ?: _state.value.lastReboot,
                    // pumpState is a u16 bit set occupying bytes 0-1.
                    pumpState = u16(0),
                    alarmBits = u16(2),
                    alertBits = u16(4),
                    alarmCode = u16(6),
                    batteryPercent = p[14].toInt() and 0xFF,
                    selfTestPercent = p[15].toInt() and 0xFF,
                    primingStatus = p[79].toInt() and 0xFF,
                    noticeBits = u16(82),
                    cassetteVolumeUe2 = u16(22),
                    insulinRemainingPercent = p[40].toInt() and 0xFF,
                    basalRateUe2 = u16(42),
                    therapyState = u16(26).toLong() or (u16(28).toLong() shl 16),
                    // Temp-basal block (bytes 41/42-43/46-51/68-69), verified live 2026-11-30:
                    // 0x8102 absolute -> basalRate = requested rate, modifier 0;
                    // 0x8101 percent  -> basalRate = percent x pattern, modifier = percent.
                    tempBasalDurationRequestedMin = u16(46),
                    tempBasalDurationRemainingMin = u16(48),
                    tempBasalModifierPercent = u16(50),
                    netBasalRatePercent = p[41].toInt(),
                    netBasalRateUe2PerHour = u16(68).toShort().toInt(),
                    tempBasalActive = u16(46) > 0 && u16(48) > 0,
                    primeVolumeUe2 = u16(80),
                    lastBolusVolumeUe2 = u16(70),
                    lastBolusTimeUtc = ((p[72].toLong() and 0xFF) or ((p[73].toLong() and 0xFF) shl 8) or
                        ((p[74].toLong() and 0xFF) shl 16) or ((p[75].toLong() and 0xFF) shl 24)),
                    lastBolusCategory = p[76].toInt() and 0xFF,
                    closedLoopEnabled = (p[44].toInt() and 0xFF) == 0,
                    closedLoopLockedReason = p[45].toInt() and 0xFF,
                    normalBolusId = u16(52),
                    normalBolusRequestedUe2 = u16(54),
                    normalBolusDeliveredUe2 = u16(56),
                    // A bolus is only "running" while its delivered volume keeps moving. After a stop the
                    // pump keeps the last requested/delivered values, so comparing them alone would show
                    // "delivering" forever.
                    bolusDeliveredAtMs = _state.value.normalBolusDeliveredUe2
                        ?.takeIf { it != u16(56) }
                        ?.let { System.currentTimeMillis() }
                        ?: _state.value.bolusDeliveredAtMs,
                    latestTherapyEvent = ((p[16].toLong() and 0xFF) or ((p[17].toLong() and 0xFF) shl 8) or
                        ((p[18].toLong() and 0xFF) shl 16) or ((p[19].toLong() and 0xFF) shl 24)),
                    configurationState = if (p.size >= 90) {
                        (p[86].toLong() and 0xFF) or ((p[87].toLong() and 0xFF) shl 8) or
                            ((p[88].toLong() and 0xFF) shl 16) or ((p[89].toLong() and 0xFF) shl 24)
                    } else {
                        _state.value.configurationState
                    },
                    alarmResetSupported = ProtocolStatus.alarmResetSupported(p) ?: _state.value.alarmResetSupported,
                    notificationAudioBitField = ProtocolStatus.notificationAudioBitField(p)
                        ?: _state.value.notificationAudioBitField,
                    resetCount = u16(30),
                )
                StatusTransitions.diff(prevFields, statusFieldsOf(_state.value)).forEach { t ->
                    observer.record(
                        PumpObserver.Observation(
                            timeMs = ev.timeMs, channel = "-", kind = PumpObserver.Kind.TRANSITION,
                            seq = frame.seq, opcode = frame.opcode, note = t.description,
                        ),
                    )
                    Timber.tag("PUMP").i("TRANSITION %s".format(t.description))
                }
                if (rearmNow) scope.launch { runRearm(RearmGuard.Trigger.REBOOT, rebootReason) }
            }
            if (frame.opcode == StatusPushes.LOOP_STATUS_OPCODE) {
                _state.value = _state.value.copy(
                    loopStatus = StatusPushes.decodeLoopStatus(frame.payload),
                    loopStatusAtMs = ev.timeMs,
                )
            }
            if (frame.opcode == StatusPushes.CGM_STATUS_OPCODE) {
                _state.value = _state.value.copy(
                    cgmStatus = StatusPushes.decodeCgmStatus(frame.payload),
                    cgmStatusAtMs = ev.timeMs,
                )
            }
            if (frame.opcode == 0x0200 && frame.payload.size >= 14) {
                val tok = (frame.payload[12].toInt() and 0xFF) or ((frame.payload[13].toInt() and 0xFF) shl 8)
                val flg = (frame.payload[0].toInt() and 0xFF) or ((frame.payload[1].toInt() and 0xFF) shl 8)
                val cnt = (frame.payload[8].toLong() and 0xFF) or ((frame.payload[9].toLong() and 0xFF) shl 8) or
                    ((frame.payload[10].toLong() and 0xFF) shl 16) or ((frame.payload[11].toLong() and 0xFF) shl 24)
                // bytes 8-11 are `currentTimeDate_UTC` (seconds since 2008-01-01) - the pump clock.
                // `statusCounter` carries the same value. Bytes 84-85 are the
                // pump's timezone offset (i16 LE, minutes), needed as part of the setTime value.
                _state.value = _state.value.copy(
                    statusToken = tok,
                    statusFlags = flg,
                    statusCounter = cnt,
                    pumpTimeUtcSeconds = cnt,
                    timeOffsetMinutes = SetTimePayload.offsetFromPumpStatus(frame.payload)
                        ?: _state.value.timeOffsetMinutes,
                    lastStatusAtMs = System.currentTimeMillis(),
                )
                recordHistory(frame.payload)
                // pumpStatus bytes 12..13 are `nextValidTherapyNumber`, NOT the message token.
                // Seed only the first command of a session from it; afterwards the token comes from
                // the previous response's tail (verified: a fill-volume command used the resetPrime
                // response tail b962 while status carried 6980 at the same instant).
                session.statusCount += 1
                // The therapy number must come from the pump's own status, always. A response tail is
                // NOT reliably the next therapy number: e.g. the bolus calculator answers
                // `therapyNumber | nextTherapyNumber | bolusID`, so its tail is the bolus ID. Trusting
                // that tail latched the chain onto 0x000C (a bolus id) while the pump's real next
                // therapy number was 0x6A7A, and every later therapy command NACKed.
                if (!session.inFlight) session.chainToken = tok
            }
            if (respondToStatus && StatusPushes.shouldAnswer(frame.opcode, answerOpcodes)) {
                // Answer the push with op+0x80, echoing its seq: see StatusPushes.shouldAnswer.
                scope.launch {
                    runCatching {
                        val reply = ch.buildFrame(frame.seq, frame.opcode + 0x80)
                        send(reply)
                    }
                }
            }
        } else {
            replies.offer(frame)
        }
    }

    private suspend fun send(frame: ByteArray): Long = sendMutex.withLock {
        val ch = session.channel ?: error("not armed")
        // The counter, not the state flow: a receive handler copying the whole state could hand back a
        // stale number (bench 2026-12-04, two frames sealed with one packet number, the pump dropped the link).
        val packet = packets.current()
        val wire = ch.seal(packet, frame)
        val cmdKey = keyFor("e5332018") ?: keyFor("e5332018")
        ble.write(cmdKey ?: "e5332018", wire, "pumplink-cmd", false)
        val next = packets.raise(packet + 1)
        _state.update { it.copy(nextPacket = maxOf(it.nextPacket, next)) }
        packet
    }

    /**
     * Send a therapy command (`therapyNumber(2) || value`) **once** and say what happened.
     *
     * There is NO automatic resend: a resend after a timeout or a NACK carries a fresh, valid therapy
     * number, so a command that was accepted but whose response was lost would execute twice (a bolus
     * is not protected by the pump). So:
     * - answer -> [TherapyOutcome.Accepted];
     * - NACK -> [TherapyOutcome.Nacked] with the pump's next therapy number (NACK bytes 4-5). The
     *   session token already follows it, so a caller may *deliberately* send again;
     * - timeout -> re-read status (and catch a late response) -> [TherapyOutcome.OutcomeUnknown].
     *
     * [therapyNumber] overrides the session's running number (e.g. a deliberate retry with a NACK's
     * next number). Refused without sending while the command path is held after a pump reboot, and for
     * `alarmReset` (0x0D00) unless status byte 90 = 1.
     */
    suspend fun sendTherapy(
        opcode: Int,
        value: ByteArray,
        timeoutMs: Long = 4000,
        therapyNumber: Int? = null,
    ): TherapyOutcome {
        val s = _state.value
        val name = ProtocolStatus.opcodeName(opcode)
        var tracked = false
        val outcome = when {
            session.channel == null -> TherapyOutcome.Failed(opcode, null, "not armed")
            opcode in RisGate.UNSUPPORTED -> TherapyOutcome.Failed(opcode, null, UNSUPPORTED_TEXT.format(opcode))
            opcode == ALARM_RESET_OPCODE && PumpReadiness.alarmResetRefusal(s) != null ->
                TherapyOutcome.Failed(opcode, null, PumpReadiness.alarmResetRefusal(s)!!)
            s.commandPath.blocksTherapy ->
                TherapyOutcome.Failed(opcode, null, "therapy command held: " + s.commandPath.label)
            // Held across send AND settle: no other command may run while this one's outcome is open.
            else -> commandMutex.withLock {
                // Re-checked under the lock: two callers queued on it must not both send.
                val now = _state.value
                val held = when {
                    now.commandPath.blocksTherapy -> "therapy command held: " + now.commandPath.label
                    opcode == ALARM_RESET_OPCODE ->
                        alarmResetGuard.refusal(System.currentTimeMillis(), now.resetCount)
                            ?: PumpReadiness.alarmResetRefusal(now)
                    else -> null
                }
                if (held != null) return@withLock TherapyOutcome.Failed(opcode, null, held)
                val act = activity.begin(name, opcode)
                tracked = true
                val seq = session.appSeq
                val o = TherapyCommandRunner.runOnce(
                    opcode = opcode,
                    value = value,
                    therapyNumber = therapyNumber ?: session.chainToken,
                    timeoutMs = timeoutMs,
                    send = { payload -> commandLocked(opcode, payload, timeoutMs, track = false, therapyPrefixed = true) },
                    evidence = { statusEvidence() },
                    settleAfterTimeout = { settleAfterTimeout(seq, opcode, maxOf(timeoutMs, SETTLE_MIN_MS)) },
                )
                // The first alarmReset restarts the pump: hold until the restart, and never send a second.
                if (opcode == ALARM_RESET_OPCODE && (o is TherapyOutcome.Accepted || o is TherapyOutcome.OutcomeUnknown)) {
                    onAlarmResetSent()
                }
                activity.end(act, activityResult(o), activityDetail(o))
                o
            }
        }
        val text = when (outcome) {
            is TherapyOutcome.Accepted -> "0x%04X accepted (0x%04X)%s".format(opcode, outcome.frame.opcode, if (outcome.late) " [late]" else "")
            is TherapyOutcome.Nacked -> outcome.description + if (outcome.late) " [late]" else ""
            is TherapyOutcome.OutcomeUnknown -> outcome.summary
            is TherapyOutcome.Failed -> "0x%04X not sent: %s".format(opcode, outcome.reason)
        }
        if (outcome is TherapyOutcome.OutcomeUnknown) {
            observer.marker(text)
            Timber.tag("PUMP").w(text)
        }
        _state.value = _state.value.copy(lastTherapyOutcome = text)
        if (outcome is TherapyOutcome.Failed && !tracked) {
            activity.note(name, opcode, CommandActivity.Result.NOT_SENT, outcome.reason)
        }
        reportTherapyFailure(name, outcome)
        // A command left unanswered: the path is not proven (alarmReset excepted: the pump restarts).
        if (outcome is TherapyOutcome.OutcomeUnknown && opcode != ALARM_RESET_OPCODE) onUnanswered(opcode, outcome.summary)
        return outcome
    }

    private fun activityResult(o: TherapyOutcome): CommandActivity.Result = when (o) {
        is TherapyOutcome.Accepted -> CommandActivity.Result.ACCEPTED
        is TherapyOutcome.Nacked -> CommandActivity.Result.REFUSED
        is TherapyOutcome.OutcomeUnknown -> CommandActivity.Result.NO_ANSWER
        is TherapyOutcome.Failed -> CommandActivity.Result.NOT_SENT
    }

    private fun activityDetail(o: TherapyOutcome): String = when (o) {
        is TherapyOutcome.Accepted -> if (o.late) "answered late" else ""
        is TherapyOutcome.Nacked -> FailureText.nackPlain(o.code, o.frame.payload)
        is TherapyOutcome.OutcomeUnknown -> "it may or may not have run; not resent"
        is TherapyOutcome.Failed -> o.reason
    }

    /** Raise the failure alert for a therapy command that did not go through (in plain words). */
    private fun reportTherapyFailure(name: String, o: TherapyOutcome) {
        when (o) {
            is TherapyOutcome.Accepted -> Unit
            is TherapyOutcome.Nacked -> activity.raise(
                CommandActivity.AlertKind.NACK,
                "Pump refused $name",
                FailureText.nackPlain(o.code, o.frame.payload),
                o.description,
                pumpMessage = o.code?.let { FailureText.pumpMessage(it) },
            )
            is TherapyOutcome.OutcomeUnknown -> activity.raise(
                CommandActivity.AlertKind.NO_ANSWER,
                "No answer to $name",
                if (o.opcode == ALARM_RESET_OPCODE) {
                    "No answer to the alarm reset; the pump is probably restarting. It was not resent. The app " +
                        "waits for the restart and then re-arms on the same link once."
                } else {
                    FailureText.noAnswer(name, therapy = true) + " The app checks the link and re-arms once if needed."
                },
                o.summary,
            )
            is TherapyOutcome.Failed ->
                activity.raise(CommandActivity.AlertKind.NOT_SENT, "$name was not sent", FailureText.appRefusal(o.reason), o.reason)
        }
    }

    /**
     * Back-compat wrapper over [sendTherapy] for callers that use `Result<Frame>`: an answer (accepted
     * or NACK) is a success with the frame; an unknown outcome is an [OutcomeUnknownException] failure.
     * Sends exactly once — see [sendTherapy].
     */
    suspend fun commandWithToken(
        opcode: Int,
        value: ByteArray,
        timeoutMs: Long = 4000,
        therapyNumber: Int? = null,
    ): Result<TwiistChannel.Frame> = sendTherapy(opcode, value, timeoutMs, therapyNumber).toResult()

    /**
     * `alarmReset` (0x0D00) with the therapy number (empty -> NACK 0x1403). Allowed only while status
     * byte 90 `alarmResetSupported` = 1. When accepted (0x0D80) the pump **reboots**: alarm cleared,
     * `resetCount` +1; the reboot is then detected and the session re-armed on this link automatically.
     * docs/driver/setup-and-recovery.md §6.2.
     */
    suspend fun alarmReset(timeoutMs: Long = 6000): TherapyOutcome =
        sendTherapy(ALARM_RESET_OPCODE, ByteArray(0), timeoutMs)

    private fun statusEvidence(): StatusEvidence? {
        val s = _state.value
        if (s.pumpState == null) return null
        return StatusEvidence(
            statusCount = session.statusCount,
            nextTherapyNumber = s.statusToken,
            latestTherapyEvent = s.latestTherapyEvent,
            normalBolusId = s.normalBolusId,
            basalRateUe2 = s.basalRateUe2,
            tempBasalRequestedMin = s.tempBasalDurationRequestedMin,
        )
    }

    /**
     * After a timeout: wait (bounded) for a fresh `pumpStatus`, and take a late response to the timed-out
     * command (`seq`/`opcode`) off the queue if it arrives meanwhile. Other queued non-status frames are
     * dropped and logged, so they cannot be handed to the next command as its answer. Runs under
     * [commandMutex] (from [sendTherapy]).
     */
    private suspend fun settleAfterTimeout(seq: Long, opcode: Int, windowMs: Long): TwiistChannel.Frame? {
        val start = session.statusCount
        val deadline = System.currentTimeMillis() + windowMs
        val request = InFlightRequest(seq, opcode, 0L)
        inFlightRequest = request // label a late answer as this command's in the observer
        try {
            while (System.currentTimeMillis() < deadline) {
                replies.pollReply(request)?.let { f ->
                    observer.marker("late answer to 0x%04X seq %d after its timeout: 0x%04X".format(opcode, seq, f.opcode))
                    return f
                }
                if (session.statusCount > start) return null
                kotlinx.coroutines.delay(50)
            }
            return null
        } finally {
            inFlightRequest = null
        }
    }

    /** Result of the registration-state probe (read-only stored-blob read on e5332027). */
    data class RegistrationProbe(
        /** Packet-255 status byte: 0x00 = stored blob present (registered), 0x09/0x0A = fresh, null = no end packet. */
        val statusCode: Int?,
        val dataPackets: Int,
        val dataBytes: Int,
        val state: PairingFlow.RegistrationState,
        val note: String,
    )

    /**
     * Detect the pump's registration state **read-only** by enabling the `e5332027` notify CCCD and
     * reading the stored replacement blob framing: the pump pushes numbered data packets then packet
     * 255 with a 1-byte status: `0x00` when a stored blob exists and `0x09`/`0x0A` (no data) on a
     * fresh pump, which must be registered with the official app first.
     * Sends no command and changes no pump state; leaves the CCCD as it found it.
     */
    suspend fun probeRegistration(timeoutMs: Long = 10_000): Result<RegistrationProbe> {
        val key = keyFor(ReplacementData.CHARACTERISTIC)
            ?: return Result.failure(
                IllegalStateException("characteristic ${ReplacementData.CHARACTERISTIC} not discovered (connect first)"),
            )
        while (replacementEvents.tryReceive().isSuccess) { /* drain stale packets */ }
        val alreadySubscribed = ble.subscribed.value.contains(key)
        if (!alreadySubscribed) ble.subscribe(key)
        var endSeen = false
        var status: Int? = null
        var dataPackets = 0
        var dataBytes = 0
        try {
            withTimeout(timeoutMs) {
                while (!endSeen) {
                    val value = replacementEvents.receive().value
                    val packet = ReplacementData.parseReadPacket(value) ?: continue
                    if (packet.number == 255) {
                        status = packet.data.firstOrNull()?.toInt()?.and(0xFF)
                        endSeen = true
                    } else {
                        dataPackets++
                        dataBytes += packet.data.size
                    }
                }
            }
        } catch (e: TimeoutCancellationException) {
            return Result.failure(
                IllegalStateException(
                    "registration probe timed out after ${timeoutMs} ms: no e5332027 push. The pump pushes the " +
                        "stored blob only over a bonded link in its setup/registration connection; reconnect and retry.",
                ),
            )
        } catch (e: Exception) {
            return Result.failure(e)
        } finally {
            if (!alreadySubscribed) ble.unsubscribe(key)
        }
        val state = PairingFlow.classifyRegistrationStatus(status)
        val note = when (state) {
            PairingFlow.RegistrationState.REGISTERED ->
                "stored blob present (status 0x00, $dataPackets data packets / $dataBytes bytes) - pump is already registered"
            PairingFlow.RegistrationState.FRESH ->
                "no stored blob (status 0x%02X) - fresh pump; register it with the official app first".format(status)
            PairingFlow.RegistrationState.UNKNOWN ->
                "unexpected status 0x%02X (%d data packets / %d bytes)".format(status, dataPackets, dataBytes)
            PairingFlow.RegistrationState.READ_FAILED -> "no packet-255 status received"
        }
        return Result.success(RegistrationProbe(status, dataPackets, dataBytes, state, note))
    }

    /**
     * Wait passively for the next decoded `pumpStatus` broadcast (or the timeout) and return the
     * current state. Used by the Setup screen's ~2 s live refresh: the pump pushes status by itself,
     * so this only waits for data that is already on its way — it sends no command and does not
     * affect delivery.
     */
    suspend fun awaitNextStatus(timeoutMs: Long = 2_000): State {
        val before = session.statusCount
        val deadline = System.currentTimeMillis() + timeoutMs
        while (session.statusCount == before && System.currentTimeMillis() < deadline) {
            kotlinx.coroutines.delay(50)
        }
        return _state.value
    }

    private fun le16(v: Int): ByteArray =
        byteArrayOf((v and 0xFF).toByte(), ((v shr 8) and 0xFF).toByte())

    /**
     * Human-readable readiness check for therapy/delivery commands: waits for a fresh status
     * broadcast and reports pumpState, alarms, alerts and notices. Mirrors the app, which checks
     * pump status before acting.
     */
    suspend fun readiness(): String = readinessDetail().verdict

    /**
     * Structured readiness after waiting (up to 6 s) for a fresh status: **can deliver** (`pumpState`
     * 0x0040 therapy-ready, no alarm, command path usable) vs **is delivering** (basal > 0). See
     * [PumpReadiness]. Replaces the old whole-value check (`pumpState == 123`), which called a pump
     * "ready" with basal stopped and treated alerts/notices as blockers.
     */
    suspend fun readinessDetail(): PumpReadiness {
        val before = session.statusCount
        val deadline = System.currentTimeMillis() + 6000
        while (session.statusCount == before && System.currentTimeMillis() < deadline) {
            kotlinx.coroutines.delay(100)
        }
        return PumpReadiness.evaluate(_state.value)
    }

    /** One decoded pump history record (see docs/driver/index.md). */
    data class PumpEvent(
        val eventId: Long,
        val type: Int,
        val size: Int,
        val logfile: Int,
        /** Seconds since 2008-01-01 (pump epoch). */
        val timestamp: Long,
        val timeOffsetMinutes: Int,
        val resetCount: Int,
        val data: ByteArray,
    )

    /**
     * Read one pump history event: getLogRecord (0x0502) with `logfileNumber(u16) + eventID(u32)`.
     * Response payload: `type u16 | size u8 | logfile u8 | eventID u32 | timestamp u32 | offset i16 |
     * resetCount u16 | data[size]`. Verified live 2026-11-30.
     */
    suspend fun readEvent(eventId: Long, logfile: Int = 0, timeoutMs: Long = 4000): Result<PumpEvent> {
        fun le16(v: Int) = byteArrayOf((v and 0xFF).toByte(), ((v shr 8) and 0xFF).toByte())
        val payload = le16(logfile) + byteArrayOf(
            (eventId and 0xFF).toByte(),
            ((eventId shr 8) and 0xFF).toByte(),
            ((eventId shr 16) and 0xFF).toByte(),
            ((eventId shr 24) and 0xFF).toByte(),
        )
        return command(0x0502, payload, timeoutMs).mapCatching { f ->
            val p = f.payload
            require(p.size >= 16) { "short event payload (${p.size} bytes)" }
            fun u16(i: Int) = (p[i].toInt() and 0xFF) or ((p[i + 1].toInt() and 0xFF) shl 8)
            fun u32(i: Int) = (p[i].toLong() and 0xFF) or ((p[i + 1].toLong() and 0xFF) shl 8) or
                ((p[i + 2].toLong() and 0xFF) shl 16) or ((p[i + 3].toLong() and 0xFF) shl 24)
            val size = p[2].toInt() and 0xFF
            PumpEvent(
                type = u16(0),
                size = size,
                logfile = p[3].toInt() and 0xFF,
                eventId = u32(4),
                timestamp = u32(8),
                timeOffsetMinutes = u16(12).toShort().toInt(),
                resetCount = u16(14),
                data = p.copyOfRange(16, minOf(p.size, 16 + size)),
            )
        }
    }

    // ---- setTime (0x800B) ---------------------------------------------------------------------

    /** Result of a clock sync: the value sent and what the pump's next status broadcast reported. */
    data class TimeSync(
        val targetPumpSeconds: Long,
        val targetUtc: String,
        val timeZoneOffsetMinutes: Int,
        val oldPumpSeconds: Long?,
        val oldUtc: String?,
        val newPumpSeconds: Long?,
        val newUtc: String?,
        val responseOpcode: Int,
        val payloadSentHex: String,
        val responsePayloadHex: String,
    ) {
        /** Target minus what the pump reported after the write; 0 means the clock took the value. */
        val residualSeconds: Long? get() = newPumpSeconds?.let { targetPumpSeconds - it }
    }

    /**
     * `setTime` (0x800B): send `u32 LE` seconds since 2008-01-01 UTC **plus the i16 LE timezone offset**
     * as a Therapy command (6-byte value -> 8-byte payload with the therapy prefix), then check the
     * pump's next `pumpStatus` (bytes 8-11) instead of trusting the acknowledgement.
     *
     * The 4-byte time-only payload is rejected with NACK 0x1403 invalid message length (measured live
     * 2026-11-30); the pump's own stored tz offset is used when a status has been decoded.
     */
    suspend fun setTime(nowMs: Long = System.currentTimeMillis(), timeoutMs: Long = 6000): Result<TimeSync> {
        if (session.channel == null) return Result.failure(IllegalStateException("not armed"))
        val targetPump = SetTimePayload.hostMillisToPumpSeconds(nowMs)
        val offset = _state.value.timeOffsetMinutes ?: SetTimePayload.hostOffsetMinutes(nowMs)
        val payload = SetTimePayload.buildValue(targetPump, offset)
        val oldPump = _state.value.pumpTimeUtcSeconds
        val before = session.statusCount
        val frame = commandWithToken(SetTimePayload.OPCODE, payload, timeoutMs)
            .getOrElse { return Result.failure(it) }
        if (frame.opcode == 0xFF80) {
            return Result.failure(
                IllegalStateException("pump refused setTime: " + ProtocolStatus.describeNack(frame.payload)),
            )
        }
        // Only a *fresh* broadcast proves the clock moved; a status already in flight can still carry
        // the old value and would make a successful sync look wrong.
        val deadline = System.currentTimeMillis() + timeoutMs
        while (session.statusCount == before && System.currentTimeMillis() < deadline) {
            kotlinx.coroutines.delay(50)
        }
        val fresh = session.statusCount != before
        val newPump = if (fresh) _state.value.pumpTimeUtcSeconds else null
        return Result.success(
            TimeSync(
                targetPumpSeconds = targetPump,
                targetUtc = SetTimePayload.utcIso(targetPump),
                timeZoneOffsetMinutes = offset,
                oldPumpSeconds = oldPump,
                oldUtc = oldPump?.let { SetTimePayload.utcIso(it) },
                newPumpSeconds = newPump,
                newUtc = newPump?.let { SetTimePayload.utcIso(it) },
                responseOpcode = frame.opcode,
                payloadSentHex = _state.value.lastPayloadSent ?: payload.toHex(),
                responsePayloadHex = frame.payload.toHex(),
            ),
        )
    }

    // ---- Temporary basal (0x8102 absolute / 0x8101 percent / 0x8104 stop) ----------------------

    /**
     * One temp-basal command and what the pump's next status broadcast showed.
     *
     * "Succeeded" only means the pump answered with the matching response opcode; the effect is
     * reported separately in [observed] (decoded from a *fresh* `pumpStatus`, never assumed from the
     * acknowledgement). [observedInNextStatus] says whether that fresh broadcast was seen in time.
     */
    data class TempBasalCommand(
        val sentOpcode: Int,
        val responseOpcode: Int,
        val responsePayloadHex: String,
        val payloadSentHex: String?,
        /** Requested absolute rate in 0.01 U/h (absolute `0x8102` only). */
        val rateUe2PerHour: Int? = null,
        /** Requested percent (`0x8101` only). */
        val modifierPercent: Int? = null,
        val durationMinutes: Int? = null,
        val observed: TempBasalStatus? = null,
        val observedInNextStatus: Boolean = false,
    ) {
        /** True when the fresh status shows the temp basal this command asked for. */
        val confirmed: Boolean
            get() = when {
                sentOpcode == TempBasalPayload.OPCODE_STOP_TEMP ->
                    observedInNextStatus && observed?.active == false && observed.requestedMinutes == 0
                rateUe2PerHour != null ->
                    observedInNextStatus && observed?.active == true &&
                        observed.basalRateUe2 == rateUe2PerHour &&
                        observed.requestedMinutes == durationMinutes
                modifierPercent != null ->
                    observedInNextStatus && observed?.active == true &&
                        observed.modifierPercent == modifierPercent &&
                        observed.requestedMinutes == durationMinutes
                else -> false
            }
    }

    /**
     * Set an **absolute** temporary basal (`0x8102 temporaryOverrideBasal`): `token || rate || minutes`,
     * rate in 0.01 U/h and duration in minutes.
     *
     * Verified live 2026-11-30 on the bench pump: answered `0x8182` and the next `pumpStatus` showed
     * the requested rate in bytes 42-43, the duration in 46-51 and `tempBasalModifier_percent = 0`.
     * The pump accepts 0 or 10..2200 (0.00 or 0.10-22.00 U/h) and 30..1440 minutes (NACK `0x13EE`
     * outside); it refuses a second command while one is running (NACK `0x13ED`) — cancel first.
     *
     * The method does **not** send `verifyTherapySettings`: measured live, delivery commands are
     * accepted in a fresh session without it once the pump's configuration is complete. A pump that
     * was battery-reset refuses delivery with NACK `0x13ED` until its settings have been re-announced
     * (the pump reports `configurationState = 0x0000` instead of `0x1FFF`); the caller should surface
     * that as "prepare/settings" guidance instead of retrying blindly.
     */
    suspend fun setTempBasal(
        rateUe2PerHour: Int,
        durationMinutes: Int,
        timeoutMs: Long = 6000,
    ): Result<TempBasalCommand> {
        val value = try {
            TempBasalPayload.overrideValue(rateUe2PerHour, durationMinutes)
        } catch (e: IllegalArgumentException) {
            return Result.failure(e)
        }
        return sendTempBasal(
            opcode = TempBasalPayload.OPCODE_TEMP_OVERRIDE,
            expectedResponse = TempBasalPayload.RESPONSE_TEMP_OVERRIDE,
            value = value,
            rateUe2PerHour = rateUe2PerHour,
            modifierPercent = null,
            durationMinutes = durationMinutes,
            timeoutMs = timeoutMs,
        )
    }

    /**
     * Set a **percent** temporary basal (`0x8101 temporaryModifyBasal`): percent of the programmed
     * basal pattern for the duration. Verified live 2026-11-30 (50 % for 30 min answered `0x8181`,
     * status showed basalRate = 50 % of the pattern and `tempBasalModifier_percent = 50`).
     *
     * Prefer [setTempBasal] (absolute) for a driver: a percent form needs the programmed rate, which
     * the pump's temp-basal status does not report once an override is running.
     */
    suspend fun setTempBasalPercent(
        percent: Int,
        durationMinutes: Int,
        timeoutMs: Long = 6000,
    ): Result<TempBasalCommand> {
        val value = try {
            TempBasalPayload.modifyValue(percent, durationMinutes)
        } catch (e: IllegalArgumentException) {
            return Result.failure(e)
        }
        return sendTempBasal(
            opcode = TempBasalPayload.OPCODE_TEMP_MODIFY,
            expectedResponse = TempBasalPayload.RESPONSE_TEMP_MODIFY,
            value = value,
            rateUe2PerHour = null,
            modifierPercent = percent,
            durationMinutes = durationMinutes,
            timeoutMs = timeoutMs,
        )
    }

    /**
     * Cancel a running temp basal (`0x8104 stopTempBasal`, token only). Verified live 2026-11-30 on
     * both forms: answered `0x8184` and the next status cleared bytes 46-51 and returned the basal rate
     * to the programmed pattern. The pump accepts the stop even when no temp basal is running.
     */
    suspend fun stopTempBasal(timeoutMs: Long = 6000): Result<TempBasalCommand> =
        sendTempBasal(
            opcode = TempBasalPayload.OPCODE_STOP_TEMP,
            expectedResponse = TempBasalPayload.RESPONSE_STOP_TEMP,
            value = ByteArray(0),
            rateUe2PerHour = null,
            modifierPercent = null,
            durationMinutes = null,
            timeoutMs = timeoutMs,
        )

    private suspend fun sendTempBasal(
        opcode: Int,
        expectedResponse: Int,
        value: ByteArray,
        rateUe2PerHour: Int?,
        modifierPercent: Int?,
        durationMinutes: Int?,
        timeoutMs: Long,
    ): Result<TempBasalCommand> {
        if (!_state.value.armed) {
            return Result.failure(
                IllegalStateException("session is not armed - connect and arm the pump first (POST /pump/arm)"),
            )
        }
        // The pump's own closed loop can dose on its own; do not layer a temp basal on top of it. A stop is never refused.
        if (_state.value.closedLoopEnabled == true && opcode != TempBasalPayload.OPCODE_STOP_TEMP) {
            return Result.failure(
                IllegalStateException(
                    "the pump's closed loop is ENABLED (pumpStatus byte 44 = 0) - it can dose on its own; " +
                        "turn the pump loop off (setClosedLoop 0x8009 value 00) and retry",
                ),
            )
        }
        val beforeStatus = session.statusCount
        val frame = commandWithToken(opcode, value, timeoutMs)
            .getOrElse { return Result.failure(it) }
        if (frame.opcode == 0xFF80) {
            val nack = ProtocolStatus.describeNack(frame.payload)
            val guidance = when {
                // Battery-reset pump: delivery is refused until the therapy configuration is re-announced.
                frame.payload.size >= 4 &&
                    ((frame.payload[2].toInt() and 0xFF) or ((frame.payload[3].toInt() and 0xFF) shl 8)) == 0x13ED ->
                    " (not valid in this state: seen whenever the pump configuration is incomplete, " +
                        "e.g. after a battery reset with configurationState 0x0000 - re-announce the therapy " +
                        "settings / verify 0x800F first; also returned when a temp basal is already running)"
                frame.payload.size >= 4 &&
                    ((frame.payload[2].toInt() and 0xFF) or ((frame.payload[3].toInt() and 0xFF) shl 8)) == 0x13EE ->
                    " (rate/duration outside the measured pump limits: 0 or 0.10-22.00 U/h, 30-1440 minutes)"
                else -> ""
            }
            return Result.failure(IllegalStateException(nack + guidance))
        }
        // Wait for a *fresh* broadcast so the reported effect is measured, not assumed.
        val deadline = System.currentTimeMillis() + timeoutMs
        while (session.statusCount == beforeStatus && System.currentTimeMillis() < deadline) {
            kotlinx.coroutines.delay(50)
        }
        val fresh = session.statusCount != beforeStatus
        val s = _state.value
        val observed = if (fresh) {
            TempBasalStatus(
                basalRateUe2 = s.basalRateUe2 ?: 0,
                requestedMinutes = s.tempBasalDurationRequestedMin ?: 0,
                remainingMinutes = s.tempBasalDurationRemainingMin ?: 0,
                modifierPercent = s.tempBasalModifierPercent ?: 0,
                netBasalRatePercent = s.netBasalRatePercent ?: 0,
                netBasalRateUe2PerHour = s.netBasalRateUe2PerHour ?: 0,
            )
        } else {
            null
        }
        return Result.success(
            TempBasalCommand(
                sentOpcode = opcode,
                responseOpcode = frame.opcode,
                responsePayloadHex = frame.payload.toHex(),
                payloadSentHex = _state.value.lastPayloadSent,
                rateUe2PerHour = rateUe2PerHour,
                modifierPercent = modifierPercent,
                durationMinutes = durationMinutes,
                observed = observed,
                observedInNextStatus = fresh,
            ),
        )
    }

    // ---- Replacement / provisioning blob (e5332027) -------------------------------------------

    data class ChunkWrite(val index: Int, val size: Int, val echoedHex: String, val echoedBytes: Int)

    data class ReplacementWrite(
        val size: Int,
        val sha256: String,
        val chunks: List<ChunkWrite>,
        val mtu: Int?,
        /** Pump finalisation ack (0xFF expected); null if none arrived. */
        val responseCode: Int? = null,
        /** 0 = the pump accepted the blob; non-zero (e.g. 1 = FF01) = flagged / not accepted. Null if none. */
        val transferResult: Int? = null,
        /** True only on FF00. **A chunk write "Sent" is only a GATT transfer; `adopted` is the real signal.** */
        val adopted: Boolean? = null,
        val ackHex: String? = null,
        val ackNote: String? = null,
        /** A standalone `FF|status` with a non-zero status in the write window: the pump flagged the write. */
        val rejected: Boolean? = null,
        /** Every standalone FF code seen in the write window, in order (e.g. `["FF01"]`). */
        val ackCodes: List<String> = emptyList(),
        /** Data packets of record pushes the pump sent during the write (their terminators are not the ack). */
        val pushPackets: Int = 0,
    )

    /**
     * A readback attempt. `readable=false` is the expected outcome on current firmware: the pump
     * refuses a plain GATT read of e5332027, and this surfaces that instead of looking like a bug.
     */
    data class ReadbackAttempt(
        val readable: Boolean,
        val hex: String?,
        val bytes: Int?,
        val error: String?,
        val explanation: String,
    )

    /**
     * Write one replacement blob to `e5332027`, echoing each write result. The blob is 608-610
     * bytes (538-byte info + a 70-72-byte DER ECDSA P-256 signature), sent with its CRC32 as
     * packet-numbered writes [ReplacementData.framedChunks] (609 -> 244/244/128, 608 -> 244/244/127,
     * 610 -> 244/244/129).
     *
     * Requires an armed session (and therefore MTU 247, which [arm] enforces) - the pump only
     * accepts provisioning data on an authenticated channel.
     *
     * SAFETY: do not call this against a pump in use. A wrong/foreign/stale blob can de-provision
     * the unit and force a re-pair/re-registration.
     */
    suspend fun writeReplacement(
        blob: ByteArray,
        withResponse: Boolean = true,
        awaitAckMs: Long = 6_000,
        allowUnarmed: Boolean = false,
    ): Result<ReplacementWrite> {
        // Registration writes the blob in PAIRING MODE, before arming: the write runs on the
        // pairing/registration connection, not an armed session (all three packets are written before
        // the AES key is set). The armed path is kept for the bench; the pairing-mode path is the
        // registration's. The chunk write op is identical either way (WriteWithResponse to e5332027).
        if (session.channel == null && !allowUnarmed) {
            return Result.failure(
                IllegalStateException("not armed - replacement data needs an armed session (POST /pump/arm first), " +
                    "or pass unarmed=true for the pairing-mode write path"),
            )
        }
        // A 243-byte chunk needs MTU 247; unarmed the default MTU is 23. Fail loudly rather than send
        // truncated chunks (POST /mtu?value=247 first).
        if (allowUnarmed && (ble.status.value.mtu ?: 0) < 247) {
            return Result.failure(
                IllegalStateException("pairing-mode write needs MTU 247 (current ${ble.status.value.mtu}); " +
                    "request it with POST /mtu?value=247 before writing"),
            )
        }
        // Packet-numbered write chunks: `[n | up to 243 data]`, n from 1 (see ReplacementData.framedChunks).
        val chunks = runCatching { ReplacementData.framedChunks(blob) }.getOrElse { return Result.failure(it) }
        val key = keyFor(ReplacementData.CHARACTERISTIC)
            ?: return Result.failure(
                IllegalStateException("characteristic ${ReplacementData.CHARACTERISTIC} not discovered (GATT not ready)"),
            )
        // Enable the e5332027 notify CCCD BEFORE writing so the pump's finalisation ack
        // (FF 00 accepted, FF 01 bad signature, FF 02 failed the transfer check) is not missed.
        val captureAck = awaitAckMs > 0
        val alreadySubscribed = ble.subscribed.value.contains(key)
        if (captureAck && !alreadySubscribed) ble.subscribe(key)
        if (captureAck) while (replacementEvents.tryReceive().isSuccess) { /* drain stale */ }
        val written = mutableListOf<ChunkWrite>()
        chunks.forEachIndexed { index, chunk ->
            when (val r = ble.write(key, chunk, "replacement-chunk-${index + 1}/${chunks.size}", withResponse)) {
                is com.infusionset.twiistoff.ble.WriteResult.Sent ->
                    written.add(ChunkWrite(index + 1, chunk.size, r.echoed.toHex(), r.echoed.size))
                is com.infusionset.twiistoff.ble.WriteResult.Failed -> {
                    if (captureAck && !alreadySubscribed) ble.unsubscribe(key)
                    return Result.failure(
                        IllegalStateException(
                            "chunk ${index + 1}/${chunks.size} failed after ${written.size} chunk(s) were " +
                                "accepted: ${r.error}. The pump may hold a PARTIAL blob - review before retrying.",
                        ),
                    )
                }
            }
        }
        // Capture the pump's verdict: 2-byte FF|status notifications, classified by sequence so the
        // terminator of a record push that arrives mid-write is not mistaken for the ack (2026-12-04).
        var ackWindow = ReplacementData.AckWindow(emptyList(), 0, null, false, false)
        var ackNote: String? = null
        if (captureAck) {
            try {
                ackWindow = ReplacementData.classifyWriteWindow(collectWriteWindow(awaitAckMs))
            } catch (e: Exception) {
                ackNote = "finalisation-ack capture error: ${e.message}"
            } finally {
                if (!alreadySubscribed) ble.unsubscribe(key)
            }
            val a = ackWindow.ack
            if (ackNote == null) {
                ackNote = when {
                    ackWindow.rejected -> "${a?.hex ?: "FF??"} - pump did NOT accept the blob (transferResult != 0)"
                    a != null -> "${a.hex} - pump ACCEPTED the transfer (adoption still needs the readback)"
                    ackWindow.pushPackets > 0 ->
                        "no standalone FF ack; only ${ackWindow.pushPackets} record-push packet(s) - verdict UNCONFIRMED"
                    else -> "no FF finalisation ack within ${awaitAckMs} ms - the GATT transfer completed but the " +
                        "pump's verdict is UNCONFIRMED"
                }
            }
        }
        val sha = ReplacementData.sha256Hex(blob)
        _state.value = _state.value.copy(lastReplacementSize = blob.size, lastReplacementSha256 = sha)
        return Result.success(
            ReplacementWrite(
                size = blob.size,
                sha256 = sha,
                chunks = written,
                mtu = ble.status.value.mtu,
                responseCode = ackWindow.ack?.responseCode,
                transferResult = ackWindow.ack?.transferResult,
                adopted = ackWindow.ack?.adopted,
                ackHex = ackWindow.ack?.hex,
                ackNote = ackNote,
                rejected = ackWindow.rejected,
                ackCodes = ackWindow.notes.filter { it.kind == ReplacementData.Note.Kind.ACK }.map { it.hex },
                pushPackets = ackWindow.pushPackets,
            ),
        )
    }

    /**
     * Collect the `e5332027` notifications that belong to the write window. Stops once the pump's
     * verdict is in (a standalone FF packet) plus a short quiet grace, so a late contradicting FF
     * (a `FF01` after a push terminator) is still captured.
     */
    private suspend fun collectWriteWindow(timeoutMs: Long, quietAfterAckMs: Long = 300): List<ByteArray> {
        val values = mutableListOf<ByteArray>()
        val start = System.currentTimeMillis()
        var ackAt = 0L
        while (true) {
            val now = System.currentTimeMillis()
            val elapsed = now - start
            if (elapsed >= timeoutMs) break
            if (ackAt != 0L && now - ackAt >= quietAfterAckMs) break
            val wait = minOf(150L, timeoutMs - elapsed).coerceAtLeast(1L)
            val ev = withTimeoutOrNull(wait) { replacementEvents.receive() } ?: continue
            values += ev.value
            if (ackAt == 0L && ReplacementData.classifyWriteWindow(values).ack != null) {
                ackAt = System.currentTimeMillis()
            }
        }
        return values
    }

    private suspend fun awaitSubscribed(key: String, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (ble.subscribed.value.contains(key)) return true
            delay(50)
        }
        return false
    }

    /** One whole pairing-mode registration sequence and what the pump said at each step. */
    data class RegistrationHandshake(
        val sriHex: String?,
        val blobBefore: ReplacementReadback,
        val pauseMs: Long,
        val write: ReplacementWrite,
        val blobAfter: ReplacementReadback,
        val adopted: Boolean,
        val verdict: String,
    )

    /**
     * The pump's registration sequence in one controlled function, on the **unarmed
     * pairing-mode** connection: read SRI → read the stored blob → pause (where a registration's cloud
     * call sits) → write the blob → read it back.
     *
     * Unlike composing the individual routes, this enables the `e5332027` notify CCCD **once** and
     * keeps it for the whole sequence, waits for it before the first chunk,
     * and classifies the write window by sequence, so a record push's `FF00` terminator is not taken
     * as the ack. Nothing external — no screen press, no REST round-trip — sits between the steps.
     */
    suspend fun performRegistrationHandshake(
        blob: ByteArray,
        pauseMs: Long = 0,
        readbackTimeoutMs: Long = 15_000,
        ackTimeoutMs: Long = 6_000,
    ): Result<RegistrationHandshake> {
        if (ble.status.value.state != LinkState.CONNECTED) {
            return Result.failure(IllegalStateException("not connected to the pump"))
        }
        // The registration sequence must not start on a half-finished bond: Android can report BONDED
        // before its BONDED broadcast (2.2 s apart on 2026-12-04), and the sequence belongs after a
        // settled bond. Waiting here is the difference between "registration write" and "readback traffic"
        // as far as the pump is concerned.
        if (!ble.bond.awaitBonded(20_000)) {
            return Result.failure(
                IllegalStateException(
                    "the pump link is not fully bonded yet (Android has not reported BONDED for this bond); " +
                        "wait for the bond to settle, then run the handshake again",
                ),
            )
        }
        if (session.channel != null) {
            return Result.failure(
                IllegalStateException(
                    "the handshake runs on the unarmed pairing-mode connection; disconnect and re-enter " +
                        "the pump's pairing window first",
                ),
            )
        }
        if ((ble.status.value.mtu ?: 0) < 247) {
            return Result.failure(IllegalStateException("needs MTU 247 (current ${ble.status.value.mtu})"))
        }
        val key = keyFor(ReplacementData.CHARACTERISTIC)
            ?: return Result.failure(
                IllegalStateException("characteristic ${ReplacementData.CHARACTERISTIC} not discovered (GATT not ready)"),
            )
        val wasSubscribed = ble.subscribed.value.contains(key)
        if (!wasSubscribed) ble.subscribe(key)
        if (!awaitSubscribed(key, 5_000)) {
            if (!wasSubscribed) ble.unsubscribe(key)
            return Result.failure(IllegalStateException("the ${ReplacementData.CHARACTERISTIC} notify CCCD did not enable"))
        }
        try {
            val sri = keyFor("e5332026")?.let { k -> ble.read(k).getOrNull() }
            // The SRI read above is step 1; the readback must not repeat it.
            val before = readReplacementBlob(timeoutMs = readbackTimeoutMs, readSriFirst = false)
                .getOrElse { return Result.failure(it) }
            if (pauseMs > 0) delay(pauseMs) // opt-in only; the pump's sequence is state-driven
            val write = writeReplacement(blob, allowUnarmed = true, awaitAckMs = ackTimeoutMs)
                .getOrElse { return Result.failure(it) }
            val after = readReplacementBlob(timeoutMs = readbackTimeoutMs, readSriFirst = false)
                .getOrElse { return Result.failure(it) }
            val adopted = after.sha256 == write.sha256
            val verdict = when {
                write.rejected == true ->
                    "REJECTED ${write.ackCodes.joinToString(",")} - the pump flagged the write"
                adopted -> "ADOPTED - the stored record is the blob just written"
                write.adopted == true -> "NOT ADOPTED - FF00 ack but the stored record is unchanged"
                else -> "UNCONFIRMED - no standalone FF ack"
            }
            return Result.success(
                RegistrationHandshake(
                    sriHex = sri?.toHex(),
                    blobBefore = before,
                    pauseMs = pauseMs,
                    write = write,
                    blobAfter = after,
                    adopted = adopted,
                    verdict = verdict,
                ),
            )
        } finally {
            if (!wasSubscribed) ble.unsubscribe(key)
        }
    }

    /** Result of reassembling the pump's stored replacement blob from e5332027 notifications. */
    data class ReplacementReadback(
        val bytes: Int,
        val sha256: String,
        val hex: String,
        val chunkSizes: List<Int>,
        val statusCode: Int?,
        val statusSeen: Boolean,
        /** True when the packets were contiguous and the total is a complete 608-610-byte record. */
        val complete: Boolean,
        val missingPackets: List<Int>,
        val expectedSha256: String?,
        val matchesExpected: Boolean?,
        /** Comparison against the blob this session last wrote; null when nothing was written. */
        val matchesLastWrite: Boolean?,
        val expirationUtc: String?,
        val signatureBytes: Int,
        val derSignatureOk: Boolean,
    ) {
        /** True when the pump reports success for the read transaction (status byte 0). */
        val statusOk: Boolean get() = statusCode == 0
    }

    /**
     * Read the pump's **stored** replacement blob. A plain GATT read of `e5332027` is refused, but
     * enabling that characteristic's notify CCCD makes the pump push it as
     * `[packetNum(1 byte) | up to 243 bytes data]`, packets 1..N, then packet 255 with a 1-byte
     * status (`0` = success). This readback path is read-only.
     *
     * The pump is left subscribed exactly as it was: a temporary CCCD mount is removed afterwards.
     */
    suspend fun readReplacementBlob(
        expectedSha256: String? = null,
        timeoutMs: Long = 15_000,
        triggerHex: String? = "00",
        /** Read e5332026 first (the pump's readback trigger needs it). Callers that already read it pass false. */
        readSriFirst: Boolean = true,
    ): Result<ReplacementReadback> {
        val key = keyFor(ReplacementData.CHARACTERISTIC)
            ?: return Result.failure(
                IllegalStateException("characteristic ${ReplacementData.CHARACTERISTIC} not discovered (not connected / GATT not ready)"),
            )
        // Drop anything left from an earlier attempt so packet numbers cannot mix.
        while (replacementEvents.tryReceive().isSuccess) { /* drain */ }
        val alreadySubscribed = ble.subscribed.value.contains(key)
        if (!alreadySubscribed) ble.subscribe(key)
        // TRIGGER: the readback is NOT a GATT read - e5332027 refuses reads. It is a
        // WRITE-WITHOUT-RESPONSE to e5332027, issued after the SRI read (e5332026) and after enabling
        // the e5332027 notify CCCD. The pump then streams the stored blob over notify. A plain
        // notify+read never triggered it on the bench (even on a fresh encrypted bond); the
        // write is the missing step: `00` (packet 0) written without response. `triggerHex` stays
        // overridable for the bench (null = skip the write, "" = empty write).
        // State, not timing: the CCCD is awaited above, the SRI read is the app's step order, and the
        // terminator (packet 255) ends the read. No settle delays.
        if (readSriFirst) {
            keyFor("e5332026")?.let { sriKey -> runCatching { ble.read(sriKey) } }
        }
        if (triggerHex != null) {
            val payload = runCatching { hex(triggerHex) }.getOrDefault(ByteArray(0))
            // write-without-response: does not block on an ATT response.
            runCatching { ble.write(key, payload, "readback-trigger", withResponse = false) }
        } else {
            runCatching { ble.read(key) }   // fallback: the old trigger-read behaviour
        }
        val raw = mutableListOf<ByteArray>()
        var endSeen = false
        try {
            withTimeout(timeoutMs) {
                while (!endSeen) {
                    val value = replacementEvents.receive().value
                    if (value.isEmpty()) continue
                    raw.add(value)
                    // Packet 255 terminates the transfer and carries a 1-byte status.
                    if (ReplacementData.parseReadPacket(value)?.number == 255) endSeen = true
                }
            }
        } catch (e: TimeoutCancellationException) {
            return Result.failure(
                IllegalStateException(
                    "no replacement-data push within ${timeoutMs} ms after enabling notify AND issuing " +
                        "the trigger read on ${ReplacementData.CHARACTERISTIC} (received ${raw.size} " +
                        "notification(s)). Needs a fresh encrypted bond; if still empty the trigger may " +
                        "differ (read SRI e5332026 first, or a registration-window gate).",
                ),
            )
        } catch (e: Exception) {
            return Result.failure(e)
        } finally {
            if (!alreadySubscribed) ble.unsubscribe(key)
        }
        val reassembled = ReplacementData.reassemble(raw.toList())
        val summary = ReplacementData.describeReadback(reassembled)
            ?: return Result.failure(
                IllegalStateException(
                    "pump sent ${raw.size} notification(s) but no blob data packets " +
                        "(end status=${reassembled.statusCode}); nothing to verify",
                ),
            )
        val lastWrite = _state.value.lastReplacementSha256
        return Result.success(
            ReplacementReadback(
                bytes = summary.bytes,
                sha256 = summary.sha256,
                hex = summary.hex,
                chunkSizes = summary.chunkSizes,
                statusCode = summary.statusCode,
                statusSeen = reassembled.statusSeen,
                complete = summary.complete,
                missingPackets = summary.missingPackets,
                expectedSha256 = expectedSha256,
                matchesExpected = expectedSha256?.let { it.equals(summary.sha256, ignoreCase = true) },
                matchesLastWrite = lastWrite?.let { it.equals(summary.sha256, ignoreCase = true) },
                expirationUtc = summary.expirationUtc,
                signatureBytes = summary.signatureBytes,
                derSignatureOk = summary.derSignatureOk,
            ),
        )
    }

    /**
     * Diagnostic only: a plain GATT read of `e5332027`, which the pump refuses. Kept for the
     * `?gatt=true` REST mode so the refusal can be shown verbatim; real readback is
     * [readReplacementBlob].
     */
    suspend fun gattReadReplacement(): Result<ReadbackAttempt> {
        val key = keyFor(ReplacementData.CHARACTERISTIC)
            ?: return Result.failure(
                IllegalStateException("characteristic ${ReplacementData.CHARACTERISTIC} not discovered (GATT not ready)"),
            )
        val explanation = "The pump refuses a plain GATT read of ${ReplacementData.CHARACTERISTIC} " +
            "(write/notify only). Read the stored blob through notifications instead - that is what " +
            "GET /pump/replacement/readback implements."
        return Result.success(
            ble.read(key).fold(
                onSuccess = { ReadbackAttempt(true, it.toHex(), it.size, null, "GATT read unexpectedly succeeded") },
                onFailure = { e -> ReadbackAttempt(false, null, null, e.message ?: "read failed", explanation) },
            ),
        )
    }

    // ---- Raw pre-sealed wire frame / counter replay (transport experiment) --------------------

    /** One verbatim write of sealed wire bytes, with whatever could be decoded for the log. */
    data class RawWire(
        val bytes: Int,
        val hex: String,
        val packet: Long?,
        val decrypted: Boolean,
        val opcode: Int?,
        val opcodeName: String?,
        val seq: Long?,
        val payloadHex: String?,
        val authOk: Boolean?,
        val crcOk: Boolean?,
        val wroteWithResponse: Boolean,
        val counterAdvanced: Boolean,
        val note: String,
    )

    /**
     * Write already-sealed wire bytes (`LE64(packet) || AES-CCM(frame)`) verbatim to `e5332018`.
     *
     * This is the transport/counter-replay experiment path: nothing is re-sealed, so counter-replay /
     * forged-frame behaviour can be reproduced from the phone. The bytes are decrypted with the current
     * session keys when possible purely to report the decoded opcode; a blob that does not decrypt
     * is still written (that is a legitimate experiment).
     *
     * Requires an armed session and refuses more than [RawWireBytes.MAX_BYTES] bytes. The internal
     * packet counter only advances when the frame used exactly the next expected packet number; a
     * replayed old counter must not move the live chain.
     */
    suspend fun rawWire(hexText: String, withResponse: Boolean = false): Result<RawWire> {
        if (session.channel == null) {
            return Result.failure(
                IllegalStateException("not armed - raw wire bytes are sealed with the session keys; POST /pump/arm first"),
            )
        }
        val wire = RawWireBytes.parse(hexText)
        RawWireBytes.rejectReason(wire)?.let { return Result.failure(IllegalArgumentException(it)) }
        val bytes = wire!!
        val ch = session.channel!!
        val plain = ch.open(bytes)
        val frame = plain?.let { ch.parse(it) }
        val packet = if (frame != null) ch.packetOf(bytes) else null
        val key = keyFor(RawWireBytes.COMMAND_CHARACTERISTIC)
            ?: return Result.failure(IllegalStateException("command characteristic e5332018 not discovered"))
        when (val r = ble.write(key, bytes, "raw-wire", withResponse)) {
            is com.infusionset.twiistoff.ble.WriteResult.Failed ->
                return Result.failure(IllegalStateException(r.error))
            is com.infusionset.twiistoff.ble.WriteResult.Sent -> Unit
        }
        val expectedPacket = packets.current()
        val advanced = packet != null && packet == expectedPacket
        if (advanced) {
            val next = packets.raise(packet!! + 1)
            _state.update { it.copy(nextPacket = maxOf(it.nextPacket, next)) }
        }
        Timber.tag("PUMP").i(
            "RAW-WIRE %dB %s".format(bytes.size, frame?.let { "op=0x%04X".format(it.opcode) } ?: "unparsed"),
        )
        val note = when {
            frame == null ->
                "written verbatim; bytes do not decrypt/parse with the current session keys (wrong session or malformed)"
            advanced ->
                "written verbatim; decoded with the current session keys; packet counter advanced past it"
            else ->
                "written verbatim; decoded for logging only; packet counter NOT advanced (replayed/future counter)"
        }
        return Result.success(
            RawWire(
                bytes = bytes.size,
                hex = bytes.toHex(),
                packet = packet,
                decrypted = frame != null,
                opcode = frame?.opcode,
                opcodeName = frame?.let { ProtocolStatus.opcodeName(it.opcode) },
                seq = frame?.seq,
                payloadHex = frame?.payload?.toHex(),
                authOk = frame?.authOk,
                crcOk = frame?.crcOk,
                wroteWithResponse = withResponse,
                counterAdvanced = advanced,
                note = note,
            ),
        )
    }

    /** Current running token (for diagnostics). */
    fun currentToken(): Int = session.chainToken

    /**
     * Send a command and wait for ITS reply: `opcode | 0x80` with this request's seq echoed, or a NACK
     * naming this opcode with the seq echoed. Any other frame that arrives meanwhile is dropped and
     * logged. Commands are serialised by [commandMutex].
     */
    suspend fun command(opcode: Int, payload: ByteArray = ByteArray(0), timeoutMs: Long = 4000): Result<TwiistChannel.Frame> {
        val r = commandMutex.withLock { commandLocked(opcode, payload, timeoutMs) }
        if (r.exceptionOrNull() is CommandTimeoutException) {
            val name = ProtocolStatus.opcodeName(opcode)
            activity.raise(
                CommandActivity.AlertKind.NO_ANSWER,
                "No answer to $name",
                FailureText.noAnswer(name, therapy = false) + " The command path is not proven any more; the app " +
                    "re-arms on the same link once by itself.",
                r.exceptionOrNull()?.message ?: "no answer",
            )
            // A command left unanswered: the path is not proven, whatever answered before.
            onUnanswered(opcode, r.exceptionOrNull()?.message ?: "no answer")
        }
        return r
    }

    /**
     * [command] body; the caller holds [commandMutex]. [track] puts it on the activity line (therapy
     * commands are tracked by [sendTherapy] instead, after their settle). [therapyPrefixed] is true only
     * when [payload] starts with a therapy number ([sendTherapy]): only then does the reply carry the
     * next one ([TherapyNumberChain]).
     */
    private suspend fun commandLocked(
        opcode: Int,
        payload: ByteArray,
        timeoutMs: Long,
        track: Boolean = true,
        therapyPrefixed: Boolean = false,
    ): Result<TwiistChannel.Frame> {
        val name = ProtocolStatus.opcodeName(opcode)
        if (opcode in RisGate.UNSUPPORTED) {
            if (track) activity.note(name, opcode, CommandActivity.Result.NOT_SENT, UNSUPPORTED_TEXT.format(opcode))
            return Result.failure(IllegalArgumentException(UNSUPPORTED_TEXT.format(opcode)))
        }
        val ch = session.channel ?: run {
            if (track) activity.note(name, opcode, CommandActivity.Result.NOT_SENT, "not armed")
            return Result.failure(IllegalStateException("not armed"))
        }
        val act = if (track) activity.begin(name, opcode) else null
        val r = commandLockedInner(ch, opcode, payload, timeoutMs, therapyPrefixed)
        if (act != null) {
            val f = r.getOrNull()
            when {
                f != null && f.opcode == 0xFF80 ->
                    activity.end(act, CommandActivity.Result.REFUSED, FailureText.nackPlain(ProtocolStatus.nackCode(f.payload), f.payload))
                f != null -> activity.end(act, CommandActivity.Result.ANSWERED)
                r.exceptionOrNull() is CommandTimeoutException -> activity.end(act, CommandActivity.Result.NO_ANSWER, "no answer from the pump")
                else -> activity.end(act, CommandActivity.Result.FAILED, r.exceptionOrNull()?.message ?: "failed")
            }
        }
        return r
    }

    private suspend fun commandLockedInner(
        ch: TwiistChannel,
        opcode: Int,
        payload: ByteArray,
        timeoutMs: Long,
        therapyPrefixed: Boolean,
    ): Result<TwiistChannel.Frame> {
        val seq = session.appSeq
        val frame = ch.buildFrame(seq, opcode, payload)
        val request = InFlightRequest(seq, opcode, System.currentTimeMillis())
        return try {
            session.inFlight = true
            // Nothing queued before this send can be its reply: drop (and log) it now.
            replies.dropStale(request)
            // Set before the write so the response cannot beat it.
            inFlightRequest = request
            Timber.tag("PUMP").i(
                "TX op=0x%04X payload=%s".format(
                    opcode, payload.joinToString("") { "%02X".format(it) },
                ),
            )
            val packet = send(frame)
            session.appSeq = seq + 1
            _state.value = _state.value.copy(
                lastSeq = seq,
                lastSentPacket = packet,
                lastPayloadSent = payload.toHex(),
                commands = _state.value.commands + 1,
            )
            val resp = replies.awaitReply(request, timeoutMs)
            // The next therapy number comes from a NACK (bytes 4..5, never the NACK code at 2..3) or
            // from the reply to a therapy-prefixed command (bytes 2..3, never the tail: the bolus
            // calculator appends a bolus id). A Simple command's reply (e.g. getLogRecord, whose bytes
            // 2..3 are size/log-file data) carries none and leaves the chain alone; taking it gave the
            // next therapy command a junk number (NACK 0x13F4).
            session.onReply(therapyPrefixed, resp.opcode, resp.payload)
            _state.value = _state.value.copy(
                responses = _state.value.responses + 1,
                // Any answer (a NACK included) proves the command path of this session.
                commandPath = _state.value.commandPath.onAnswered(),
            )
            rearmGuard.onAnswered()
            Result.success(resp)
        } catch (e: TimeoutCancellationException) {
            Result.failure(CommandTimeoutException(opcode, timeoutMs))
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            session.inFlight = false
            inFlightRequest = null
        }
    }

    /**
     * Clear every piece of cached session material and the decoded [State].
     *
     * Call this at every link/session lifecycle boundary: a new connection attempt (the pump issues
     * a new salt + start sequence), a link drop, and the start of every [arm]. The reset exists
     * because an app restart can leave a previous BLE link alive (see
     * [com.infusionset.twiistoff.ble.PumpBleManager.connectAndAwait]); without it, stale channel/keys,
     * packet counters and therapy tokens can be reused and a previous session can be reported as
     * freshly armed.
     */
    fun reset(reason: String = "manual") {
        val hadSession = !session.isEmpty() || _state.value.armed
        session.clear()
        inFlightRequest = null
        rebootDetector.clear()
        // Queued frames belong to the session that just ended; dropping them prevents a stale
        // response from being returned as the answer to the next command.
        val dropped = replies.clear()
        while (replacementEvents.tryReceive().isSuccess) { /* drain */ }
        packets.reset()
        _state.value = State()
        if (hadSession) {
            Timber.tag("PUMP").i("session reset: $reason")
            observer.marker("session reset: $reason" + if (dropped > 0) " ($dropped queued non-status frame(s) dropped)" else "")
        }
    }

    // ---- Observation helpers (read-only) ------------------------------------------------------

    /** Short characteristic id (`e533201c`) from a notification. */
    private fun shortChannelId(ev: NotificationEvent): String =
        ev.characteristicUuid.toString().take(8).lowercase()

    private fun rawObservation(
        ev: NotificationEvent,
        channel: String,
        note: String?,
        kind: PumpObserver.Kind = PumpObserver.Kind.RAW_CHANNEL,
    ) = PumpObserver.Observation(
        timeMs = ev.timeMs,
        channel = channel,
        kind = kind,
        rawHex = ev.value.toHex(),
        note = note,
    )

    private fun frameNote(kind: FrameKind, frame: TwiistChannel.Frame, inFlight: InFlightRequest?): String? {
        val integrity = if (!frame.authOk || !frame.crcOk) " [authOk=${frame.authOk} crcOk=${frame.crcOk}]" else ""
        val text = when (kind) {
            FrameKind.UNSOLICITED ->
                "no command in flight - queued; dropped before the next command is sent (never its reply)"
            FrameKind.RESPONSE_MISMATCH -> inFlight?.let {
                "does not match in-flight 0x%04X seq %d (expected 0x%04X, same seq) - dropped, not handed to it"
                    .format(it.opcode, it.seq, FrameClassifier.expectedResponseOpcode(it.opcode))
            } ?: "mismatch"
            FrameKind.NACK -> ProtocolStatus.describeNack(frame.payload)
            else -> null
        }
        return when {
            text == null && integrity.isEmpty() -> null
            text == null -> integrity.trim()
            else -> text + integrity
        }
    }

    private fun statusFieldsOf(s: State) = StatusFields(
        pumpState = s.pumpState,
        alarmBits = s.alarmBits,
        alertBits = s.alertBits,
        noticeBits = s.noticeBits,
        primingStatus = s.primingStatus,
        configurationState = s.configurationState,
        closedLoopEnabled = s.closedLoopEnabled,
        basalDelivering = if (s.therapyState == null && s.basalRateUe2 == null) null else s.basalRunning,
        tempBasalActive = s.tempBasalActive,
        selfTestRunning = s.selfTestPercent?.let { it in 1..99 },
        alarmCode = s.alarmCode,
    )

    private fun hex(s: String): ByteArray {
        val clean = s.replace(" ", "").replace("0x", "").trim()
        val out = ByteArray(clean.length / 2)
        for (i in out.indices) out[i] = ((Character.digit(clean[i * 2], 16) shl 4) or Character.digit(clean[i * 2 + 1], 16)).toByte()
        return out
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02X".format(it) }

    private companion object {
        const val UNSUPPORTED_TEXT = "0x%04X is not sent: this pump refuses it as an invalid command. Silence a sounding alarm with silenceAlarms 0x0700; clear alerts and notices with 0x0400 / 0x0402."
        /**
         * How long the pump may take to stream the first frame sealed with a freshly armed session.
         * Live status broadcasts arrive every ~5 s and the first one follows the arm write almost
         * immediately, so 8 s leaves margin without hanging a bad arm forever.
         */
        const val HANDSHAKE_TIMEOUT_MS = 8_000L

        /** `alarmReset` — carries the therapy number; accepted only while status byte 90 = 1. */
        const val ALARM_RESET_OPCODE = 0x0D00

        /** Minimum wait for a fresh status after a timeout (pushes arrive every ~2-5 s). */
        const val SETTLE_MIN_MS = 6_000L

        /** Delay before an automatic re-arm (the pump may be booting; its self-test takes ~10 s). */
        const val REARM_DELAY_MS = 3_000L

        /** getLogRecord: the read-only command that proves the path. */
        const val GET_LOG_RECORD_OPCODE = 0x0502

        /** How long the proving read may take. */
        const val PROBE_TIMEOUT_MS = 4_000L

        /** How long a manual re-arm / reconnect waits for an automatic re-arm (or an expected restart). */
        const val AUTO_REARM_WAIT_MS = 60_000L

        /** After an accepted alarm reset: re-arm anyway when no restart is seen within this. */
        const val ALARM_RESET_RESTART_WAIT_MS = 30_000L
    }
}








