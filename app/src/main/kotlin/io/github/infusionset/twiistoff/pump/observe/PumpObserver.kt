package io.github.infusionset.twiistoff.pump.observe

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Observe-first instrumentation (docs/driver/state-model.md): a bounded, thread-safe record of **every**
 * notification on **every** subscribed characteristic, every decoded sealed frame, and every
 * `pumpStatus` transition. It never sends anything and never changes how frames are routed — its
 * only job is to make all of that traffic visible, so the full state model (step 2+)
 * can be grounded in captures instead of guesses.
 *
 * Two rings are kept so the ~2 s status pushes cannot evict the rare frames we care about:
 * - [Snapshot.pushes]: status pushes and frames seen before arming (high volume, short history).
 * - [Snapshot.events]: everything else — responses, NACKs, unsolicited/mismatched frames,
 *   undecryptable frames, raw traffic on non-command characteristics, status transitions, markers.
 *
 * Per-characteristic and per-opcode counters/interval stats are kept for the whole process lifetime
 * (they survive session resets on purpose: "what arrives around a reconnect" is itself evidence).
 *
 * Secrets: raw sealed bytes are ciphertext and payloads are pump telemetry; no LTSS, salt or key is
 * ever recorded here.
 */
class PumpObserver(
    private val clock: () -> Long = System::currentTimeMillis,
    private val eventCapacity: Int = 300,
    private val pushCapacity: Int = 60,
) {

    enum class Kind {
        PUMP_STATUS, LOOP_STATUS, CGM_STATUS,
        RESPONSE, NACK, RESPONSE_MISMATCH, UNSOLICITED,

        /** A sealed e533201c frame that did not authenticate/decrypt with the current session keys. */
        UNDECRYPTABLE,

        /** Decrypted but the frame codec rejected it (length/shape). */
        UNPARSEABLE,

        /** A sealed e533201c frame received while no session is armed (cannot be opened). */
        NOT_ARMED,

        /** A notification on any characteristic other than the sealed command channel. */
        RAW_CHANNEL,

        /** A change between two consecutive `pumpStatus` pushes. */
        TRANSITION,

        /** A lifecycle marker written by the app (session reset, arm). */
        MARKER,
        ;

        /** High-volume kinds that go to the push ring. */
        val isPushRing: Boolean get() = this == PUMP_STATUS || this == LOOP_STATUS || this == CGM_STATUS || this == NOT_ARMED

        companion object {
            fun of(frameKind: FrameKind): Kind = when (frameKind) {
                FrameKind.PUMP_STATUS -> PUMP_STATUS
                FrameKind.LOOP_STATUS -> LOOP_STATUS
                FrameKind.CGM_STATUS -> CGM_STATUS
                FrameKind.RESPONSE -> RESPONSE
                FrameKind.NACK -> NACK
                FrameKind.RESPONSE_MISMATCH -> RESPONSE_MISMATCH
                FrameKind.UNSOLICITED -> UNSOLICITED
            }
        }
    }

    data class Observation(
        val timeMs: Long,
        /** Short characteristic id (e.g. `e533201c`), or "-" for derived entries (transitions, markers). */
        val channel: String,
        val kind: Kind,
        /** Raw notification bytes as received (ciphertext for e533201c); null for derived entries. */
        val rawHex: String? = null,
        val packet: Long? = null,
        val seq: Long? = null,
        val opcode: Int? = null,
        val opcodeName: String? = null,
        val payloadHex: String? = null,
        val note: String? = null,
    )

    /** Count + arrival-interval statistics for one characteristic or one opcode. */
    data class Stats(
        val count: Long = 0,
        val firstMs: Long? = null,
        val lastMs: Long? = null,
        val minIntervalMs: Long? = null,
        val maxIntervalMs: Long? = null,
        val lastLength: Int? = null,
        val lastHex: String? = null,
    ) {
        fun plus(nowMs: Long, length: Int, hex: String?): Stats {
            val interval = lastMs?.let { nowMs - it }
            return Stats(
                count = count + 1,
                firstMs = firstMs ?: nowMs,
                lastMs = nowMs,
                minIntervalMs = interval?.let { i -> minIntervalMs?.let { minOf(it, i) } ?: i } ?: minIntervalMs,
                maxIntervalMs = interval?.let { i -> maxIntervalMs?.let { maxOf(it, i) } ?: i } ?: maxIntervalMs,
                lastLength = length,
                lastHex = hex,
            )
        }

        /** Mean interval between arrivals, or null with fewer than two. */
        val meanIntervalMs: Long?
            get() = if (count < 2 || firstMs == null || lastMs == null) null else (lastMs - firstMs) / (count - 1)
    }

    data class Snapshot(
        /** Keyed by short characteristic id. Every notification, before any decoding. */
        val channels: Map<String, Stats> = emptyMap(),
        /** Keyed by opcode. Every decrypted+parsed sealed frame. */
        val opcodes: Map<Int, Stats> = emptyMap(),
        val kindCounts: Map<Kind, Long> = emptyMap(),
        val events: List<Observation> = emptyList(),
        val pushes: List<Observation> = emptyList(),
    )

    private val lock = Any()
    private val events = ArrayDeque<Observation>()
    private val pushes = ArrayDeque<Observation>()
    private val channels = LinkedHashMap<String, Stats>()
    private val opcodes = LinkedHashMap<Int, Stats>()
    private val kindCounts = LinkedHashMap<Kind, Long>()

    private val _snapshot = MutableStateFlow(Snapshot())
    val snapshot: StateFlow<Snapshot> = _snapshot.asStateFlow()

    fun now(): Long = clock()

    /** Count one raw notification on [channel] (call for every notification, before decoding). */
    fun recordChannel(channel: String, value: ByteArray, timeMs: Long = clock()) {
        synchronized(lock) {
            channels[channel] = (channels[channel] ?: Stats()).plus(timeMs, value.size, value.toHexLimited())
            publishLocked()
        }
    }

    /** Count one decrypted+parsed sealed frame by opcode. */
    fun recordOpcode(opcode: Int, payload: ByteArray, timeMs: Long = clock()) {
        synchronized(lock) {
            opcodes[opcode] = (opcodes[opcode] ?: Stats()).plus(timeMs, payload.size, payload.toHexLimited())
            publishLocked()
        }
    }

    /** Append one observation to the ring its kind belongs to. */
    fun record(observation: Observation) {
        synchronized(lock) {
            val ring = if (observation.kind.isPushRing) pushes else events
            val cap = if (observation.kind.isPushRing) pushCapacity else eventCapacity
            if (ring.size >= cap) ring.removeFirst()
            ring.addLast(observation)
            kindCounts[observation.kind] = (kindCounts[observation.kind] ?: 0L) + 1
            publishLocked()
        }
    }

    fun marker(note: String) = record(Observation(timeMs = clock(), channel = "-", kind = Kind.MARKER, note = note))

    /** Drop all rings and counters (bridge `?clear=true`, or before a capture experiment). */
    fun clear() {
        synchronized(lock) {
            events.clear(); pushes.clear(); channels.clear(); opcodes.clear(); kindCounts.clear()
            publishLocked()
        }
    }

    private fun publishLocked() {
        _snapshot.value = Snapshot(
            channels = LinkedHashMap(channels),
            opcodes = LinkedHashMap(opcodes),
            kindCounts = LinkedHashMap(kindCounts),
            events = events.toList(),
            pushes = pushes.toList(),
        )
    }

    private fun ByteArray.toHexLimited(max: Int = 256): String =
        take(max).joinToString("") { "%02X".format(it) } + if (size > max) "…" else ""
}
