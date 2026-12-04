package io.github.infusionset.twiistoff.protocol

/**
 * Pump/app status and error vocabulary. Raw values are list order (index = raw value) unless
 * noted.
 *
 * Documented in docs/driver/index.md.
 */
object ProtocolStatus {

    /**
     * `NackCode` raw values (u16 LE at payload offset 2), as the pump sends them.
     * NACK payload: risCommand(1) | risSubcommand(1) | nackCode(2) | nextValidTherapyNumber(2) |
     * debug1..4 (4 x u32) | fileNumber(2) | lineNumber(2).
     *
     * `0x13EE` = `NackRangeCheckFailed` ("range check failed") — **not** the delivery gate. Verified
     * live 2026-11-30 on `0x8400`: the same payload was still refused with `0x13EE` after
     * `verifyTherapySettings` (0x800F) returned `01`, and the NACK's debug fields carried the
     * offending/limit values (debugValue1 = normalBolus_UE2 2560 = 25.60 U, debugValue3 = 600 =
     * the pump's 6.00 U max bolus). Correcting normalBolus_UE2 to 10 (0.1 U) was accepted with
     * `0x8480`. A "0.1 U" probe with the amount one byte too far right asked for 25.6 U.
     */
    val NACK_CODES_BY_RAW: Map<Int, String> = mapOf(
        0x0000 to "no error",
        0x13EC to "timeout",
        // Case name `NackBadSequence`, but in every measured case (2026-11-30…12-02) it meant "this
        // command is not valid in the pump's current state / at this step": delivery on an unconfigured
        // pump, a second temp basal while one runs, a fill in cassette-change mode before the reboot,
        // `alarmReset` with no alarm active. Never a transport-seq or therapy-number error. Re-syncing
        // does not help; fix the state first.
        0x13ED to "not valid in this state/step",
        0x13EE to "range check failed (argument outside pump limits; not the delivery gate)",
        0x13F2 to "busy",
        0x13F3 to "already acknowledged",
        0x13F4 to "therapy number rejected",
        0x13F5 to "duplicate therapy number",
        0x13F7 to "pump in fail-safe mode",
        0x13F8 to "data has bad CRC",
        0x13FB to "invalid command/subcommand",
        0x13FC to "log id out of range",
        0x13FD to "event not created",
        0x13FE to "event erased",
        0x13FF to "event wrapped",
        0x1401 to "event CRC bad",
        0x1402 to "unknown log error",
        0x1403 to "invalid message length",
        0x1406 to "CRC32 mismatch",
        0x1407 to "flash block operation failed",
        0x1408 to "battery charge too low",
        0x1409 to "app image problem",
    )

    /**
     * `NackCode` case name by **raw value** (u16 LE at NACK payload bytes 2..3).
     * 21 of 22 cases have an explicit raw value (range `0x13EC…0x1409`); the gaps `0x13EF, 0x13F0,
     * 0x13F1, 0x13F6, 0x13F9, 0x13FA, 0x1400, 0x1404, 0x1405` have no case. Raw values are NOT
     * declaration order, so never index [NACK_CODES].
     */
    val NACK_CASE_BY_RAW: Map<Int, String> = mapOf(
        0x0000 to "NoNackCode",
        0x13EC to "NackTimeout",
        0x13ED to "NackBadSequence",
        0x13EE to "NackRangeCheckFailed",
        0x13F2 to "NackBusy",
        0x13F3 to "NackActionAlreadyAcked",
        0x13F4 to "NackRejectTherapyNumber",
        0x13F5 to "NackDuplicateTherapyNumber",
        0x13F7 to "NackInFailSafeMode",
        0x13F8 to "NackDataHasBadCRC",
        0x13FB to "NackRISInvalidCmdOrSub",
        0x13FC to "NackLogIDOutOfRange",
        0x13FD to "NackEventNotCreated",
        0x13FE to "NackEventErased",
        0x13FF to "NackEventWrapped",
        0x1401 to "NackEventCrcBad",
        0x1402 to "NackUnknownLogError",
        0x1403 to "NackInvalidMsgLength",
        0x1406 to "NackCrc32Mismatch",
        0x1407 to "NackFlashBlockOperationFailed",
        0x1408 to "NackBatterySoCTooLow",
        0x1409 to "NackAppImageProblem",
    )

