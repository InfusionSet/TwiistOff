package com.infusionset.twiistoff.pump

/**
 * Every therapy setting TwiistOff writes to the pump, in one record, plus the wire encoders, the
 * `verifyTherapySettings` record built from the same values, and a JSON export format.
 *
 * Pure Kotlin (no Android imports) so the encoders and bounds are unit-tested.
 *
 * Why one record: the pump cannot read its settings back. `verifyTherapySettings` (0x800F) only answers
 * whether the pump's stored settings equal the 42-byte record the app sends, so the values written by
 * "Configure pump" and the values verified afterwards must come from the same place. This class is that
 * place; [SettingsStore] persists it.
 *
 * Wire units: `_UE2` = hundredths of a unit, `_E2` = hundredths of mg/dL. All multi-byte values are
 * little-endian. Each value below is what follows the 2-byte therapy number.
 *
 * Defaults ([DEFAULTS]) are the bench defaults: conservative delivery limits, low-insulin alert 20 U,
 * cassette-change reminder on at 72 h, one-button bolus on, audio level 1 (low), CGM signal-loss alert
 * off, closed loop off. [BENCH_REPLAY] is the set a bench pump was configured with before this record
 * existed (max basal 22.00 U/h, max bolus 6.00 U, low-insulin off, one-button bolus off, audio level 3,
 * CGM signal-loss on, reminder off at 49 h); load it when the pump holds those values and should not be
 * rewritten.
 */
