package com.applehat.twiistoff.protocol

/**
 * Decoders for the two other pump status pushes:
 * `loopStatus` (0x8705) and `cgmStatus` (0x8304). `pumpStatus` (0x0200) is decoded in `PumpLink`.
 *
 * Cross-checked against 2,481 loopStatus / 739 cgmStatus plaintext pushes:
 *
 * - Field **names and order** are as listed below.
 * - Field **widths** are NOT pinned. Only the offsets marked "anchored" below are pinned by data;
 *   everything else is kept as raw bytes. Do not gate therapy on any field here until a bench capture
 *   with an active loop / paired CGM confirms it. See docs/driver/state-model.md.
 */
object StatusPushes {

    const val LOOP_STATUS_OPCODE = 0x8705
    const val CGM_STATUS_OPCODE = 0x8304

    /** Payload size of every loopStatus push in the corpus (frame len 47 = 20 framing + 27). */
    const val LOOP_STATUS_PAYLOAD_BYTES = 27

    /** Payload size of every cgmStatus push in the corpus (frame len 122 = 20 framing + 102). */
    const val CGM_STATUS_PAYLOAD_BYTES = 102

    /** Seconds between 1970-01-01 and the pump epoch 2008-01-01 (UTC). */
    private const val PUMP_EPOCH_UNIX = 1_199_145_600L

    /**
     * One decoded `loopStatus` push.
     *
     * Anchored offsets:
     * - bytes 0..3 are small enum-like values. Field order is `ringColor`, `ringGrayReason`,
     *   `calculationStage`, `loopError`; observed tuples `00 01 00 00` (most common, loop off),
     *   `00 04 ..`, `00 00 01 ..`, `00 02 01 ..`, `01 04 00 14`. Treated as u8 each (PROVISIONAL —
     *   `loopError` may be a u16 at 3..4).
     * - bytes 22..25 are a u32 LE pump-epoch timestamp (`lastLoopCompleteTime_UTC`, the second-to-last
     *   field) — anchored by value: on pushes with leading bytes `01 04 00 14` it tracks the push's
     *   own wall-clock time (e.g. `D9D78D23` = 0x238DD7D9 → 2026-11-25 21:59:53 UTC on a push
     *   received at 15:59:54 -06:00) and is 0 on the `00 xx` (loop-not-running) pushes.
     * - byte 26 is the last field, `notificationAudioBitField` (PROVISIONAL width).
     * - bytes 4..21 (reserved, notice/alert/urgent-alert bitfields, workout/pre-meal flags, glucose
     *   target override block) are kept raw in [middleHex]: widths unknown.
     */
    data class LoopStatus(
        val payloadHex: String,
        val length: Int,
        val ringColor: Int?,
        val ringGrayReason: Int?,
        val calculationStage: Int?,
        val loopError: Int?,
        /** Raw bytes 4..21 (unmapped block). */
        val middleHex: String?,
        /** `lastLoopCompleteTime_UTC`, seconds since 2008-01-01; 0 when the loop never completed. */
        val lastLoopCompletePumpSeconds: Long?,
        val notificationAudioBits: Int?,
        /** True when the payload has the 27-byte size every corpus push had. */
        val expectedLength: Boolean,
    ) {
        /** Unix seconds of [lastLoopCompletePumpSeconds], or null when absent/zero. */
        val lastLoopCompleteUnixSeconds: Long?
            get() = lastLoopCompletePumpSeconds?.takeIf { it > 0 }?.let { it + PUMP_EPOCH_UNIX }

        /** True when every byte is zero apart from the leading enum bytes: no loop activity recorded. */
        val looksIdle: Boolean
            get() = (lastLoopCompletePumpSeconds ?: 0L) == 0L && middleHex?.all { it == '0' } != false
    }

    fun decodeLoopStatus(p: ByteArray): LoopStatus {
        fun u8(i: Int): Int? = if (i < p.size) p[i].toInt() and 0xFF else null
        val ts = if (p.size >= 26) u32(p, 22) else null
        return LoopStatus(
            payloadHex = p.hex(),
            length = p.size,
            ringColor = u8(0),
            ringGrayReason = u8(1),
            calculationStage = u8(2),
            loopError = u8(3),
            middleHex = if (p.size >= 22) p.copyOfRange(4, 22).hex() else null,
            lastLoopCompletePumpSeconds = ts,
            notificationAudioBits = u8(26),
            expectedLength = p.size == LOOP_STATUS_PAYLOAD_BYTES,
        )
    }

    /**
     * One `cgmStatus` push. The layout (`CgmStatusMessage_13_66`: three length bytes, then glucose
     * rate/value/timestamp, alert bitfields, …) has no recovered widths, so only raw bytes and a
     * corpus-pattern check are offered.
     */
    data class CgmStatus(
        val payloadHex: String,
        val length: Int,
        /**
         * True when the payload matches one of the two idle patterns every corpus push had on a pump
         * with no CGM paired: all zero except optionally byte 19 = 0x04, with bytes 20..23 = FF FF FF FF.
         * False means "something CGM-related changed" — capture it, do not interpret it.
         */
        val matchesNoCgmIdlePattern: Boolean,
        val expectedLength: Boolean,
    )

    fun decodeCgmStatus(p: ByteArray): CgmStatus = CgmStatus(
        payloadHex = p.hex(),
        length = p.size,
        matchesNoCgmIdlePattern = matchesNoCgmIdle(p),
        expectedLength = p.size == CGM_STATUS_PAYLOAD_BYTES,
    )

    private fun matchesNoCgmIdle(p: ByteArray): Boolean {
        if (p.size < 24) return false
        for (i in p.indices) {
            val b = p[i].toInt() and 0xFF
            val ok = when (i) {
                19 -> b == 0x00 || b == 0x04
                in 20..23 -> b == 0xFF
                else -> b == 0
            }
            if (!ok) return false
        }
        return true
    }

    private fun u32(p: ByteArray, i: Int): Long =
        (p[i].toLong() and 0xFF) or ((p[i + 1].toLong() and 0xFF) shl 8) or
            ((p[i + 2].toLong() and 0xFF) shl 16) or ((p[i + 3].toLong() and 0xFF) shl 24)

    private fun ByteArray.hex(): String = joinToString("") { "%02X".format(it) }
}