    /** The `nackCode` (u16 LE, payload bytes 2..3) of a 0xFF80 NACK payload, or null when too short. */
    fun nackCode(payload: ByteArray): Int? {
        if (payload.size < 4) return null
        return (payload[2].toInt() and 0xFF) or ((payload[3].toInt() and 0xFF) shl 8)
    }

    /** Decode a 0xFF80 NACK payload into "pump refused 0xCMD: meaning (0xCODE CaseName)". */
    fun describeNack(payload: ByteArray): String {
        if (payload.size < 4) return "short NACK (${payload.size} bytes)"
        val cmd = "%02X%02X".format(payload[0], payload[1])
        val code = nackCode(payload)!!
        val name = NACK_CODES_BY_RAW[code] ?: "unknown"
        val next = nackNextTherapyNumber(payload)?.let { ", next therapy number 0x%04X".format(it) } ?: ""
        return "pump refused 0x%s: %s (0x%04X %s%s)".format(cmd, name, code, nackName(code), next)
    }

    /**
     * `nextValidTherapyNumber` from a 0xFF80 NACK payload — the therapy number the pump expects
     * next. It lives at payload bytes **4..5** (LE); bytes 2..3 are the NACK code itself, so a
     * caller that reads the wrong pair ends up sending the error code as a therapy token (measured
     * live 2026-11-30: the `0x13EE` range-check NACK turned the next command into `0x13F4
     * NackRejectTherapyNumber`). Returns null when the payload is too short to carry the field.
     */
    fun nackNextTherapyNumber(payload: ByteArray): Int? {
        if (payload.size < 6) return null
        return (payload[4].toInt() and 0xFF) or ((payload[5].toInt() and 0xFF) shl 8)
    }

    /** Opcode -> command name (request) and response name (opcode + 0x80). */
    val OPCODES: Map<Int, String> = mapOf(
        0x0310 to "getPumpIdentification",
        0x0400 to "clearPumpAlert",
        0x0402 to "clearPumpNotice",
        0x0502 to "getLogRecord",
        0x0505 to "acknowledgeLogsReset",
        0x0700 to "silenceAlarms",
        0x0D00 to "alarmReset",
        0x8000 to "setPumpIdleAlertDuration",
        0x8002 to "adjustStartingCassetteVolume",
        0x8003 to "setStartingCassetteVolume",
        0x8004 to "setLowInsulinAlert",
        0x8005 to "setMaxBasalRate",
        0x8006 to "setMaxBolus",
        0x8007 to "setWalkawayTimeout",
        0x8008 to "setOneButtonBolus",
        0x8009 to "setClosedLoop",
        0x800A to "setDeliveryLimits",
        0x800B to "setTime",
        0x800C to "setInsulinModel",
        0x800D to "setGlucoseTargetPattern",
        0x800F to "verifyTherapySettings",
        0x8010 to "setPumpQuietMode",
        0x8011 to "setCGMSignalLossAlert",
        0x8012 to "setCGMLowGlucoseAlert",
        0x8013 to "setCGMHighGlucoseAlert",
        0x8014 to "setGlucoseDisplayRange",
        0x8016 to "setPumpAudioSettings",
        0x8017 to "setCassetteChangeReminder",
        0x8019 to "setBasalPattern",
        0x801B to "setInsulinSensitivityPattern",
        0x801D to "setCarbRatioPattern",
        0x801F to "setCGMSleepSettings",
        0x8100 to "startBasal",
        0x8101 to "temporaryModifyBasal",
        0x8102 to "temporaryOverrideBasal",
        0x8103 to "stopBasal",
        0x8104 to "stopTempBasal",
        0x8200 to "stopNormalBolus",
        0x8201 to "stopExtendedBolus",
        0x8202 to "stopCannulaFillBolus",
        0x820A to "startCannulaFill",
        0x8305 to "getCgmStatus",
        0x830F to "getCgmInfo",
        0x8310 to "setCgmInfo",
        0x8400 to "performSimpleCorrectionBolusCalculator",
        0x8401 to "performSimpleMealCalculator",
        0x8402 to "performClosedLoopCorrectionBolusCalculator",
        0x8403 to "performClosedLoopMealCalculator",
        0x8700 to "loopSetConfig",
        0x8701 to "loopGetConfig",
        0x8803 to "deleteMeal",
        0x8804 to "cassetteChange",
        0x8805 to "batteryChange",
        0x8900 to "startPrime",
        0x8901 to "stopPrime",
        0x8902 to "primeComplete",
        0x8903 to "resetPrime",
        0x8904 to "primeTubingStart",
        0x0200 to "pumpStatus",
        0x8304 to "cgmStatus",
        0x8705 to "loopStatus",
        0x0390 to "getPumpIdentificationResponse",
        0x8083 to "setStartingCassetteVolumeResponse",
        0x808F to "verifyTherapySettingsResponse",
        0x8180 to "startBasalResponse",
        0x8181 to "temporaryModifyBasalResponse",
        0x8182 to "temporaryOverrideBasalResponse",
        0x8184 to "stopTempBasalResponse",
        0x8884 to "cassetteChangeResponse",
        0x8980 to "startPrimeResponse",
        0x8981 to "stopPrimeResponse",
        0x8982 to "primeCompleteResponse",
        0x8983 to "resetPrimeResponse",
        0xFF80 to "NACK",
    )

