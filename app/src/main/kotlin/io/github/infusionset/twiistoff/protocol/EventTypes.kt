package io.github.infusionset.twiistoff.protocol

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Pump event types for `getLogRecord` (0x0502) records, and English rendering.
 *
 * Names: the event table (55 cases), verified against 25 821 decoded log records. Layouts of the records a driver needs (bolus family, alarm/alert/notice display ids, audio
 * settings, the 10-minute snapshot, settings writes) and the full type catalogue are in
 * docs/driver/history-log-records.md §8, checked against real bench records in the unit tests. Likely-but-unconfirmed
 * meanings are labelled "hyp".
 */
object EventTypes {

    val NAMES: Map<Int, String> = mapOf(
        0x0003 to "Alert",
        0x0004 to "Alarm",
        0x0042 to "Loop alert",
        0x0044 to "Loop urgent alert",
        0x0046 to "Loop notice",
        0x004A to "Correction bolus calculator",
        0x004B to "Meal bolus calculator",
        0x004C to "Closed-loop correction calculator",
        0x004D to "Closed-loop meal calculator",
        0x0051 to "Basal started",
        0x0052 to "Basal stopped",
        0x0059 to "Bolus started",
        0x005A to "Bolus stopped",
        0x005B to "Bolus completed",
        0x005C to "Extended bolus started",
        0x005D to "Extended bolus stopped",
        0x005E to "Extended bolus completed",
        0x005F to "Cannula fill started",
        0x0060 to "Cannula fill stopped",
        0x0061 to "Cannula fill completed",
        0x006E to "Dual bolus started",
        0x0072 to "CGM alert",
        0x0073 to "CGM urgent alert",
        0x0079 to "Closed-loop basal started",
        0x007C to "Basal rate",
        0x007E to "Meal entered",
        0x007F to "Meal modified",
        0x0080 to "Meal deleted",
        0x0081 to "RIS versions",
        0x0082 to "Glucose",
        0x0085 to "CGM data",
        0x008D to "CGM sensor log",
        0x0098 to "Historic glucose",
        0x0099 to "Notice",
        0x0102 to "RIS versions (v2)",
    )

    /**
     * Raw pump-log types that are NOT in the event name table above. Names are
     * descriptive, from the record data and the command that wrote it (docs/driver/history-log-records.md §8).
     *  - 0x0053 (18 B): `rate u16 | mode u16 | programmed u16 | …` basal-state change (mode from BasalState)
     *  - 0x0055 (4 B): `rate_UE2PerHour u16 | duration_minutes u16` — the exact 0x8102 value
     *  - 0x0056 (4 B): `percent u16 | duration_minutes u16` — the exact 0x8101 value
     *  - 0x0057 (2 B): `0000` written when a temp basal ends (stop/cancel)
     */
    val OBSERVED_RAW_NAMES: Map<Int, String> = mapOf(
        0x0053 to "Basal state change",
        0x0055 to "Temp basal override started",
        0x0056 to "Temp basal modify started",
        0x0057 to "Temp basal stopped",
        // Settings writes (§5.1, verified: each record within a second of its command, twice).
        0x009F to "Pump-idle alert setting",
        0x0090 to "Low-insulin alert setting",
        0x0093 to "Walk-away timeout setting",
        0x0094 to "One-button bolus setting",
        0x00E9 to "Quiet mode",
        0x00E4 to "Audio level",
        0x00DF to "CGM alert settings",
        0x008E to "Glucose display range",
        0x0086 to "Cassette-change reminder",
        0x0106 to "CGM sleep settings",
        0x0018 to "Loop configuration",
        0x0089 to "Basal pattern block",
        0x0050 to "Basal pattern stored",
        0x009E to "ISF pattern block",
        0x009D to "Carb-ratio pattern block",
        0x00DC to "Glucose target block (low)",
        0x00DD to "Glucose target block (high)",
        0x0091 to "Max basal",
        0x0092 to "Max bolus",
        0x0048 to "Insulin model",
        // Cassette / prime (§5.2, verified).
        0x0077 to "Prime reset",
        0x0075 to "Cassette fill volume",
        0x003D to "Prime started",
        0x0064 to "Prime start marker",
        0x003E to "Prime stopped",
        0x003F to "Prime complete",
        // Alarm context and boot (§5.2-§5.3, §6).
        0x0027 to "Alarm marker",
        0x0084 to "Alerts cleared",
        0x00E2 to "Basal delivery state",
        0x00E5 to "Time zone",
        0x0008 to "Pump serial",
        // Written after every restart AND in the pump's local-midnight settings snapshot (no restart then):
        // detect a restart from resetCount, never from these records.
        0x0007 to "Boot / daily record (hyp)",
        // Temp basal and the pump's own loop.
        0x0058 to "Temp basal completed",
        0x0065 to "Zero-rate temp marker",
        0x00E1 to "Pump closed loop switched",
        0x00F2 to "Pump loop override started",
        0x00F4 to "Pump loop override ended",
    )

