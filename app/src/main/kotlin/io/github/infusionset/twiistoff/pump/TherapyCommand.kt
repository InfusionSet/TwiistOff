package io.github.infusionset.twiistoff.pump

import io.github.infusionset.twiistoff.protocol.ProtocolStatus
import io.github.infusionset.twiistoff.protocol.TwiistChannel

/**
 * [PumpLink.command] returns this (as a `Result.failure`) when no response arrived within the timeout.
 * A timeout does **not** mean the pump did not act: the request may have been accepted and only the
 * response lost.
 */
class CommandTimeoutException(val opcode: Int, val timeoutMs: Long) :
    IllegalStateException("no response to opcode 0x%04x within %d ms".format(opcode, timeoutMs))

/**
 * The `pumpStatus` fields that can show whether a therapy command landed, sampled before the send
 * and again after a timeout. [statusCount] is the session's decoded-status counter (freshness).
 */
data class StatusEvidence(
    val statusCount: Long,
    /** `nextValidTherapyNumber`, status bytes 12-13. Rotates on every accepted **and** every refused therapy command. */
    val nextTherapyNumber: Int?,
    /** `latestTherapyEventRecord`, status bytes 16-19 (pump log head). */
    val latestTherapyEvent: Long?,
    /** Active normal-bolus id, bytes 52-53. */
    val normalBolusId: Int?,
    val basalRateUe2: Int?,
    val tempBasalRequestedMin: Int?,
)

/**
 * What happened to ONE therapy-number-prefixed command. There is deliberately no "retried" case:
 * [TherapyCommandRunner] sends exactly once.
 */
sealed class TherapyOutcome {
    abstract val opcode: Int

    /** The therapy number that was put in front of the value (null when nothing was sent). */
    abstract val therapyNumberSent: Int?

    /** The pump answered with something other than a NACK. [late] = it arrived after the timeout. */
    data class Accepted(
        override val opcode: Int,
        override val therapyNumberSent: Int,
        val frame: TwiistChannel.Frame,
        val late: Boolean = false,
    ) : TherapyOutcome()

    /**
     * The pump refused (0xFF80). [nextTherapyNumber] is NACK payload bytes 4-5: every refusal rotates
     * the expected number (docs/driver/crypto-and-transport.md §4), so a caller that *deliberately* retries must use it.
     */
    data class Nacked(
        override val opcode: Int,
        override val therapyNumberSent: Int,
        val frame: TwiistChannel.Frame,
        val code: Int?,
        val nextTherapyNumber: Int?,
        val late: Boolean = false,
    ) : TherapyOutcome() {
        val description: String get() = ProtocolStatus.describeNack(frame.payload)
    }

    /**
     * No response arrived. The command may or may not have been executed; it was **not** resent.
     * [before]/[after] are the status samples around it ([after] null = no fresh status either).
     */
    data class OutcomeUnknown(
        override val opcode: Int,
        override val therapyNumberSent: Int,
        val timeoutMs: Long,
        val before: StatusEvidence?,
        val after: StatusEvidence?,
    ) : TherapyOutcome() {
        val freshStatusSeen: Boolean
            get() = before != null && after != null && after.statusCount > before.statusCount

        /**
         * True when the pump's next therapy number moved. That proves the pump *processed* a therapy
         * command (accepted or refused - a NACK rotates it too), not that it was accepted.
         */
        val therapyNumberAdvanced: Boolean?
            get() = if (!freshStatusSeen) null else before!!.nextTherapyNumber != after!!.nextTherapyNumber

        val pumpLogAdvanced: Boolean?
            get() = if (!freshStatusSeen) null else before!!.latestTherapyEvent != after!!.latestTherapyEvent

        val bolusIdChanged: Boolean?
            get() = if (!freshStatusSeen) null else before!!.normalBolusId != after!!.normalBolusId

        val summary: String
            get() = buildString {
                append("OUTCOME UNKNOWN: no response to 0x%04X within %d ms; NOT resent. ".format(opcode, timeoutMs))
                if (!freshStatusSeen) {
                    append("No fresh pumpStatus arrived either - the link may be down. ")
                } else {
                    append("Fresh status: therapy number ")
                    append(if (therapyNumberAdvanced == true) "ADVANCED (the pump processed a command; accepted or refused)" else "unchanged")
                    append(", pump log ").append(if (pumpLogAdvanced == true) "advanced" else "unchanged")
                    append(", bolus id ").append(if (bolusIdChanged == true) "CHANGED" else "unchanged").append(". ")
                }
                append("Check the pump state (GET /pump/state, /pump/events) before deciding whether to send again.")
            }
    }

