package io.github.infusionset.twiistoff.protocol

/**
 * Bolus delivery payload (`performSimpleCorrectionBolusCalculator`, 0x8400).
 *
 * The pump's calculator message IS the delivery command. Layout (17 bytes, no therapy prefix):
 *
 * ```
 * 0-1  glucoseValue_mgPerdLE2
 * 2-3  recommendedBolus_UE2
 * 4-5  normalBolus_UE2        <- the amount actually delivered (verified by measurement)
 * 6-7  activeInsulin_UE2
 * 8-9  targetRangeLow_mgPerdLE2
 * 10-11 targetRangeHigh_mgPerdLE2
 * 12-15 bolusCalcTime_UTC (seconds since 2008-01-01)
 * 16   targetOverrideActive
 * ```
 *
 * Verified on the bench 2026-11-30: 0.37 U -> wire bytes `25 00` -> pump reported requested 37,
 * delivered 37 and lastBolus 37. 1.00 U -> 100/100, 5.00 U -> 500, 0.50 U -> 50.
 *
 * The non-amount fields are fixed values; they do not affect
 * the delivered volume (proven by delivering several different amounts), but their semantics are not
 * individually verified.
 */
object BolusPayload {

    const val EPOCH_2008_SECONDS = 1199145600L

    /**
     * Smallest bolus the pump accepts, 0.01 U units: 0.05 U. Measured on the bench pump: 0.01, 0.02, 0.03 and
     * 0.04 U are refused `0x13EE` (range check, nothing logged); 0.05 U is accepted. Above it the pump takes
     * 0.01 U steps as sent (0.07 U is logged as 0.07 U delivered of 0.07 U requested).
     */
    const val MIN_BOLUS_UE2 = 5

    /** Why [ue2] cannot be sent as a bolus with this max bolus (0.01 U), or null when it can. */
    fun amountProblem(ue2: Int, maxBolusUe2: Int): String? = when {
        ue2 <= 0 -> "Amount must be greater than 0"
        ue2 < MIN_BOLUS_UE2 -> "Below the pump's smallest bolus (%.2f U)".format(MIN_BOLUS_UE2 / 100.0)
        ue2 > maxBolusUe2 -> "Above the max bolus (%.2f U)".format(maxBolusUe2 / 100.0)
        else -> null
    }

    /**
     * Units text -> 0.01 U steps, rounded half-up to the hundredth (1.15 -> 115, 0.125 -> 13), exactly:
     * decimal arithmetic, since `1.15 * 100.0` is 114.999... and truncating it would deliver 1.14 U.
     * Null when [units] is not a number or is outside 0..655.35 U.
     */
    fun unitsToUe2(units: String): Int? {
        val ue2 = units.trim().toBigDecimalOrNull()
            ?.movePointRight(2)
            ?.setScale(0, java.math.RoundingMode.HALF_UP)
            ?: return null
        if (ue2.signum() < 0 || ue2 > java.math.BigDecimal(0xFFFF)) return null
        return ue2.toInt()
    }

    /** Correction-bolus value for [units] (rounded by [unitsToUe2]); an unparsable amount is 0. */
    fun build(units: String, nowMs: Long = System.currentTimeMillis()): ByteArray =
        buildUe2(unitsToUe2(units) ?: 0, nowMs)

    fun buildUe2(ue2: Int, nowMs: Long = System.currentTimeMillis(), bgE2: Int = 0): ByteArray {
        val out = ByteArray(17)
        put16(out, 0, bgE2)                    // glucoseValue (0 = none; a BG makes the pump log 0x0082, category 3)
        put16(out, 2, 0)                       // recommendedBolus
        put16(out, 4, ue2)                     // normalBolus (delivered)
        put16(out, 6, 0x0025)                  // activeInsulin (captured default 0.37 U)
        put16(out, 8, 0x2328)                  // target low 90.00 mg/dL
        put16(out, 10, 0x2328)                 // target high 90.00 mg/dL
        val secs = (nowMs / 1000L) - EPOCH_2008_SECONDS
        out[12] = (secs and 0xFF).toByte()
        out[13] = ((secs shr 8) and 0xFF).toByte()
        out[14] = ((secs shr 16) and 0xFF).toByte()
        out[15] = ((secs shr 24) and 0xFF).toByte()
        out[16] = 0                            // targetOverrideActive
        return out
    }

    /** `performSimpleMealCalculator` 0x8401 value. */
    const val MEAL_OPCODE = 0x8401

    /**
     * Meal calculator bolus (`0x8401`, 23 bytes after the therapy number): bg mg/dL x100 | carbs (whole g) |
     * recommended | normal (delivered) | extended | extendedMinutes | activeInsulin | targetLow | targetHigh |
     * calcTime u32 (2008 epoch) | override u8. The pump logs the meal as `0x007E` (its event id is the meal id,
     * also returned in the `0x8481` reply) and assigns the bolus category: carbs only 2, BG + carbs 4.
     */
    fun buildMealUe2(ue2: Int, bgE2: Int, carbsGrams: Int, nowMs: Long = System.currentTimeMillis()): ByteArray {
        val out = ByteArray(23)
        put16(out, 0, bgE2)
        put16(out, 2, carbsGrams)
        put16(out, 4, 0)
        put16(out, 6, ue2)
        put16(out, 8, 0)
        put16(out, 10, 0)
        put16(out, 12, 0)
        put16(out, 14, 0x2328)
        put16(out, 16, 0x2328)
        val secs = (nowMs / 1000L) - EPOCH_2008_SECONDS
        out[18] = (secs and 0xFF).toByte()
        out[19] = ((secs shr 8) and 0xFF).toByte()
        out[20] = ((secs shr 16) and 0xFF).toByte()
        out[21] = ((secs shr 24) and 0xFF).toByte()
        out[22] = 0
        return out
    }

    fun hex(units: String): String = build(units).joinToString("") { "%02X".format(it) }

    private fun put16(dst: ByteArray, at: Int, v: Int) {
        dst[at] = (v and 0xFF).toByte()
        dst[at + 1] = ((v shr 8) and 0xFF).toByte()
    }
}