    fun opcodeName(op: Int): String = OPCODES[op] ?: "0x%04X".format(op)

    /** `NackCode` case names (22 values), in declaration order — NOT raw values. */
    val NACK_CODES: List<String> = listOf(
        "NoNackCode", "NackTimeout", "NackBadSequence", "NackRangeCheckFailed", "NackBusy",
        "NackActionAlreadyAcked", "NackRejectTherapyNumber", "NackDuplicateTherapyNumber",
        "NackInFailSafeMode", "NackDataHasBadCRC", "NackRISInvalidCmdOrSub", "NackLogIDOutOfRange",
        "NackEventNotCreated", "NackEventErased", "NackEventWrapped", "NackEventCrcBad",
        "NackUnknownLogError", "NackInvalidMsgLength", "NackCrc32Mismatch",
        "NackFlashBlockOperationFailed", "NackBatterySoCTooLow", "NackAppImageProblem",
    )

    /**
     * Case name for a **raw** NackCode (e.g. `0x1403` -> `NackInvalidMsgLength`); `UNKNOWN(0xNNNN)` for
     * a raw value with no case. [NACK_CODES] is in declaration order and must not be indexed by a raw value.
     */
    fun nackName(code: Int): String = NACK_CASE_BY_RAW[code] ?: "UNKNOWN(0x%04X)".format(code)

    /** Case names of `alertNotificationBits` (payload bytes 4..5), indexed by pump bit; bits 7-9 unused. */
    val PUMP_ALERT_BITS: List<String> = caseNames(PumpMessages.ALERTS, 11, "alertBit")

    /** Case names of `alarmNotificationBits` (payload bytes 2..3), indexed by pump bit. These are the serious ones. */
    val PUMP_ALARM_BITS: List<String> = caseNames(PumpMessages.ALARMS, 9, "alarmBit")

    /**
     * The active alarms as display id + title, e.g. "106-9411 Cassette Not Attached". [infoCode] is
     * `firstReportedAlarmInfoCode` (payload bytes 6..7).
     */
    fun alarmText(bits: Int, infoCode: Int? = null): String = PumpMessages.labels(PumpMessages.alarms(bits, infoCode))

    /** Case names of `noticeBitfield` (payload bytes 82..83), indexed by pump bit; bit 2 unused. */
    val PUMP_NOTICE_BITS: List<String> = caseNames(PumpMessages.NOTICES, 15, "noticeBit")

    private fun caseNames(table: Map<Int, PumpMessages.Entry>, size: Int, unknown: String): List<String> =
        (0 until size).map { table[it]?.case ?: "$unknown$it" }

    /** `PrimingStatus`. */
    val PRIMING_STATUS: List<String> = listOf(
        "primingIdle", "primingInactiveMinVolumeNotMet", "primingActive",
        "primingInactiveMinVolumeMet", "primingTubingInactive", "primingTubingActive",
    )

    /** `CassetteState`. */
    val CASSETTE_STATE: List<String> = listOf("invalid", "scanned", "filled", "used")

