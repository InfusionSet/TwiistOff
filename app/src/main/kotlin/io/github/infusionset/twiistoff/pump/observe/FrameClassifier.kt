package io.github.infusionset.twiistoff.pump.observe

/**
 * The command the app is currently waiting on, as far as the observer needs to know it.
 *
 * `seq` is the RIS message sequence written into the request frame; the pump echoes it in the
 * response. Verified over 29,838 observed non-push RX frames: all
 * matched a TX frame by `(opcode - 0x80, seq)`, zero unmatched. Pump pushes carry an
 * independent per-connection counter in the same `seq` field, so seq alone does not identify a push.
 */
data class InFlightRequest(val seq: Long, val opcode: Int, val sentAtMs: Long)

/** What an incoming, decrypted, parsed sealed frame is. */
enum class FrameKind {
    PUMP_STATUS,
    LOOP_STATUS,
    CGM_STATUS,

    /** Matches the in-flight request: opcode == request | 0x80 and the request's seq echoed. */
    RESPONSE,

    /** A 0xFF80 NACK that names the in-flight request's opcode (bytes 0-1) and echoes its seq. */
    NACK,

    /**
     * A non-push frame arrived while a command was in flight but it does NOT match that command
     * (wrong opcode and/or seq). `ReplyRouter` drops it and logs it; it is never handed to the command
     * (see docs/driver/crypto-and-transport.md §4).
     */
    RESPONSE_MISMATCH,

    /**
     * A non-push frame arrived with no command in flight: a pump-initiated event, a pushed NACK, or a
     * late response to a command that already timed out. It stays queued only so a therapy command's
     * post-timeout settle can still recognise its own late answer; the next command drops it before
     * sending.
     */
    UNSOLICITED,
}

/**
 * Pure classification of a sealed frame. Used both to label frames in the observation log and, via
 * `ReplyRouter`, to decide which frame is a command's reply.
 */
object FrameClassifier {

    const val PUMP_STATUS = 0x0200
    const val LOOP_STATUS = 0x8705
    const val CGM_STATUS = 0x8304
    const val NACK_OPCODE = 0xFF80

    /** Pump pushes that are not answers to anything. Same set as `TwiistChannel.Frame.isResponseToStatus`. */
    fun isPush(opcode: Int): Boolean = opcode == PUMP_STATUS || opcode == LOOP_STATUS || opcode == CGM_STATUS

    /** Response opcode for a request: the rule is `request | 0x80` (0x8102 → 0x8182, 0x0310 → 0x0390). */
    fun expectedResponseOpcode(requestOpcode: Int): Int = requestOpcode or 0x80

    /** Request opcode embedded in a NACK payload (`risCommand(1) | risSubcommand(1)`, big-endian), or null. */
    fun nackRequestOpcode(payload: ByteArray): Int? =
        if (payload.size < 2) null else ((payload[0].toInt() and 0xFF) shl 8) or (payload[1].toInt() and 0xFF)

    fun classify(opcode: Int, seq: Long, payload: ByteArray, inFlight: InFlightRequest?): FrameKind {
        when (opcode) {
            PUMP_STATUS -> return FrameKind.PUMP_STATUS
            LOOP_STATUS -> return FrameKind.LOOP_STATUS
            CGM_STATUS -> return FrameKind.CGM_STATUS
        }
        if (inFlight == null) return FrameKind.UNSOLICITED
        // The request seq goes on the wire as a u32; compare in that width.
        val seqMatch = seq == (inFlight.seq and 0xFFFFFFFFL)
        if (opcode == NACK_OPCODE) {
            // A NACK names the refused request opcode in bytes 0-1 AND echoes the request seq. On the
            // bench (2026-12-02, one session): NACK seq 131 (0x0E00), [0x0700], NACK seq 133 (0x0D00
            // empty), then 0x0D80 seq 134, which matched TwiistOff's request seq 134 — so the NACK seqs
            // were the request seqs too. Both must match.
            val opMatch = nackRequestOpcode(payload) == inFlight.opcode
            return if (seqMatch && opMatch) FrameKind.NACK else FrameKind.RESPONSE_MISMATCH
        }
        return if (opcode == expectedResponseOpcode(inFlight.opcode) && seqMatch) {
            FrameKind.RESPONSE
        } else {
            FrameKind.RESPONSE_MISMATCH
        }
    }
}