data class PumpSettings(
    /** 0x8000 pump-idle (no-delivery) alert, minutes. */
    val idleAlertMinutes: Int = 15,
    /** 0x8004 low-insulin alert threshold, 0.01 U; 0 = off. */
    val lowInsulinUe2: Int = 2000,
    /** 0x8007 walk-away timeout (phone out of range), minutes; 0 = off. */
    val walkawayMinutes: Int = 0,
    /** 0x8008 one-button bolus (bolus from the pump's own button). */
    val oneButtonBolus: Boolean = true,
    /** 0x8016 quiet mode. */
    val quietMode: Boolean = false,
    /** 0x8016 audio level: 1 low, 2 medium, 3 high. */
    val audioLevel: Int = 1,
    /** 0x8011 CGM signal-loss alert: minutes and enabled. */
    val cgmSignalLossMinutes: Int = 40,
    val cgmSignalLossEnabled: Boolean = false,
    /** 0x8012 CGM low-glucose alert, mg/dL x100, and enabled. */
    val cgmLowAlertE2: Int = 7000,
    val cgmLowAlertEnabled: Boolean = true,
    /** 0x8013 CGM high-glucose alert, mg/dL x100, and enabled. */
    val cgmHighAlertE2: Int = 25000,
    val cgmHighAlertEnabled: Boolean = true,
    /** 0x8014 glucose display range, mg/dL x100. */
    val displayLowE2: Int = 7000,
    val displayHighE2: Int = 18000,
    /** 0x8017 cassette-change reminder: enabled and hours (48-72). A pump notice, not a forced change. */
    val cassetteReminderEnabled: Boolean = true,
    val cassetteReminderHours: Int = 72,
    /** 0x8700 loop configuration, mg/dL x100. */
    val safetyLimitE2: Int = 7900,
    val preMealLowE2: Int = 8000,
    val preMealHighE2: Int = 8000,
    val workoutLowE2: Int = 12000,
    val workoutHighE2: Int = 14000,
    /** 0x8009 the pump's own closed loop. Off: with it on, the pump doses by itself, even without a CGM. */
    val closedLoop: Boolean = false,
    /** 0x8019 basal pattern, 48 half-hour slots from midnight, 0.01 U/h. */
    val basal: List<Int> = List(SLOTS) { 200 },
    /** 0x801B insulin sensitivity, 48 slots, mg/dL per U x100. */
    val isf: List<Int> = List(SLOTS) { 1800 },
    /** 0x801D carb ratio, 48 slots, g per U x10. */
    val carbRatio: List<Int> = List(SLOTS) { 31 },
    /** 0x800D glucose target pattern, lower block, 48 slots, mg/dL x100. */
    val targetLow: List<Int> = List(SLOTS) { if (it == 0) 9000 else 10000 },
    /** 0x800D glucose target pattern, upper block, 48 slots, mg/dL x100. */
    val targetHigh: List<Int> = List(SLOTS) { if (it == 0) 9000 else 10000 },
    /** 0x800A delivery limits: maximum basal rate (0.01 U/h) and maximum bolus (0.01 U). */
    val maxBasalUe2: Int = 500,
    val maxBolusUe2: Int = 500,
    /** 0x800C insulin model: 1 = Humalog/Novolog adult, 0 = Humalog/Novolog child. */
    val insulinModel: Int = 1,
) {

    /** One pushed setting. [ordinal] order is the order "Configure pump" writes them in. */
    enum class Setting(
        val opcode: Int,
        val title: String,
        /** Length of the value after the therapy number, in bytes. */
        val valueLength: Int,
        /** True when the 42-byte verify record carries this setting (so a change needs a re-verify). */
        val inVerifyRecord: Boolean,
        /** True when the app exposes an editor for it. */
        val editable: Boolean = true,
    ) {
        IDLE_ALERT(0x8000, "Pump-idle alert", 2, false),
        LOW_INSULIN(0x8004, "Low insulin alert", 2, true),
        WALKAWAY(0x8007, "Walk-away alert", 1, true),
        ONE_BUTTON_BOLUS(0x8008, "One-button bolus", 1, true),
        AUDIO(0x8016, "Pump audio", 2, true),
        CGM_SIGNAL_LOSS(0x8011, "CGM signal-loss alert", 3, true),
        CGM_LOW_ALERT(0x8012, "CGM low-glucose alert", 3, true),
        CGM_HIGH_ALERT(0x8013, "CGM high-glucose alert", 3, true),
        DISPLAY_RANGE(0x8014, "Glucose display range", 4, true),
        CASSETTE_REMINDER(0x8017, "Cassette change reminder", 2, false),
        CGM_SLEEP(0x801F, "CGM sleep schedule", 9, false, editable = false),
        LOOP_CONFIG(0x8700, "Loop targets", 10, true),
        CLOSED_LOOP(0x8009, "Pump closed loop", 1, false),
        BASAL_PATTERN(0x8019, "Basal pattern", 100, true),
        ISF_PATTERN(0x801B, "Insulin sensitivity pattern", 98, true),
        CARB_PATTERN(0x801D, "Carb ratio pattern", 100, true),
        TARGET_PATTERN(0x800D, "Glucose target pattern", 196, true),
        DELIVERY_LIMITS(0x800A, "Delivery limits", 4, true),
        INSULIN_MODEL(0x800C, "Insulin model", 1, true),
        CGM_INFO(0x8310, "CGM info (no CGM)", 52, false, editable = false),
        ;

        /**
         * True when a verify `01` proves the pump holds this setting's whole value: the record carries every
         * byte of it (a pattern through its CRC) and the pump compares it. The record carries the quiet-mode
         * flag but not the audio level, and the signal-loss switch but not its minutes; and the pump answers
         * `01` whatever the low-insulin and walk-away fields hold. Those four are not proven.
         */
        val provenByVerify: Boolean
            get() = comparedByVerify && this != AUDIO && this != CGM_SIGNAL_LOSS

        /** True when the pump compares (part of) this setting in verify: a mismatch there makes it answer `00`. */
        val comparedByVerify: Boolean
            get() = inVerifyRecord && this != LOW_INSULIN && this != WALKAWAY

        companion object {
            fun byOpcode(opcode: Int): Setting? = entries.firstOrNull { it.opcode == opcode }
            fun byName(name: String): Setting? =
                entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: name.removePrefix("0x").toIntOrNull(16)?.let { byOpcode(it) }
        }
    }

    /** The value bytes (after the therapy number) for one setting. */
    fun encode(setting: Setting): ByteArray = when (setting) {
        Setting.IDLE_ALERT -> u16(idleAlertMinutes)
        Setting.LOW_INSULIN -> u16(lowInsulinUe2)
        Setting.WALKAWAY -> u8(walkawayMinutes)
        Setting.ONE_BUTTON_BOLUS -> u8(oneButtonBolus)
        Setting.AUDIO -> u8(quietMode) + u8(audioLevel)
        Setting.CGM_SIGNAL_LOSS -> u16(cgmSignalLossMinutes) + u8(cgmSignalLossEnabled)
        Setting.CGM_LOW_ALERT -> u16(cgmLowAlertE2) + u8(cgmLowAlertEnabled)
        Setting.CGM_HIGH_ALERT -> u16(cgmHighAlertE2) + u8(cgmHighAlertEnabled)
        Setting.DISPLAY_RANGE -> u16(displayLowE2) + u16(displayHighE2)
        Setting.CASSETTE_REMINDER -> u8(cassetteReminderEnabled) + u8(cassetteReminderHours)
        Setting.CGM_SLEEP -> CGM_SLEEP_FIXED.copyOf()
        Setting.LOOP_CONFIG -> u16(safetyLimitE2) + u16(preMealLowE2) + u16(preMealHighE2) + u16(workoutLowE2) + u16(workoutHighE2)
        Setting.CLOSED_LOOP -> u8(closedLoop)
        // values || maxBasalRate || crc
        Setting.BASAL_PATTERN -> slots(basal) + u16(maxBasalUe2) + u16(crc(basal))
        // values || crc
        Setting.ISF_PATTERN -> slots(isf) + u16(crc(isf))
        // values || crc || maxBasalRate
        Setting.CARB_PATTERN -> slots(carbRatio) + u16(crc(carbRatio)) + u16(maxBasalUe2)
        // lower values || crc || upper values || crc  (196 bytes)
        Setting.TARGET_PATTERN -> slots(targetLow) + u16(crc(targetLow)) + slots(targetHigh) + u16(crc(targetHigh))
        Setting.DELIVERY_LIMITS -> u16(maxBasalUe2) + u16(maxBolusUe2)
        Setting.INSULIN_MODEL -> u8(insulinModel)
        Setting.CGM_INFO -> ByteArray(Setting.CGM_INFO.valueLength)
    }

    /** Every write "Configure pump" sends, in order (the order that took a bench pump to `0x1FFF`). */
    fun configureWrites(): List<Pair<Setting, ByteArray>> = Setting.entries.map { it to encode(it) }

    /**
     * The 42-byte `verifyTherapySettings` record. `startBasal` (0x8100) sends the same 42 bytes after its
     * therapy number. 25 fields, little-endian:
     * ```
     * basalCrc carbCrc isfCrc lowTargetCrc highTargetCrc | maxBasal maxBolus lowInsulin |
     * safetyLimit preMealLow preMealHigh workoutLow workoutHigh |
     * u8 model oneButtonBolus walkaway unused quietMode cgmLossEnabled lowAlertEnabled highAlertEnabled |
     * lowAlert highAlert displayLow displayHigh
     * ```
     */
    fun verifyRecord(): ByteArray =
        u16(crc(basal)) + u16(crc(carbRatio)) + u16(crc(isf)) + u16(crc(targetLow)) + u16(crc(targetHigh)) +
            u16(maxBasalUe2) + u16(maxBolusUe2) + u16(lowInsulinUe2) +
            u16(safetyLimitE2) + u16(preMealLowE2) + u16(preMealHighE2) + u16(workoutLowE2) + u16(workoutHighE2) +
            u8(insulinModel) + u8(oneButtonBolus) + u8(walkawayMinutes) + u8(0) +
            u8(quietMode) + u8(cgmSignalLossEnabled) + u8(cgmLowAlertEnabled) + u8(cgmHighAlertEnabled) +
            u16(cgmLowAlertE2) + u16(cgmHighAlertE2) + u16(displayLowE2) + u16(displayHighE2)

    /** Every problem with these values, one line each; empty when the record may be written. */
    fun problems(): List<String> {
        val out = mutableListOf<String>()
        fun check(ok: Boolean, text: String) { if (!ok) out += text }
        check(idleAlertMinutes in IDLE_ALERT_CHOICES, "pump-idle alert must be one of $IDLE_ALERT_CHOICES minutes")
        check(lowInsulinUe2 in LOW_INSULIN_RANGE_UE2, "low-insulin alert must be off (0) or up to 100 U")
        check(walkawayMinutes in WALKAWAY_CHOICES, "walk-away alert must be off or one of ${WALKAWAY_CHOICES.filter { it > 0 }} minutes")
        check(audioLevel in 1..3, "audio level must be 1 (low), 2 (medium) or 3 (high)")
        check(cgmSignalLossMinutes in 1..0xFFFF, "CGM signal-loss minutes out of range")
        check(cassetteReminderHours in REMINDER_HOURS, "cassette reminder hours must be 48-72")
        check(insulinModel == 0 || insulinModel == 1, "insulin model must be 1 (adult) or 0 (child)")
        check(maxBasalUe2 in MAX_BASAL_RANGE, "max basal must be %.2f-%.2f U/h".format(MAX_BASAL_RANGE.first / 100.0, MAX_BASAL_RANGE.last / 100.0))
        check(maxBolusUe2 in MAX_BOLUS_RANGE, "max bolus must be %.2f-%.2f U".format(MAX_BOLUS_RANGE.first / 100.0, MAX_BOLUS_RANGE.last / 100.0))
        listOf(cgmLowAlertE2, cgmHighAlertE2, displayLowE2, displayHighE2, safetyLimitE2, preMealLowE2, preMealHighE2, workoutLowE2, workoutHighE2)
            .forEach { check(it in GLUCOSE_RANGE_E2, "glucose values must be 40-400 mg/dL (got %.0f)".format(it / 100.0)) }
        check(cgmLowAlertE2 < cgmHighAlertE2, "CGM low alert must be below the high alert")
        check(displayLowE2 < displayHighE2, "display range low must be below high")
        check(preMealLowE2 <= preMealHighE2, "pre-meal low must not exceed pre-meal high")
        check(workoutLowE2 <= workoutHighE2, "workout low must not exceed workout high")
        listOf("basal" to basal, "ISF" to isf, "carb ratio" to carbRatio, "target low" to targetLow, "target high" to targetHigh)
            .forEach { (name, p) -> check(p.size == SLOTS, "$name pattern must have $SLOTS slots (has ${p.size})") }
        if (basal.size == SLOTS) {
            val over = basal.indices.filter { basal[it] !in 0..maxBasalUe2 }
            check(over.isEmpty(), "basal slots ${over.joinToString { slotLabel(it) }} are above the max basal %.2f U/h".format(maxBasalUe2 / 100.0))
        }
        if (isf.size == SLOTS) check(isf.all { it in ISF_RANGE_E2 }, "ISF slots must be 1-400 mg/dL per U")
        if (carbRatio.size == SLOTS) check(carbRatio.all { it in CARB_RANGE_E1 }, "carb ratio slots must be 1.0-150.0 g per U")
        if (targetLow.size == SLOTS && targetHigh.size == SLOTS) {
            check((targetLow + targetHigh).all { it in TARGET_RANGE_E2 }, "glucose targets must be 60-250 mg/dL")
            check(targetLow.indices.all { targetLow[it] <= targetHigh[it] }, "each target slot's low must not exceed its high")
        }
        return out
    }

    /** A setting's value in words, for the editors and the configure report. */
    fun describe(setting: Setting): String = when (setting) {
        Setting.IDLE_ALERT -> "$idleAlertMinutes min"
        Setting.LOW_INSULIN -> if (lowInsulinUe2 == 0) "off" else "%.0f U".format(lowInsulinUe2 / 100.0)
        Setting.WALKAWAY -> if (walkawayMinutes == 0) "off" else "$walkawayMinutes min"
        Setting.ONE_BUTTON_BOLUS -> if (oneButtonBolus) "on" else "off"
        Setting.AUDIO -> (if (quietMode) "quiet mode on, " else "") + "level ${AUDIO_LEVEL_NAMES.getOrElse(audioLevel) { audioLevel.toString() }}"
        Setting.CGM_SIGNAL_LOSS -> (if (cgmSignalLossEnabled) "on" else "off") + ", $cgmSignalLossMinutes min"
        Setting.CGM_LOW_ALERT -> (if (cgmLowAlertEnabled) "on" else "off") + ", ${mgdl(cgmLowAlertE2)}"
        Setting.CGM_HIGH_ALERT -> (if (cgmHighAlertEnabled) "on" else "off") + ", ${mgdl(cgmHighAlertE2)}"
        Setting.DISPLAY_RANGE -> "${mgdl(displayLowE2)} - ${mgdl(displayHighE2)}"
        Setting.CASSETTE_REMINDER -> (if (cassetteReminderEnabled) "on" else "off") + ", $cassetteReminderHours h"
        Setting.CGM_SLEEP -> "schedule off (fixed)"
        Setting.LOOP_CONFIG -> "safety ${mgdl(safetyLimitE2)}, pre-meal ${mgdl(preMealLowE2)}-${mgdl(preMealHighE2)}, workout ${mgdl(workoutLowE2)}-${mgdl(workoutHighE2)}"
        Setting.CLOSED_LOOP -> if (closedLoop) "ON (the pump doses by itself)" else "off"
        Setting.BASAL_PATTERN -> patternSummary(basal) { "%.2f U/h".format(it / 100.0) }
        Setting.ISF_PATTERN -> patternSummary(isf) { "%.0f mg/dL/U".format(it / 100.0) }
        Setting.CARB_PATTERN -> patternSummary(carbRatio) { "%.1f g/U".format(it / 10.0) }
        Setting.TARGET_PATTERN -> "low " + patternSummary(targetLow) { mgdl(it) } + "; high " + patternSummary(targetHigh) { mgdl(it) }
        Setting.DELIVERY_LIMITS -> "max basal %.2f U/h, max bolus %.2f U".format(maxBasalUe2 / 100.0, maxBolusUe2 / 100.0)
        Setting.INSULIN_MODEL -> if (insulinModel == 0) "Humalog/Novolog child" else "Humalog/Novolog adult"
        Setting.CGM_INFO -> "no CGM (fixed)"
    }

    /** Units delivered by the basal pattern over one day. */
    fun basalTotalPerDayUe2(): Int = basal.sum() / 2

    /** Copy with slots [fromSlot, toSlotExclusive) of one pattern set to [value]. */
    fun withPatternRange(pattern: Pattern, fromSlot: Int, toSlotExclusive: Int, value: Int): PumpSettings {
        require(fromSlot in 0 until SLOTS && toSlotExclusive in (fromSlot + 1)..SLOTS) { "slot range must be inside 0..48 and non-empty" }
        fun edit(p: List<Int>) = p.mapIndexed { i, v -> if (i in fromSlot until toSlotExclusive) value else v }
        return when (pattern) {
            Pattern.BASAL -> copy(basal = edit(basal))
            Pattern.ISF -> copy(isf = edit(isf))
            Pattern.CARB -> copy(carbRatio = edit(carbRatio))
            Pattern.TARGET_LOW -> copy(targetLow = edit(targetLow))
            Pattern.TARGET_HIGH -> copy(targetHigh = edit(targetHigh))
        }
    }

    fun pattern(p: Pattern): List<Int> = when (p) {
        Pattern.BASAL -> basal
        Pattern.ISF -> isf
        Pattern.CARB -> carbRatio
        Pattern.TARGET_LOW -> targetLow
        Pattern.TARGET_HIGH -> targetHigh
    }

    fun withPattern(p: Pattern, values: List<Int>): PumpSettings = when (p) {
        Pattern.BASAL -> copy(basal = values)
        Pattern.ISF -> copy(isf = values)
        Pattern.CARB -> copy(carbRatio = values)
        Pattern.TARGET_LOW -> copy(targetLow = values)
        Pattern.TARGET_HIGH -> copy(targetHigh = values)
    }

    /** The five 48-slot patterns, with their wire scale (wire value = shown value x [scale]). */
    enum class Pattern(val title: String, val unit: String, val scale: Int, val decimals: Int, val setting: Setting) {
        BASAL("Basal", "U/h", 100, 2, Setting.BASAL_PATTERN),
        ISF("Insulin sensitivity", "mg/dL per U", 100, 0, Setting.ISF_PATTERN),
        CARB("Carb ratio", "g per U", 10, 1, Setting.CARB_PATTERN),
        TARGET_LOW("Glucose target (low)", "mg/dL", 100, 0, Setting.TARGET_PATTERN),
        TARGET_HIGH("Glucose target (high)", "mg/dL", 100, 0, Setting.TARGET_PATTERN),
        ;

        fun format(wire: Int): String = "%.${decimals}f".format(wire.toDouble() / scale)

        /** "1.5" -> 150 for basal; null when not a number. */
        fun parse(text: String): Int? = text.trim().toDoubleOrNull()?.let { Math.round(it * scale).toInt() }
    }

    // ---- Export / import ----------------------------------------------------------------------

    /** Export JSON (one object; patterns as arrays of wire values). */
    fun toJson(): String = buildString {
        append("{\n")
        append("  \"format\": \"$EXPORT_FORMAT\",\n")
        append("  \"version\": $EXPORT_VERSION")
        fields().forEach { (k, v) ->
            append(",\n  \"").append(k).append("\": ")
            when (v) {
                is Boolean -> append(v)
                is Int -> append(v)
                is List<*> -> append(v.joinToString(", ", "[", "]"))
                else -> error("unexpected field type")
            }
        }
        append("\n}\n")
    }

    private fun fields(): List<Pair<String, Any>> = listOf(
        "idleAlertMinutes" to idleAlertMinutes,
        "lowInsulinUe2" to lowInsulinUe2,
        "walkawayMinutes" to walkawayMinutes,
        "oneButtonBolus" to oneButtonBolus,
        "quietMode" to quietMode,
        "audioLevel" to audioLevel,
        "cgmSignalLossMinutes" to cgmSignalLossMinutes,
        "cgmSignalLossEnabled" to cgmSignalLossEnabled,
        "cgmLowAlertE2" to cgmLowAlertE2,
        "cgmLowAlertEnabled" to cgmLowAlertEnabled,
        "cgmHighAlertE2" to cgmHighAlertE2,
        "cgmHighAlertEnabled" to cgmHighAlertEnabled,
        "displayLowE2" to displayLowE2,
        "displayHighE2" to displayHighE2,
        "cassetteReminderEnabled" to cassetteReminderEnabled,
        "cassetteReminderHours" to cassetteReminderHours,
        "safetyLimitE2" to safetyLimitE2,
        "preMealLowE2" to preMealLowE2,
        "preMealHighE2" to preMealHighE2,
        "workoutLowE2" to workoutLowE2,
        "workoutHighE2" to workoutHighE2,
        "closedLoop" to closedLoop,
        "basal" to basal,
        "isf" to isf,
        "carbRatio" to carbRatio,
        "targetLow" to targetLow,
        "targetHigh" to targetHigh,
        "maxBasalUe2" to maxBasalUe2,
        "maxBolusUe2" to maxBolusUe2,
        "insulinModel" to insulinModel,
    )

    companion object {
        const val SLOTS = 48
        const val EXPORT_FORMAT = "twiistoff-pump-settings"
        const val EXPORT_VERSION = 1

        /** The bench defaults. */
        val DEFAULTS = PumpSettings()

        /** The values a bench pump was configured with before this record existed (see the class doc). */
        val BENCH_REPLAY = PumpSettings(
            idleAlertMinutes = 15,
            lowInsulinUe2 = 0,
            walkawayMinutes = 0,
            oneButtonBolus = false,
            quietMode = false,
            audioLevel = 3,
            cgmSignalLossMinutes = 40,
            cgmSignalLossEnabled = true,
            cassetteReminderEnabled = false,
            cassetteReminderHours = 49,
            maxBasalUe2 = 2200,
            maxBolusUe2 = 600,
        )

        /** Values the pump has accepted for the idle alert (minutes); "off" has no known encoding yet. */
        val IDLE_ALERT_CHOICES = listOf(15, 30, 60)

        /** Low-insulin threshold range, 0.01 U: 0 = off, up to 100.00 U (the pump refuses more). Chips offer common values. */
        val LOW_INSULIN_RANGE_UE2 = 0..10000
        val LOW_INSULIN_CHOICES_UE2 = listOf(0, 1000, 2000, 3500, 5000, 10000)

        /** Walk-away timeouts the pump has accepted (minutes); 0 = off. */
        val WALKAWAY_CHOICES = listOf(0, 5, 10, 15)

        val REMINDER_HOURS = 48..72
        val MAX_BASAL_RANGE = 5..2200
        val MAX_BOLUS_RANGE = 5..2500
        val GLUCOSE_RANGE_E2 = 4000..40000
        val ISF_RANGE_E2 = 100..40000
        val CARB_RANGE_E1 = 10..1500
        val TARGET_RANGE_E2 = 6000..25000

        val AUDIO_LEVEL_NAMES = listOf("?", "low", "medium", "high")

        /** 0x801F: start 22:00 (1320 min), end 06:00 (360 min), low 70, high 250 mg/dL, schedule off. */
        private val CGM_SLEEP_FIXED = byteArrayOf(0x28, 0x05, 0x68, 0x01, 0x58, 0x1B, 0xA8.toByte(), 0x61, 0x00)

        /** "07:30" for slot 15. */
        fun slotLabel(slot: Int): String = "%02d:%02d".format(slot / 2, (slot % 2) * 30)

        fun crc(values: List<Int>): Int = TherapySettings.crc16Mcrf4xx(slots(values))

        private fun slots(values: List<Int>): ByteArray {
            val out = ByteArray(values.size * 2)
            values.forEachIndexed { i, v ->
                out[i * 2] = (v and 0xFF).toByte()
                out[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
            }
            return out
        }

        private fun u16(v: Int) = byteArrayOf((v and 0xFF).toByte(), ((v shr 8) and 0xFF).toByte())
        private fun u8(v: Int) = byteArrayOf((v and 0xFF).toByte())
        private fun u8(v: Boolean) = byteArrayOf(if (v) 1 else 0)
        private fun mgdl(e2: Int) = "%.0f mg/dL".format(e2 / 100.0)

        private fun patternSummary(p: List<Int>, fmt: (Int) -> String): String {
            if (p.isEmpty()) return "empty"
            if (p.all { it == p[0] }) return fmt(p[0]) + " all day"
            val segments = mutableListOf<String>()
            var start = 0
            for (i in 1..p.size) {
                if (i == p.size || p[i] != p[start]) {
                    segments += "${slotLabel(start)} ${fmt(p[start])}"
                    start = i
                }
            }
            return segments.joinToString(", ")
        }

        /**
         * Parse an export made by [toJson]. Missing keys keep [base]'s value (so an older export still
         * imports); unknown keys are ignored. The result is validated with [problems].
         */
        fun fromJson(text: String, base: PumpSettings = DEFAULTS, requireHeader: Boolean = true): Result<PumpSettings> = runCatching {
            val obj = MiniJson.parseObject(text)
            if (requireHeader || obj.containsKey("format")) {
                require(obj["format"] == EXPORT_FORMAT) { "not a TwiistOff settings export (format must be \"$EXPORT_FORMAT\")" }
            }
            val version = (obj["version"] as? Long)?.toInt() ?: if (requireHeader) error("missing version") else EXPORT_VERSION
            require(version <= EXPORT_VERSION) { "export version $version is newer than this app understands ($EXPORT_VERSION)" }
            fun int(k: String, d: Int): Int = when (val v = obj[k]) {
                null -> d
                is Long -> v.toInt()
                else -> error("\"$k\" must be a number")
            }
            fun bool(k: String, d: Boolean): Boolean = when (val v = obj[k]) {
                null -> d
                is Boolean -> v
                else -> error("\"$k\" must be true or false")
            }
            fun list(k: String, d: List<Int>): List<Int> = when (val v = obj[k]) {
                null -> d
                is List<*> -> v.map { (it as? Long)?.toInt() ?: error("\"$k\" must hold numbers") }
                else -> error("\"$k\" must be an array")
            }
            val s = PumpSettings(
                idleAlertMinutes = int("idleAlertMinutes", base.idleAlertMinutes),
                lowInsulinUe2 = int("lowInsulinUe2", base.lowInsulinUe2),
                walkawayMinutes = int("walkawayMinutes", base.walkawayMinutes),
                oneButtonBolus = bool("oneButtonBolus", base.oneButtonBolus),
                quietMode = bool("quietMode", base.quietMode),
                audioLevel = int("audioLevel", base.audioLevel),
                cgmSignalLossMinutes = int("cgmSignalLossMinutes", base.cgmSignalLossMinutes),
                cgmSignalLossEnabled = bool("cgmSignalLossEnabled", base.cgmSignalLossEnabled),
                cgmLowAlertE2 = int("cgmLowAlertE2", base.cgmLowAlertE2),
                cgmLowAlertEnabled = bool("cgmLowAlertEnabled", base.cgmLowAlertEnabled),
                cgmHighAlertE2 = int("cgmHighAlertE2", base.cgmHighAlertE2),
                cgmHighAlertEnabled = bool("cgmHighAlertEnabled", base.cgmHighAlertEnabled),
                displayLowE2 = int("displayLowE2", base.displayLowE2),
                displayHighE2 = int("displayHighE2", base.displayHighE2),
                cassetteReminderEnabled = bool("cassetteReminderEnabled", base.cassetteReminderEnabled),
                cassetteReminderHours = int("cassetteReminderHours", base.cassetteReminderHours),
                safetyLimitE2 = int("safetyLimitE2", base.safetyLimitE2),
                preMealLowE2 = int("preMealLowE2", base.preMealLowE2),
                preMealHighE2 = int("preMealHighE2", base.preMealHighE2),
                workoutLowE2 = int("workoutLowE2", base.workoutLowE2),
                workoutHighE2 = int("workoutHighE2", base.workoutHighE2),
                closedLoop = bool("closedLoop", base.closedLoop),
                basal = list("basal", base.basal),
                isf = list("isf", base.isf),
                carbRatio = list("carbRatio", base.carbRatio),
                targetLow = list("targetLow", base.targetLow),
                targetHigh = list("targetHigh", base.targetHigh),
                maxBasalUe2 = int("maxBasalUe2", base.maxBasalUe2),
                maxBolusUe2 = int("maxBolusUe2", base.maxBolusUe2),
                insulinModel = int("insulinModel", base.insulinModel),
            )
            val problems = s.problems()
            require(problems.isEmpty()) { "the export has invalid values: " + problems.joinToString("; ") }
            s
        }
    }
}

/**
 * Minimal JSON reader for the settings export: one object whose values are numbers (integers), booleans,
 * strings or arrays of integers. Anything else is rejected. Kept here so the export has no Android
 * dependency and is unit-tested.
 */
internal object MiniJson {
    fun parseObject(text: String): Map<String, Any?> {
        val p = Parser(text)
        p.ws()
        val obj = p.obj()
        p.ws()
        require(p.done()) { "trailing characters after the JSON object" }
        return obj
    }

    private class Parser(val s: String) {
        var i = 0
        fun done() = i >= s.length
        fun ws() { while (i < s.length && s[i].isWhitespace()) i++ }
        fun expect(c: Char) { ws(); require(i < s.length && s[i] == c) { "expected '$c' at $i" }; i++ }

        fun obj(): Map<String, Any?> {
            expect('{')
            val out = LinkedHashMap<String, Any?>()
            ws()
            if (s.getOrNull(i) == '}') { i++; return out }
            while (true) {
                ws()
                val key = str()
                expect(':')
                out[key] = value()
                ws()
                when (s.getOrNull(i)) {
                    ',' -> i++
                    '}' -> { i++; return out }
                    else -> error("expected ',' or '}' at $i")
                }
            }
        }

        fun value(): Any? {
            ws()
            return when (val c = s.getOrNull(i)) {
                '"' -> str()
                '[' -> arr()
                't' -> word("true", true)
                'f' -> word("false", false)
                'n' -> word("null", null)
                else -> if (c != null && (c == '-' || c.isDigit())) num() else error("unexpected value at $i")
            }
        }

        fun word(w: String, v: Any?): Any? {
            require(s.startsWith(w, i)) { "expected $w at $i" }
            i += w.length
            return v
        }

        fun num(): Long {
            val start = i
            if (s[i] == '-') i++
            while (i < s.length && s[i].isDigit()) i++
            require(i < s.length && s[i] !in ".eE" || i >= s.length) { "only whole numbers are allowed (at $start)" }
            return s.substring(start, i).toLong()
        }

        fun str(): String {
            ws()
            require(s.getOrNull(i) == '"') { "expected a string at $i" }
            i++
            val sb = StringBuilder()
            while (i < s.length && s[i] != '"') {
                if (s[i] == '\\') { i++; require(i < s.length) { "bad escape" } }
                sb.append(s[i]); i++
            }
            require(i < s.length) { "unterminated string" }
            i++
            return sb.toString()
        }

        fun arr(): List<Any?> {
            expect('[')
            val out = mutableListOf<Any?>()
            ws()
            if (s.getOrNull(i) == ']') { i++; return out }
            while (true) {
                out += value()
                ws()
                when (s.getOrNull(i)) {
                    ',' -> i++
                    ']' -> { i++; return out }
                    else -> error("expected ',' or ']' at $i")
                }
            }
        }
    }
}