    /** Records the pump writes that are not user-facing history events. */
    private val RAW_NAMES: Map<Int, String> = mapOf(
        0x0039 to "Session started (hyp)",
        0x003A to "Link dropped (hyp)",
        0x0096 to "10-min snapshot",
        0x010B to "Engineering snapshot (hyp)",
    )

    /**
     * High-frequency records hidden by default. `0x0096` is NOT one of them any more: it is the decoded
     * 10-minute therapy snapshot (reservoir, basal, last bolus; §3). The history list collapses runs of
     * it instead (see [isSnapshot]).
     */
    fun isNoise(type: Int): Boolean = type == 0x0039 || type == 0x003A || type == 0x010B

    /** The periodic 10-minute therapy snapshot: shown, but runs of it are collapsed in the list. */
    fun isSnapshot(type: Int): Boolean = type == SNAPSHOT

    const val SNAPSHOT = 0x0096

    fun name(type: Int): String? = NAMES[type] ?: OBSERVED_RAW_NAMES[type] ?: RAW_NAMES[type]

    /** Families used by the History filter chips. */
    enum class Family { Delivery, Settings, Alarm, Glucose, Snapshot, Other }

    fun family(type: Int): Family = when (type) {
        0x0051, 0x0052, 0x0059, 0x005A, 0x005B, 0x005C, 0x005D, 0x005E,
        0x005F, 0x0060, 0x0061, 0x006E, 0x0079, 0x007C, 0x0053, 0x0055, 0x0056, 0x0057,
        0x0077, 0x0075, 0x003D, 0x0064, 0x003E, 0x003F, 0x00E2, 0x0058, 0x0065, 0x00E1, 0x00F2, 0x00F4,
        -> Family.Delivery
        0x004A, 0x004B, 0x004C, 0x004D, 0x010B, 0x0081, 0x0102,
        0x009F, 0x0090, 0x0093, 0x0094, 0x00E9, 0x00E4, 0x00DF, 0x008E, 0x0086, 0x0106, 0x0018,
        0x0089, 0x0050, 0x009E, 0x009D, 0x00DC, 0x00DD, 0x0091, 0x0092, 0x0048, 0x00E5,
        -> Family.Settings
        0x0003, 0x0004, 0x0042, 0x0044, 0x0099, 0x0072, 0x0073, 0x0027, 0x0084 -> Family.Alarm
        0x007E, 0x007F, 0x0080, 0x0082, 0x0085, 0x008D, 0x0098 -> Family.Glucose
        SNAPSHOT -> Family.Snapshot
        else -> Family.Other
    }

    /**
     * `BasalState` raw value -> short English for the basal-rate event `mode` field (0x007C, 0x0053).
     * Verified live 2026-11-30: 1 = normal pattern (2.00 U/h), 3 = an absolute `0x8102` temp basal,
     * 6 = a percent `0x8101` temp basal. Remaining names follow the `BasalState` order.
     */
    fun basalModeName(mode: Int): String = when (mode) {
        0 -> "stopped"
        1 -> "manual pattern"
        2 -> "stopping (pattern)"
        3 -> "manual override (absolute temp basal)"
        4 -> "override stopping"
        5 -> "stopping (override)"
        6 -> "manual modify (percent temp basal)"
        7 -> "modify stopping"
        8 -> "stopping (modify)"
        9 -> "auto-mode pattern"
        10 -> "auto-mode stopping"
        11 -> "auto-mode override"
        12 -> "auto-mode override stopping"
        13 -> "stopping (auto-mode override)"
        else -> "mode $mode"
    }

