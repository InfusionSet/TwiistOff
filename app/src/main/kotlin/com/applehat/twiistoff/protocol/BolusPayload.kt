package com.applehat.twiistoff.protocol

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

    fun build(units: String, nowMs: Long = System.currentTimeMillis()): ByteArray =
        buildUe2(((units.toDoubleOrNull() ?: 0.0) * 100.0).toInt().coerceIn(0, 0xFFFF), nowMs)

    fun buildUe2(ue2: Int, nowMs: Long = System.currentTimeMillis()): ByteArray {
        val out = ByteArray(17)
        put16(out, 0, 0)                       // glucoseValue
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

    fun hex(units: String): String = build(units).joinToString("") { "%02X".format(it) }

    private fun put16(dst: ByteArray, at: Int, v: Int) {
        dst[at] = (v and 0xFF).toByte()
        dst[at + 1] = ((v shr 8) and 0xFF).toByte()
    }
}
