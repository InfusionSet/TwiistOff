package com.applehat.twiistoff.pump

import android.content.Context

/**
 * Persisted therapy settings (the scalar parts the app can write and verify).
 *
 * Defaults are a set of values the pump accepted on the bench on 2026-11-28
 * (`verifyTherapySettings` → 01). Once the user saves a value here it becomes the app's
 * record, and that record is what `verifyTherapySettings` (0x800F) is compared against.
 *
 * Units on the wire are hundredths: U/h x100, U x100, mg/dL x100.
 */
class SettingsStore(context: Context) {

    private val prefs = context.getSharedPreferences("pump_settings", Context.MODE_PRIVATE)

    data class Scalars(
        val maxBasalUe2: Int = 2200,      // 22.00 U/h
        val maxBolusUe2: Int = 600,       // 6.00 U
        val safetyLimitE2: Int = 7900,    // 79.0 mg/dL
        val preMealLowE2: Int = 8000,     // 80.0
        val preMealHighE2: Int = 8000,
        val workoutLowE2: Int = 12000,    // 120.0
        val workoutHighE2: Int = 14000,   // 140.0
        val insulinModel: Int = 1,
    )

    fun scalars(): Scalars = Scalars(
        maxBasalUe2 = prefs.getInt("maxBasalUe2", 2200),
        maxBolusUe2 = prefs.getInt("maxBolusUe2", 600),
        safetyLimitE2 = prefs.getInt("safetyLimitE2", 7900),
        preMealLowE2 = prefs.getInt("preMealLowE2", 8000),
        preMealHighE2 = prefs.getInt("preMealHighE2", 8000),
        workoutLowE2 = prefs.getInt("workoutLowE2", 12000),
        workoutHighE2 = prefs.getInt("workoutHighE2", 14000),
        insulinModel = prefs.getInt("insulinModel", 1),
    )

    /**
     * Whether this app has ever written a max-bolus value (so the UI can say "what this app last
     * wrote" honestly, versus falling back to a labelled safety cap). [save] persists the whole
     * scalar record, so this becomes true once any settings save has happened.
     */
    fun maxBolusConfigured(): Boolean = prefs.contains("maxBolusUe2")

    fun save(s: Scalars) {
        prefs.edit()
            .putInt("maxBasalUe2", s.maxBasalUe2)
            .putInt("maxBolusUe2", s.maxBolusUe2)
            .putInt("safetyLimitE2", s.safetyLimitE2)
            .putInt("preMealLowE2", s.preMealLowE2)
            .putInt("preMealHighE2", s.preMealHighE2)
            .putInt("workoutLowE2", s.workoutLowE2)
            .putInt("workoutHighE2", s.workoutHighE2)
            .putInt("insulinModel", s.insulinModel)
            .apply()
    }

    /** Build the full settings record from the persisted scalars and patterns. */
    fun values(): TherapySettings.Values {
        val s = scalars()
        return TherapySettings.Values(
            basal = loadPattern("basal", 200),
            isf = loadPattern("isf", 0x0708),
            carbs = loadPattern("carbs", 0x001F),
            targetSleep = loadPattern("targetSleep", 0x2710, first = 0x2328),
            targetActive = loadPattern("targetActive", 0x2710, first = 0x2328),
            deliveryLimits = le16(s.maxBasalUe2) + le16(s.maxBolusUe2),
            loopConfig = le16(s.safetyLimitE2) + le16(s.preMealLowE2) + le16(s.preMealHighE2) +
                le16(s.workoutLowE2) + le16(s.workoutHighE2),
            insulinModel = s.insulinModel.toByte(),
        )
    }

    /** 48-slot pattern, persisted as a comma-separated list of u16 values. */
    fun loadPattern(key: String, default: Int, first: Int? = null): ShortArray {
        val raw = prefs.getString("p_$key", null)
        val values = ShortArray(48) { i -> if (i == 0 && first != null) first.toShort() else default.toShort() }
        if (raw.isNullOrBlank()) return values
        val parts = raw.split(",")
        for (i in 0 until minOf(48, parts.size)) {
            parts[i].toIntOrNull()?.let { values[i] = it.toShort() }
        }
        return values
    }

    fun savePattern(key: String, values: ShortArray) {
        prefs.edit().putString("p_$key", values.joinToString(",") { it.toInt().toString() }).apply()
    }

    /** Wire payload for a pattern write, matching the app's trailer layouts. */
    fun patternPayload(kind: PatternKind): ByteArray {
        val v = values()
        val s = scalars()
        return when (kind) {
            // 0x8019: values48 || maxBasalRate(u16) || crc16(values48)
            PatternKind.Basal -> bytesOf(v.basal) + le16(s.maxBasalUe2) + le16(TherapySettings.crc16Mcrf4xx(bytesOf(v.basal)))
            // 0x801B: values48 || crc16(values48)
            PatternKind.Isf -> bytesOf(v.isf) + le16(TherapySettings.crc16Mcrf4xx(bytesOf(v.isf)))
            // 0x801D: values48 || crc16(values48) || maxBasalRate(u16)
            PatternKind.Carb -> bytesOf(v.carbs) + le16(TherapySettings.crc16Mcrf4xx(bytesOf(v.carbs))) + le16(s.maxBasalUe2)
            // 0x800D: lower48 || crc || upper48 || crc
            PatternKind.Targets -> bytesOf(v.targetSleep) + le16(TherapySettings.crc16Mcrf4xx(bytesOf(v.targetSleep))) +
                bytesOf(v.targetActive) + le16(TherapySettings.crc16Mcrf4xx(bytesOf(v.targetActive)))
        }
    }

    enum class PatternKind(val opcode: Int, val label: String, val unit: String, val key: String) {
        Basal(0x8019, "Basal pattern", "U/h", "basal"),
        Isf(0x801B, "Insulin sensitivity", "mg/dL/U", "isf"),
        Carb(0x801D, "Carb ratio", "g/U", "carbs"),
        Targets(0x800D, "Glucose targets", "mg/dL", "targetSleep"),
    }

    private fun bytesOf(v: ShortArray): ByteArray {
        val out = ByteArray(v.size * 2)
        v.forEachIndexed { i, s ->
            out[i * 2] = (s.toInt() and 0xFF).toByte()
            out[i * 2 + 1] = ((s.toInt() shr 8) and 0xFF).toByte()
        }
        return out
    }

    /** Wire payloads for the three scalar writes. */
    fun deliveryLimitsPayload(): ByteArray =
        le16(scalars().maxBasalUe2) + le16(scalars().maxBolusUe2)

    fun loopConfigPayload(): ByteArray {
        val s = scalars()
        return le16(s.safetyLimitE2) + le16(s.preMealLowE2) + le16(s.preMealHighE2) +
            le16(s.workoutLowE2) + le16(s.workoutHighE2)
    }

    private fun le16(v: Int) = byteArrayOf((v and 0xFF).toByte(), ((v shr 8) and 0xFF).toByte())
}