    /** `BasalState` (first cases). */
    val BASAL_STATE: List<String> = listOf(
        "BasalStopped", "BasalManualModePattern", "BasalStoppingManualModePattern",
        "BasalManualModeOverride", "BasalManualModeOverrideStopping", "BasalStoppingWithManualModeOverride",
        "BasalManualModeModify", "BasalManualModeModifyStopping", "BasalStoppingWithManualModeModify",
        "BasalAutoModePattern", "BasalStoppingAutoModePattern", "BasalAutoModeOverride",
        "BasalAutoModeOverrideStopping", "BasalStoppingWithAutoModeOverride",
    )

    /**
     * `BolusCategory` (index = raw value): the category of a normal bolus. Carried by
     * `pumpStatus` **byte 76** (category of the last *ended* bolus) and by the pump-log bolus records
     * (`0x0059` data byte 10, `0x005A`/`0x005B` data byte 6). Verified 2026-12-02: 5 = `manualBolus` for
     * every `0x8400`/`0x8401` bolus (19 of 19), 1 = `oneButtonBolus` for the one pump-button bolus; status
     * byte 76 equalled the logged category at 3 of 3 bolus ends. 2–4 not yet seen.
     */
    val BOLUS_CATEGORY: List<String> = listOf(
        "unknown", "oneButtonBolus", "bolusCalculatorCarbohydrateOnly", "bolusCalculatorBGCorrectionOnly",
        "bolusCalculatorBGCorrectionAndCarbohydrate", "manualBolus",
    )

    /** `BolusCategory` name for a raw value, e.g. 5 -> `manualBolus`; `category(<n>)` when unknown. */
    fun bolusCategoryName(raw: Int): String = BOLUS_CATEGORY.getOrElse(raw) { "category($raw)" }

    /** `OneButtonBolusState`. */
    val ONE_BUTTON_BOLUS_STATE: List<String> =
        listOf("idle", "programmingPhase", "playbackPhase", "confirmationPhase", "bolusActivePhase")

    /** `TherapySettingsVerificationResult`. */
    val THERAPY_VERIFICATION: List<String> =
        listOf("therapySettingsMatch", "therapySettingsDoNotMatch", "therapySettingsDoNotMatchAndExceedsThreshold")

    /**
     * `PumpState` (pumpStatus bytes 0-1) is a u16 bit set. The bit names are **per-bit working names**
     * established from behaviour across 2,421 observed frames (11-25…12-01 + a 12-02 TwiistOff bench
     * session), see
     * docs/driver/status-fields.md §5. 0x0001 alone means "initialised, nothing else" (fresh-paired / no
     * cassette, or configuration lost).
     *
     * Gate on bits, never on a whole raw value. [PUMP_STATE_THERAPY_READY] (0x0040) is the "can deliver"
     * bit; it has only ever been seen together with configured + cassette + prime done + self-test passed.
     */
    val PUMP_STATE_BITS: Map<Int, String> = linkedMapOf(
        0x0001 to "base",
        0x0002 to "configured",
        0x0008 to "cassette attached",
        0x0010 to "prime done",
        0x0020 to "self-test passed",
        0x0040 to "therapy-ready",
        0x0400 to "cassette-change mode",
        0x0800 to "boot",
    )

    const val PUMP_STATE_BASE = 0x0001
    const val PUMP_STATE_CONFIGURED = 0x0002
    const val PUMP_STATE_CASSETTE_ATTACHED = 0x0008
    const val PUMP_STATE_PRIME_DONE = 0x0010
    const val PUMP_STATE_SELF_TEST_PASSED = 0x0020
    const val PUMP_STATE_THERAPY_READY = 0x0040
    const val PUMP_STATE_CASSETTE_CHANGE_MODE = 0x0400
    const val PUMP_STATE_BOOT = 0x0800

    /** Working names of the set bits, low to high; unrecovered bits as `bit 0xNNNN`; `none` for 0. */
    fun pumpStateBitNames(raw: Int): List<String> {
        if (raw == 0) return listOf("none")
        val out = mutableListOf<String>()
        for (i in 0 until 16) {
            val bit = 1 shl i
            if (raw and bit != 0) out += PUMP_STATE_BITS[bit] ?: "bit 0x%04X".format(bit)
        }
        return out
    }