    /**
     * `BolusCategory` in plain words (docs/driver/history-log-records.md §8): 5 = manual (every app / TwiistOff
     * `0x8400`/`0x8401` bolus), 1 = pump button (one-button bolus). 2-4 (calculator kinds) not yet seen.
     */
    fun bolusCategoryShort(raw: Int): String = when (raw) {
        0 -> "category unknown"
        1 -> "pump button"
        2 -> "calculator, carbs only"
        3 -> "calculator, BG correction only"
        4 -> "calculator, BG correction + carbs"
        5 -> "manual"
        else -> "category $raw"
    }

    /** Audio level from `0x8016` / `0x00E4` (1 low, 2 medium, 3 high; §1). */
    fun audioLevelName(level: Int): String = when (level) {
        1 -> "low"
        2 -> "medium"
        3 -> "high"
        else -> "level $level"
    }

    /**
     * The `NNN-NNNN` display id carried by alarm / alert / notice records (`char[8]`, NUL-padded), or
     * null when the bytes are not printable ASCII.
     */
    fun displayCode(data: ByteArray, offset: Int): String? {
        if (offset >= data.size) return null
        val end = minOf(data.size, offset + 8)
        val sb = StringBuilder()
        for (i in offset until end) {
            val c = data[i].toInt() and 0xFF
            if (c == 0) break
            if (c < 0x20 || c > 0x7E) return null
            sb.append(c.toChar())
        }
        return sb.toString().ifEmpty { null }
    }

