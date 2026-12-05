package com.infusionset.twiistoff.protocol

/**
 * Decoders for the two other pump status pushes:
 * `loopStatus` (0x8705) and `cgmStatus` (0x8304). `pumpStatus` (0x0200) is decoded in `PumpLink`.
 *
 * `loopStatus` is a 27-byte payload with every offset known: ringColor 0, ringGrayReason 1,
 * calculationStage 2, loopError 3, notice / alert / urgent-alert u16 at 4 / 6 / 8, workout and pre-meal
 * flags 10 / 11, glucose target override (u32 start, u16 minutes, u16 low, u16 high) 12-21,
 * lastLoopCompleteTime u32 22-25, notificationAudioBitField 26 (no reserved byte on the wire). Fitted on
 * 2,342 pushes; the middle fields were 0 throughout (closed loop off), so do not gate therapy on them.
 * `cgmStatus` keeps raw bytes (the CGM string block is not split). See docs/driver/status-fields.md.
 */
object StatusPushes {

    const val LOOP_STATUS_OPCODE = 0x8705
    const val CGM_STATUS_OPCODE = 0x8304
    const val PUMP_STATUS_OPCODE = 0x0200

    /** The three pushes the pump sends on the command channel. */
    val PUSH_OPCODES: Set<Int> = setOf(PUMP_STATUS_OPCODE, CGM_STATUS_OPCODE, LOOP_STATUS_OPCODE)

    /**
     * Which pushes get an answer (`opcode + 0x80`, echoing the push's seq) when answering is on. The pump
     * sends one push at a time and resends it every ~5 s until it is answered (its engineering log says
     * "Retry Pump Status send" or "Retry CGM Status send" each time); the next push waits behind it. So a
     * client that answers the pumpStatus push alone gets the cgmStatus push resent every 5 s and no new
     * status. A client that answers nothing gets the same status every 5 s and no cgmStatus or loopStatus.
     * By default all three are answered; [answerSet] narrows it for a bench test.
     */
    fun shouldAnswer(opcode: Int, answerSet: Set<Int> = PUSH_OPCODES): Boolean = opcode in answerSet

    /**
     * Parse the `answer=` list of a REST arm: null, empty or `all` = all three pushes; otherwise hex opcodes
     * separated by commas (`0200,8304`), each one of [PUSH_OPCODES]. Throws IllegalArgumentException otherwise.
     */
    fun answerSet(spec: String?): Set<Int> {
        val s = spec?.trim().orEmpty()
        if (s.isEmpty() || s.equals("all", ignoreCase = true)) return PUSH_OPCODES
        return s.split(',').map { it.trim().removePrefix("0x").removePrefix("0X") }.filter { it.isNotEmpty() }.map {
            val op = it.toIntOrNull(16) ?: throw IllegalArgumentException("answer: '$it' is not a hex opcode")
            require(op in PUSH_OPCODES) { "answer: 0x%04X is not a push (0200, 8304, 8705)".format(op) }
            op
        }.toSet()
    }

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
        /** Bytes 4-5 / 6-7 / 8-9: loop notice, alert and urgent-alert bit fields (u16). */
        val noticeBits: Int? = null,
        val alertBits: Int? = null,
        val urgentAlertBits: Int? = null,
        /** Bytes 10 / 11: workout preset / pre-meal preset active. */
        val workoutPresetActive: Boolean? = null,
        val preMealActive: Boolean? = null,
        /** Bytes 12-15: glucose target override start (u32, pump epoch); 16-17 duration (min); 18-19 / 20-21 low / high (mg/dL x100). */
        val targetOverrideStartPumpSeconds: Long? = null,
        val targetOverrideMinutes: Int? = null,
        val targetOverrideLowE2: Int? = null,
        val targetOverrideHighE2: Int? = null,
    ) {
        /** `ringColor` name (0 gray, 1 green; others by number). */
        val ringColorName: String? get() = ringColor?.let { RING_COLOR.getOrElse(it) { "color $it" } }

        /** `ringGrayReason` name. */
        val grayReasonName: String? get() = ringGrayReason?.let { GRAY_REASON.getOrElse(it) { "reason $it" } }

        /** `calculationStage` name. */
        val calculationStageName: String? get() = calculationStage?.let { CALCULATION_STAGE.getOrElse(it) { "stage $it" } }

        /** Unix seconds of [lastLoopCompletePumpSeconds], or null when absent/zero. */
        val lastLoopCompleteUnixSeconds: Long?
            get() = lastLoopCompletePumpSeconds?.takeIf { it > 0 }?.let { it + PUMP_EPOCH_UNIX }

        /** True when every byte is zero apart from the leading enum bytes: no loop activity recorded. */
        val looksIdle: Boolean
            get() = (lastLoopCompletePumpSeconds ?: 0L) == 0L && middleHex?.all { it == '0' } != false
    }

    /** `ringColor` values seen (0 gray, 1 green). */
    val RING_COLOR = listOf("gray", "green")

    /** `ringGrayReason` values. */
    val GRAY_REASON = listOf("Initializing", "Basal Idle", "Waiting for Loop Complete", "Waiting for Glucose", "N/A")

    /** `calculationStage` values. */
    val CALCULATION_STAGE = listOf("completed", "calculating")

    fun decodeLoopStatus(p: ByteArray): LoopStatus {
        fun u8(i: Int): Int? = if (i < p.size) p[i].toInt() and 0xFF else null
        fun u16(i: Int): Int? = if (i + 1 < p.size) (p[i].toInt() and 0xFF) or ((p[i + 1].toInt() and 0xFF) shl 8) else null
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
            noticeBits = u16(4),
            alertBits = u16(6),
            urgentAlertBits = u16(8),
            workoutPresetActive = u8(10)?.let { it != 0 },
            preMealActive = u8(11)?.let { it != 0 },
            targetOverrideStartPumpSeconds = if (p.size >= 16) u32(p, 12) else null,
            targetOverrideMinutes = u16(16),
            targetOverrideLowE2 = u16(18),
            targetOverrideHighE2 = u16(20),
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