    /** "0x007B (base, configured, cassette attached, prime done, self-test passed, therapy-ready)". */
    fun describePumpState(raw: Int): String =
        "0x%04X (%s)".format(raw, pumpStateBitNames(raw).joinToString(", "))

    /** `pumpStatus` byte 90: `alarmResetSupported` (1 while an alarm `alarmReset` 0x0D00 can clear is active). */
    const val STATUS_ALARM_RESET_SUPPORTED_OFFSET = 90

    /** `pumpStatus` byte 91: `notificationAudioBitField` (bit order TBD; 4 seen while the pump sounded). */
    const val STATUS_NOTIFICATION_AUDIO_OFFSET = 91

    /** Byte 90 as a boolean, or null when the payload is too short to carry it. */
    fun alarmResetSupported(statusPayload: ByteArray): Boolean? =
        if (statusPayload.size > STATUS_ALARM_RESET_SUPPORTED_OFFSET) {
            (statusPayload[STATUS_ALARM_RESET_SUPPORTED_OFFSET].toInt() and 0xFF) != 0
        } else {
            null
        }

    /** Byte 91 raw, or null when the payload is too short to carry it. */
    fun notificationAudioBitField(statusPayload: ByteArray): Int? =
        if (statusPayload.size > STATUS_NOTIFICATION_AUDIO_OFFSET) {
            statusPayload[STATUS_NOTIFICATION_AUDIO_OFFSET].toInt() and 0xFF
        } else {
            null
        }

    fun names(bits: Int, table: List<String>): String {
        if (bits == 0) return "none"
        val out = mutableListOf<String>()
        for (i in table.indices) if (bits and (1 shl i) != 0) out.add(table[i])
        val extra = bits and ((1 shl table.size) - 1).inv()
        if (extra != 0) out.add("bits(0x%X)".format(extra))
        return out.joinToString(",")
    }

    /**
     * Decode the `pumpStatus` (0x0200) payload using the byte offsets verified so far
     * (see docs/driver/index.md). Unknown fields are omitted.
     */
    fun describePumpStatus(p: ByteArray): String {
        if (p.size < 80) return "pumpStatus (${p.size} bytes)"
        fun u8(i: Int) = p[i].toInt() and 0xFF
        fun u16(i: Int) = (p[i].toInt() and 0xFF) or ((p[i + 1].toInt() and 0xFF) shl 8)
        fun u32(i: Int) = (p[i].toLong() and 0xFF) or ((p[i + 1].toLong() and 0xFF) shl 8) or
            ((p[i + 2].toLong() and 0xFF) shl 16) or ((p[i + 3].toLong() and 0xFF) shl 24)
        val alarmBits = u16(2)
        val alertBits = u16(4)
        val alarmCode = u16(6)
        // Bytes 0-1 are one u16 PumpState bit set; byte 1 alone is only its high byte (0x04 = bit 0x0400).
        val state = describePumpState(u16(0))
        return buildString {
            // Alarm first: this is the field that explains refusals.
            if (alarmBits != 0) {
                append("*** ALARM: ").append(alarmText(alarmBits, alarmCode))
                append(" [").append(names(alarmBits, PUMP_ALARM_BITS)).append("]")
                append(" code=0x%04X *** ".format(alarmCode))
            }
            append("pumpStatus: state=").append(state)
            append(" battery=").append(u8(14)).append('%')
            append(" selfTest=").append(u8(15)).append('%')
            append(" priming=").append(PRIMING_STATUS.getOrElse(u8(79)) { u8(79).toString() })
            append(" therapy#=0x%04X".format(u16(12)))
            val noticeBits = u16(82)
            if (noticeBits != 0) append(" notices=").append(PumpMessages.labels(PumpMessages.notices(noticeBits)))
            if (alertBits != 0) append(" alerts=").append(PumpMessages.labels(PumpMessages.alerts(alertBits)))
            // timeOffset_minutes is signed (e.g. -360 for US Central).
            val tz = u16(84).toShort().toInt()
            append(" tz=").append(tz).append("min")
            append(" t=").append(u32(72))
        }
    }
}
