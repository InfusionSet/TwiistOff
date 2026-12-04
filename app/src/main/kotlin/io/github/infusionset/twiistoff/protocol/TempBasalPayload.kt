package io.github.infusionset.twiistoff.protocol

/**
 * Payload builders and status decoding for the pump's temporary-basal commands.
 *
 * **Verified live on the bench pump (S/N <pump-serial>, saline, off-body)** — see
 * `docs/driver/delivery.md` §"Temporary basal". The pump has two temp-basal
 * forms and a stop; both forms were accepted by the firmware:
 *
 * ```
 * 0x8102 temporaryOverrideBasal   Therapy : token(2) || rate_UE2PerHour(2 LE)   || duration_minutes(2 LE)
 * 0x8101 temporaryModifyBasal     Therapy : token(2) || adjustmentPercent(2 LE)  || duration_minutes(2 LE)
 * 0x8104 stopTempBasal            Therapy : token(2)
 * ```
 *
 * Accepted value ranges measured on this firmware (NACK `0x13EE` `NackRangeCheckFailed` outside):
 *  - absolute rate: **0 is accepted** as a special zero-rate command, otherwise **10..2200**
 *    (0.10..22.00 U/h). Rates 1..9 are refused; `debug2` carried the rate and `debug3` the 2200 limit.
 *  - duration: **30..1440 minutes**. 29 and 1441 are refused with `debug1` = the duration.
 *  - a second temp-basal command while one is running is refused with `0x13ED` `NackBadSequence`;
 *    cancel with `stopTempBasal` first, then set the replacement (verified live on both forms).
 *
 * These builders validate the measured bounds and throw [IllegalArgumentException] with an
 * actionable message; the REST layer and the Home card convert that into a plain-language error
 * before any bytes reach the pump.
 *
 * The pump reports the active temp basal in `pumpStatus` bytes 41/42-43/46-51/68-69; see
 * [TempBasalStatus.decode] (also unit-tested against captured payloads).
 */
object TempBasalPayload {

    const val OPCODE_TEMP_OVERRIDE = 0x8102
    const val OPCODE_TEMP_MODIFY = 0x8101
    const val OPCODE_STOP_TEMP = 0x8104

    const val RESPONSE_TEMP_OVERRIDE = 0x8182
    const val RESPONSE_TEMP_MODIFY = 0x8181
    const val RESPONSE_STOP_TEMP = 0x8184

    const val MIN_RATE_UE2_PER_HOUR = 10
    const val MAX_RATE_UE2_PER_HOUR = 2200
    const val MIN_DURATION_MINUTES = 30
    const val MAX_DURATION_MINUTES = 1440

    /** `0x8102` value (payload after the therapy-number prefix): rate U/h x100, duration minutes. */
    fun overrideValue(rateUe2PerHour: Int, durationMinutes: Int): ByteArray {
        require(rateUe2PerHour == 0 || rateUe2PerHour in MIN_RATE_UE2_PER_HOUR..MAX_RATE_UE2_PER_HOUR) {
            val low = MIN_RATE_UE2_PER_HOUR / 100.0
            val high = MAX_RATE_UE2_PER_HOUR / 100.0
            "Temp basal rate must be 0 or %.2f-%.2f U/h (the pump refused this rate; it must be %.2f-%.2f or exactly 0)"
                .format(low, high, low, high)
        }
        require(durationMinutes in MIN_DURATION_MINUTES..MAX_DURATION_MINUTES) {
            "Temp basal duration must be %d-%d minutes (the pump refused this duration)"
                .format(MIN_DURATION_MINUTES, MAX_DURATION_MINUTES)
        }
        return le16(rateUe2PerHour) + le16(durationMinutes)
    }

    /**
     * `0x8101` value: percent of the programmed basal pattern, duration minutes.
     *
     * The pump accepts **0-200 %** and refuses 201 % and above with `0x13EE` (range check; the NACK debug
     * fields carry duration, percent, max basal and the programmed rate). 0 % is a zero temp basal.
     */
    const val MIN_PERCENT = 0
    const val MAX_PERCENT = 200

    fun modifyValue(percent: Int, durationMinutes: Int): ByteArray {
        require(percent in MIN_PERCENT..MAX_PERCENT) { "Temp basal percent must be 0-200 % (the pump refuses 201 % and above)" }
        require(durationMinutes in MIN_DURATION_MINUTES..MAX_DURATION_MINUTES) {
            "Temp basal duration must be %d-%d minutes (the pump refused this duration)"
                .format(MIN_DURATION_MINUTES, MAX_DURATION_MINUTES)
        }
        return le16(percent) + le16(durationMinutes)
    }

    private fun le16(v: Int): ByteArray =
        byteArrayOf((v and 0xFF).toByte(), ((v shr 8) and 0xFF).toByte())
}

/**
 * The temp-basal block of a live `pumpStatus` (0x0200) payload.
 *
 * Offsets (96-byte `PumpStatusMessage_13_68`; docs/driver/status-fields.md §5, verified
 * live 2026-11-30):
 *
 * | off | size | field | live value during a temp basal |
 * |-----|------|-------|-------------------------------|
 * | 41  | i8   | `netBasalRate_percent` | e.g. -75 (a 0.50 U/h overlay on a 2.00 U/h pattern) |
 * | 42  | u16  | `basalRate_UE2` | the **actual delivered rate**, e.g. 50 = 0.50 U/h |
 * | 46  | u16  | `tempBasalDurationRequested_minutes` | set duration (30..1440) |
 * | 48  | u16  | `tempBasalDurationRemaining_minutes` | counts down every pump minute |
 * | 50  | u16  | `tempBasalModifier_percent` | **0 for a `0x8102` absolute override**; e.g. 50 for a 50 % `0x8101` |
 * | 68  | i16  | `netBasalRate_UE2PerHour` | signed delta vs the programmed rate (temp - programmed) |
 */
data class TempBasalStatus(
    val basalRateUe2: Int,
    val requestedMinutes: Int,
    val remainingMinutes: Int,
    val modifierPercent: Int,
    val netBasalRatePercent: Int,
    val netBasalRateUe2PerHour: Int,
) {
    /** True while the pump reports a temp basal (requested duration set and time left, or a percent modifier). */
    val active: Boolean get() = requestedMinutes > 0 && remainingMinutes > 0

    /** True when this was started by the absolute opcode `0x8102` (no percent modifier). */
    val absoluteOverride: Boolean get() = active && modifierPercent == 0

    companion object {
        /**
         * Decode the temp-basal block, or null when the payload is too short to carry it.
         * Shared by [io.github.infusionset.twiistoff.pump.PumpLink] and the unit tests.
         */
        fun decode(p: ByteArray): TempBasalStatus? {
            if (p.size < 70) return null
            fun u16(i: Int) = (p[i].toInt() and 0xFF) or ((p[i + 1].toInt() and 0xFF) shl 8)
            fun i16(i: Int) = u16(i).toShort().toInt()
            return TempBasalStatus(
                basalRateUe2 = u16(42),
                requestedMinutes = u16(46),
                remainingMinutes = u16(48),
                modifierPercent = u16(50),
                netBasalRatePercent = p[41].toInt(), // i8 is widened to Int by caller-side masking
                netBasalRateUe2PerHour = i16(68),
            )
        }
    }
}