    /** The command failed before or while sending (not armed, gate refused, write error); not resent. */
    data class Failed(
        override val opcode: Int,
        override val therapyNumberSent: Int?,
        val reason: String,
    ) : TherapyOutcome()

    /**
     * Back-compat view for callers written against `Result<Frame>`: an answer (accepted **or** NACK)
     * is a success carrying the frame, as before; an unknown outcome or failure is a failure whose
     * message says what happened.
     */
    fun toResult(): Result<TwiistChannel.Frame> = when (this) {
        is Accepted -> Result.success(frame)
        is Nacked -> Result.success(frame)
        is OutcomeUnknown -> Result.failure(OutcomeUnknownException(this))
        is Failed -> Result.failure(IllegalStateException(reason))
    }
}

/** `Result.failure` carrier for [TherapyOutcome.OutcomeUnknown]. */
class OutcomeUnknownException(val outcome: TherapyOutcome.OutcomeUnknown) : IllegalStateException(outcome.summary)

/**
 * Sends ONE therapy command and classifies what happened, with **no automatic resend**.
 *
 * Never resend on a timeout or a NACK: if the first send was accepted and only its response was lost,
 * a resend with a fresh therapy number carries a new *valid* number and the pump executes it again — a
 * possible double bolus. Seen live on the bench (4 sends / 0 responses).
 *
 * Pure: every pump interaction goes through the lambdas, so the policy is unit-tested without BLE.
 */
internal object TherapyCommandRunner {

    /**
     * @param send sends `therapyNumber || value` once and waits for the response (a
     *   [CommandTimeoutException] failure on timeout).
     * @param evidence the current status sample.
     * @param settleAfterTimeout waits for a fresh `pumpStatus` (bounded) and returns a late response to
     *   THIS command if one arrived meanwhile (so it is not handed to the next command), else null.
     */
    suspend fun runOnce(
        opcode: Int,
        value: ByteArray,
        therapyNumber: Int,
        timeoutMs: Long,
        send: suspend (payload: ByteArray) -> Result<TwiistChannel.Frame>,
        evidence: () -> StatusEvidence?,
        settleAfterTimeout: suspend () -> TwiistChannel.Frame?,
    ): TherapyOutcome {
        val before = evidence()
        val payload = le16(therapyNumber) + value
        val res = send(payload)
        val frame = res.getOrNull()
        if (frame != null) return classify(opcode, therapyNumber, frame, late = false)
        val err = res.exceptionOrNull()
        if (err !is CommandTimeoutException) {
            return TherapyOutcome.Failed(opcode, therapyNumber, err?.message ?: "command failed")
        }
        // Timeout: never resend. Re-read status and report what it shows.
        val late = settleAfterTimeout()
        if (late != null) return classify(opcode, therapyNumber, late, late = true)
        return TherapyOutcome.OutcomeUnknown(opcode, therapyNumber, timeoutMs, before, evidence())
    }

    fun classify(opcode: Int, therapyNumber: Int, frame: TwiistChannel.Frame, late: Boolean): TherapyOutcome =
        if (frame.opcode == NACK) {
            TherapyOutcome.Nacked(
                opcode = opcode,
                therapyNumberSent = therapyNumber,
                frame = frame,
                code = ProtocolStatus.nackCode(frame.payload),
                nextTherapyNumber = ProtocolStatus.nackNextTherapyNumber(frame.payload),
                late = late,
            )
        } else {
            TherapyOutcome.Accepted(opcode, therapyNumber, frame, late)
        }

    fun le16(v: Int): ByteArray = byteArrayOf((v and 0xFF).toByte(), ((v shr 8) and 0xFF).toByte())

    private const val NACK = 0xFF80
}
