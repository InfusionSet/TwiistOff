package com.infusionset.twiistoff.pump

import com.infusionset.twiistoff.protocol.TwiistChannel

/**
 * The mutable material of a live pump session that must **never survive a link/session boundary**:
 * the sealed channel (which carries the derived keys), our RIS message sequence, the running therapy
 * token, the status-frame counter and the in-flight flag.
 *
 * Extracted from [PumpLink] so the reset contract is unit-testable without Android/BLE classes.
 * [PumpLink.reset] additionally clears the decoded [PumpLink.State] and any queued frames.
 *
 * Why this exists (measured on the bench 2026-11-30): after an app reinstall the process restarts
 * while the pump link is still up, the new process can attach to that inherited BLE link, and the
 * pump keeps serving its OLD protocol session (same `e5332024` salt). Arming on inherited material
 * then reports a previous session as a fresh one, and when the orphaned link collapses the session
 * disappears (`armed:false`, commands get no response). Clearing every piece of material when the
 * link generation changes - and at the start of every arm - makes each arm a real handshake.
 */
internal class SessionMaterial {

    /** Sealed frame channel for the current session; null while (re)arming or after a reset. */
    var channel: TwiistChannel? = null

    /** Our own RIS message sequence: starts at the pump's advertised start seq, +1 per command. */
    var appSeq: Long = 0

    /** Running 2-byte "therapy number" token prefixed to Therapy commands. */
    var chainToken: Int = 0

    /** True once a control command/response has taken ownership of the token chain. */
    var chainStarted: Boolean = false

    /** Monotonic count of decrypted `pumpStatus` (0x0200) frames, used to wait for freshness. */
    var statusCount: Long = 0

    /**
     * Monotonic count of decrypted pushes of any kind (pumpStatus, cgmStatus, loopStatus). The arm handshake
     * waits on this one: a pump with an unanswered cgmStatus or loopStatus push resends that push, even to a
     * new session, and sends no pumpStatus until it is answered, yet the push still proves the new keys.
     */
    var pushCount: Long = 0

    /** True while a command is awaiting its response (status frames must not re-sync the token). */
    @Volatile
    var inFlight: Boolean = false

    /** LTSS (hex) of the armed session. */
    var armedLtss: String = ""

    /**
     * Follow the therapy-number chain from a command reply ([TherapyNumberChain.nextFromReply]): a NACK
     * or the reply to a therapy-prefixed command moves [chainToken]; a Simple command's reply leaves it.
     */
    fun onReply(therapyPrefixed: Boolean, replyOpcode: Int, payload: ByteArray) {
        TherapyNumberChain.nextFromReply(therapyPrefixed, replyOpcode, payload)?.let { next ->
            chainToken = next
            chainStarted = true
        }
    }

    /** Clear every field. After this the object is indistinguishable from a freshly constructed one. */
    fun clear() {
        channel = null
        appSeq = 0
        chainToken = 0
        chainStarted = false
        statusCount = 0
        pushCount = 0
        inFlight = false
        armedLtss = ""
    }

    /** True when no session material is held; the reset contract is "this must be true after clear". */
    fun isEmpty(): Boolean =
        channel == null && appSeq == 0L && chainToken == 0 && !chainStarted &&
            statusCount == 0L && pushCount == 0L && !inFlight && armedLtss.isEmpty()
}
