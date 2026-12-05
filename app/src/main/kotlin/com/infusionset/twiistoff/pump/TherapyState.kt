package com.infusionset.twiistoff.pump

/**
 * `pumpStatus` bytes 26-29 `therapyState`: a u32 bit set of what the pump is running.
 *
 * The basal rate (bytes 42-43) reads 0 both when basal is stopped and when the running pattern is in a
 * 0.00 U/h slot; bit [BASAL_PATTERN] tells them apart. After `stopBasal` the pattern bit stays set (with
 * [STOPPING]) for up to about 10 s, while the pump finishes the stop; basal has stopped once both are clear.
 * After the closed loop is switched off, an override runs on for about 4 s ([LOOP_OVERRIDE] with [AUTO_MODE]).
 */
object TherapyState {
    const val SELF_TEST = 0x0001L
    const val CANNULA_FILL = 0x0002L
    const val BASAL_PATTERN = 0x0004L
    const val TEMP_BASAL = 0x0008L
    const val NORMAL_BOLUS = 0x0020L
    const val EXTENDED_BOLUS = 0x0100L
    const val LOOP_OVERRIDE = 0x0400L
    const val AUTO_MODE = 0x0800L
    /** Priming, or a delivery stop in progress. */
    const val STOPPING = 0x2000L
    const val CLOSED_LOOP = 0x4000L

    private val NAMES = listOf(
        SELF_TEST to "self-test",
        CANNULA_FILL to "cannula fill",
        BASAL_PATTERN to "basal pattern",
        TEMP_BASAL to "temp basal",
        NORMAL_BOLUS to "bolus",
        EXTENDED_BOLUS to "extended bolus",
        LOOP_OVERRIDE to "loop override",
        AUTO_MODE to "auto mode",
        STOPPING to "priming or stopping",
        CLOSED_LOOP to "closed loop",
    )

    /**
     * Basal is running: the pattern (also in a 0.00 U/h slot), a temp basal or a loop override. With no
     * `therapyState` decoded yet, falls back to basal rate > 0.
     */
    fun basalRunning(therapyState: Long?, basalRateUe2: Int?): Boolean =
        if (therapyState != null) therapyState and (BASAL_PATTERN or TEMP_BASAL or LOOP_OVERRIDE) != 0L
        else (basalRateUe2 ?: 0) > 0

    /** Words for the bits set, e.g. "basal pattern, bolus"; unknown bits as hex; "nothing running" for 0. */
    fun describe(therapyState: Long): String {
        if (therapyState == 0L) return "nothing running"
        val known = NAMES.filter { therapyState and it.first != 0L }.map { it.second }
        val rest = therapyState and NAMES.fold(0L) { acc, p -> acc or p.first }.inv()
        return (known + if (rest != 0L) listOf("0x%X".format(rest)) else emptyList()).joinToString(", ")
    }
}
