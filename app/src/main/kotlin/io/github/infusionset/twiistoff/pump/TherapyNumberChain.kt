package io.github.infusionset.twiistoff.pump

import io.github.infusionset.twiistoff.protocol.ProtocolStatus

/**
 * Where the next therapy number comes from. Only three places carry it:
 *
 * - the reply to a **therapy-prefixed** command (one sent as `therapyNumber(2) || fields`): the reply is
 *   `echo(2) | next(2) [| extra]`, so the next number is bytes **2..3**, never the tail (the bolus
 *   calculator appends a bolus id);
 * - a NACK (0xFF80): `nextValidTherapyNumber` at bytes **4..5** (bytes 2..3 are the NACK code);
 * - `pumpStatus` bytes **12..13** (handled where status frames are decoded).
 *
 * A reply to a Simple command (no prefix: `getLogRecord`, `getPumpIdentification`,
 * `verifyTherapySettings`, the CGM and loop getters, ...) carries its own fields at bytes 2..3, e.g. a
 * `getLogRecord` reply's size and log-file data. Taking those as a therapy number gives the next therapy
 * command a junk number, which the pump refuses with NACK 0x13F4.
 */
internal object TherapyNumberChain {

    const val NACK_OPCODE = 0xFF80

    /**
     * The next therapy number a reply carries, or null when it carries none.
     * [therapyPrefixed] is true when the request was sent with a therapy-number prefix.
     */
    fun nextFromReply(therapyPrefixed: Boolean, replyOpcode: Int, payload: ByteArray): Int? = when {
        replyOpcode == NACK_OPCODE -> ProtocolStatus.nackNextTherapyNumber(payload)
        !therapyPrefixed -> null
        payload.size >= 4 -> (payload[2].toInt() and 0xFF) or ((payload[3].toInt() and 0xFF) shl 8)
        else -> null
    }
}