    /**
     * Plain-English one-liner for a record, or null when the type/layout is unknown.
     *
     * [timeOffsetMinutes] (the record's own offset) lets an embedded pump timestamp render as pump-local
     * time, like the record times in the History list; without it the time is left out.
     */
    fun summary(type: Int, data: ByteArray, timeOffsetMinutes: Int? = null): String? {
        fun u8(i: Int) = if (i < data.size) data[i].toInt() and 0xFF else 0
        fun u16(i: Int) = if (i + 1 < data.size) (data[i].toInt() and 0xFF) or ((data[i + 1].toInt() and 0xFF) shl 8) else 0
        fun u32(i: Int): Long = if (i + 3 < data.size) {
            (data[i].toLong() and 0xFF) or ((data[i + 1].toLong() and 0xFF) shl 8) or
                ((data[i + 2].toLong() and 0xFF) shl 16) or ((data[i + 3].toLong() and 0xFF) shl 24)
        } else 0L
        fun amount(v: Int) = "%.2f".format(Locale.US, v / 100.0)
        fun units(v: Int) = amount(v) + " U"
        fun rate(v: Int) = "%.2f U/h".format(Locale.US, v / 100.0)
        fun hexOf(from: Int = 0) = data.drop(from).joinToString("") { "%02X".format(it) }
        fun mealCarbs(carbsAt: Int, mealAt: Int): String {
            val carbs = u16(carbsAt)
            val meal = u16(mealAt)
            return (if (carbs != 0) ", carbs $carbs g" else "") + (if (meal != 0) ", meal id $meal" else "")
        }
        return when (type) {
            // ---- Bolus family (§2.1, verified on 40 records + 3 calculator boluses) ----------------
            // 0x0059 (11 B): requested u16 | bolusId u16 | carbs g u16 | mealId u16 | u16 0 | BolusCategory u8.
            // The meal id is the event id of that meal's 0x007E record.
            0x0059 -> if (data.size < 11) "Bolus ${units(u16(0))} started" else
                "Bolus ${u16(2)} started: ${units(u16(0))}, ${bolusCategoryShort(u8(10))}" + mealCarbs(4, 6)
            // 0x005A ended early / 0x005B completed (16 B): delivered u16 | requested u16 | bolusId u16 |
            // BolusCategory u8 | partOfDualBolus u8 | duration_s u16 | carbs g u16 | mealId u16 | u16 0.
            // A stopped bolus's DELIVERED amount comes from here (status zeroes it on a reboot).
            0x005A -> if (data.size < 10) "Bolus stopped at ${units(u16(0))} of ${units(u16(2))}" else
                "Bolus ${u16(4)} stopped: ${amount(u16(0))} of ${units(u16(2))}, ${bolusCategoryShort(u8(6))}" +
                    ", after ${u16(8)} s" + (if (u8(7) != 0) ", part of a dual bolus" else "") + mealCarbs(10, 12)
            0x005B -> if (data.size < 10) "Bolus ${units(u16(0))} delivered" else
                "Bolus ${u16(4)} completed: " +
                    (if (u16(0) != u16(2)) "${amount(u16(0))} of ${units(u16(2))}" else units(u16(0))) +
                    ", ${bolusCategoryShort(u8(6))}, in ${u16(8)} s" +
                    (if (u8(7) != 0) ", part of a dual bolus" else "") + mealCarbs(10, 12)
            // 0x0082 (12 B): BG mg/dL x100 u16 | calculator time u32 | 6 x 00 (a calculator bolus carried a BG).
            0x0082 -> "Glucose %.0f mg/dL entered".format(Locale.US, u16(0) / 100.0)
            // 0x007E (24 B): carbs g x100 u16 | u16 (180 seen) | meal time u32 | 16 x 00. Its event id is the meal id.
            0x007E -> "Meal entered: %.2f g carbs".format(Locale.US, u16(0) / 100.0)
            0x005C, 0x005D, 0x005E -> "Extended bolus ${units(u16(0))}"
            // Cannula fill: 0x005F req u16 | id u16 | flag u8; 0x0061 delivered u16 | id u16 (§2.1).
            0x005F -> "Cannula fill ${units(u16(0))} started" + (if (data.size >= 4) " (id ${u16(2)})" else "")
            // 0x0060 (6 B): delivered u16 | requested u16 | id u16 (a fill stopped by 0x8202).
            0x0060 -> if (data.size >= 6) "Cannula fill ${u16(4)} stopped: ${amount(u16(0))} of ${units(u16(2))}" else "Cannula fill stopped"
            0x0061 -> "Cannula fill ${units(u16(0))} delivered" + (if (data.size >= 4) " (id ${u16(2)})" else "")

            // ---- Basal ----------------------------------------------------------------------------
            0x0051 -> "Basal delivery started" + (if (data.size >= 2) " (pattern CRC ${hexOf()})" else "")
            0x0052 -> "Basal delivery stopped" + (if (data.size >= 2) " (pattern CRC ${hexOf()})" else "")
            0x0079 -> "Closed-loop basal started"
            0x0055 -> "Temp basal %s for %d min (absolute override)".format(rate(u16(0)), u16(2))
            0x0056 -> "Temp basal %d %% for %d min (percent modify)".format(u16(0), u16(2))
            0x0057 -> "Temp basal ended"
            // 0x0058: u16 minutes completed (a temp basal that ran to its end; a cancel writes 0x0057).
            0x0058 -> "Temp basal completed after ${u16(0)} min"
            0x0065 -> "Zero-rate temp marker ${hexOf()}"
            // 0x00E1: byte 0 = the pump loop on (1) / off (0).
            0x00E1 -> "Pump closed loop ${if (u8(0) != 0) "ON" else "off"}"
            // 0x00F2: the pump loop set an override: rate u16 | minutes u16 | programmed u16 | u16.
            0x00F2 -> "Pump loop override ${rate(u16(0))} for ${u16(2)} min (programmed ${rate(u16(4))})"
            0x00F4 -> "Pump loop override ended (${rate(u16(2))})"
            0x0053 -> "Basal state ${basalModeName(u16(2))} (${rate(u16(0))}, programmed ${rate(u16(4))})"
            0x007C -> {
                val mode = u16(2)
                val remainingSec = u32(6)
                if (remainingSec > 0) {
                    "Temp basal %s for %d min left (%s)".format(rate(u16(0)), (remainingSec + 59) / 60, basalModeName(mode))
                } else {
                    "Basal rate ${rate(u16(0))} (${basalModeName(mode)})"
                }
            }
            // Basal delivery state (= the 0x007C mode): 0 stopped, 1 pattern, 2 alarm stop, 3 absolute temp, 6 percent temp, 9 / 11 the pump loop.
            0x00E2 -> "Basal delivery state: ${basalModeName(u16(0))}"

            // ---- Alarms / alerts / notices (docs/driver/status-fields.md §5, §8) ---------------------------------
            // EV_ALARM (14 B): alarmBit u16 | infoCode u16 | char[8] display | pad
            0x0004 -> {
                val a = PumpMessages.Active(PumpMessages.Family.ALARM, u16(0), PumpMessages.ALARMS[u16(0)], u16(2))
                val title = a.entry?.title ?: "Alarm bit ${a.bit}"
                (displayCode(data, 4) ?: a.entry?.displayId(u16(2)) ?: "10${a.bit}") +
                    " $title (alarm ${a.caseName}, info ${u16(2)})"
            }
            // EV_ALERT (15 B): settingValue1 u16 | settingValue2 u16 | alertID u8 | char[8] display | pad
            0x0003 -> {
                val a = PumpMessages.Active(PumpMessages.Family.ALERT, u8(4), PumpMessages.ALERTS[u8(4)])
                val title = a.entry?.title ?: "Alert bit ${a.bit}"
                val values = if (u16(0) != 0 || u16(2) != 0) ", values ${u16(0)}/${u16(2)}" else ""
                (displayCode(data, 5) ?: "409-%04d".format(a.bit)) + " $title (alert ${a.caseName}$values)"
            }
            // EV_NOTICE (12 B): noticeID u16 | char[8] display | pad
            0x0099 -> {
                val a = PumpMessages.Active(PumpMessages.Family.NOTICE, u16(0), PumpMessages.NOTICES[u16(0)])
                val title = a.entry?.title ?: "Notice bit ${a.bit}"
                (displayCode(data, 2) ?: "509-%04d".format(a.bit)) + " $title (notice ${a.caseName})"
            }
            0x0027 -> "Alarm about to be logged"
            // u16 alert mask cleared by clearPumpAlert 0x0400 (or by the pump, e.g. pumpIdle 0x0040 at a basal start).
            0x0084 -> "Alerts cleared: ${ProtocolStatus.names(u16(0), ProtocolStatus.PUMP_ALERT_BITS)}"

            // ---- Audio (§1, verified) ----------------------------------------------------------
            // 0x00E9 (2 B): quiet u8 | flag u8 (flag 1 on every write, 0 on boot records; meaning hyp)
            0x00E9 -> "Quiet mode ${if (u8(0) != 0) "on" else "off"}" +
                when (u8(1)) {
                    1 -> " (setting write)"
                    0 -> " (power-on default)"
                    else -> " (flag ${u8(1)})"
                }
            // 0x00E4 (6 B): oldLevel u8 | newLevel u8 | oldGain u16 | newGain u16
            0x00E4 -> "Audio level ${audioLevelName(u8(0))} → ${audioLevelName(u8(1))} " +
                "(gain 0x%X → 0x%X)".format(u16(2), u16(4))

            // ---- 10-minute therapy snapshot (§3) ------------------------------------------------
            // +0 basal running u8 | +4 basal rate u16 | +8 reservoir u16 | +10 lastBolus u16 |
            // +12 lastBolusTime u32 (pump epoch) | +16 last BolusCategory u8
            SNAPSHOT -> if (data.size < 17) null else {
                val basal = if (u8(0) != 0) "basal ${rate(u16(4))}" else "basal stopped"
                val last = if (u32(12) == 0L) "no bolus yet" else {
                    "last bolus ${units(u16(10))} ${bolusCategoryShort(u8(16))}" +
                        (timeOffsetMinutes?.let { " at " + pumpClock(u32(12), it) } ?: "")
                }
                "$basal · reservoir ${units(u16(8))} · $last"
            }

            // ---- Settings writes (§5.1, verified) -----------------------------------------------
            0x009F -> "Pump-idle alert after ${u16(0)} min"
            0x0090 -> "Low-insulin alert value 0x${hexOf()}"
            0x0093 -> "Walk-away timeout value 0x${hexOf()}"
            0x0094 -> "One-button bolus ${if (u8(0) != 0) "on" else "off"}"
            // u8 lowEn | u8 highEn | u16 low | u16 high | u16 lossMin | u8 lossEn (mg/dL x 100)
            0x00DF -> "CGM alerts: low %s %.0f, high %s %.0f mg/dL, signal loss %s %d min".format(
                Locale.US,
                if (u8(0) != 0) "on" else "off", u16(2) / 100.0,
                if (u8(1) != 0) "on" else "off", u16(4) / 100.0,
                if (u8(8) != 0) "on" else "off", u16(6),
            )
            0x008E -> "Glucose display range %.0f-%.0f mg/dL".format(Locale.US, u16(0) / 100.0, u16(2) / 100.0)
            0x0086 -> "Cassette-change reminder value 0x${hexOf()}"
            0x0106 -> "CGM sleep settings 0x${hexOf()}"
            0x0018 -> "Loop configuration 0x${hexOf()}"
            // u8 block 0..3 + 12 x u16 rate (0.01 U/h): 4 blocks x 12 half-hours = 24 h, so block b
            // covers b*6 h to b*6+6 h.
            0x0089 -> if (data.size < 25) null else
                "Basal pattern %02d:00-%02d:00: ".format(u8(0) * 6, u8(0) * 6 + 6) +
                    (0 until 12).map { u16(1 + it * 2) }.distinct().joinToString(", ") { rate(it) }
            // CRC shown as the bytes sent in the 0x8019 write (B4BE).
            0x0050 -> "Basal pattern stored (CRC ${hexOf()})"
            0x009E -> "ISF pattern block ${u16(0)}"
            0x009D -> "Carb-ratio pattern block ${u16(0)}"
            0x00DC -> "Glucose target (low) block ${u16(0)}"
            0x00DD -> "Glucose target (high) block ${u16(0)}"
            0x0091 -> "Max basal ${rate(u16(0))}"
            0x0092 -> "Max bolus ${units(u16(0))}"
            0x0048 -> "Insulin model ${u8(0)}"

            // ---- Cassette / prime (§5.2, verified) ----------------------------------------------
            0x0077 -> "Prime reset"
            0x0075 -> "Cassette filled with ${units(u16(0))}"
            0x003D -> "Prime started"
            0x0064 -> "Prime start marker (${u16(0)})"
            0x003E -> "Prime stopped after ${units(u16(0))}"
            0x003F -> "Prime complete, ${units(u16(0))} primed"

            // ---- Boot / identity -----------------------------------------------------------------
            0x00E5 -> "Time zone UTC%+d min".format(u16(0).toShort().toInt())
            0x0081, 0x0102 -> {
                val msg = u16(0)
                val evt = u16(2)
                "Message ${msg / 100.0}, event ${evt / 100.0}"
            }
            0x010B -> "Engineering snapshot (${data.size} bytes)"
            else -> null
        }
    }

    /** Pump timestamp (s since 2008-01-01 UTC) + offset -> pump-local "HH:mm". */
    private fun pumpClock(seconds: Long, offsetMinutes: Int): String {
        val fmt = SimpleDateFormat("HH:mm", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
        return fmt.format(Date(PUMP_EPOCH_MS + seconds * 1000L + offsetMinutes * 60_000L))
    }

    /** 2008-01-01T00:00:00Z. */
    const val PUMP_EPOCH_MS = 1199145600000L
}
