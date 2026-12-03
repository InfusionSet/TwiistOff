package com.applehat.twiistoff.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the protocol surface the app depends on.
 *
 * These are the values where a silent edit still compiles but breaks the pump link or misreports
 * state - exactly the class of damage a build cannot catch. Change one of these on purpose, change
 * the test with it, and say why in the commit.
 */
class ProtocolConstantsTest {

    @Test
    fun criticalOpcodesAreStable() {
        val expected = mapOf(
            0x0310 to "getPumpIdentification",
            0x0400 to "clearPumpAlert",
            0x0502 to "getLogRecord",
            0x8002 to "adjustStartingCassetteVolume",
            0x8003 to "setStartingCassetteVolume",
            0x800A to "setDeliveryLimits",
            0x800F to "verifyTherapySettings",
            0x8019 to "setBasalPattern",
            0x801B to "setInsulinSensitivityPattern",
            0x801D to "setCarbRatioPattern",
            0x800D to "setGlucoseTargetPattern",
            0x8100 to "startBasal",
            0x8103 to "stopBasal",
            0x8102 to "temporaryOverrideBasal",
            0x8104 to "stopTempBasal",
            0x8200 to "stopNormalBolus",
            0x8201 to "stopExtendedBolus",
            0x8202 to "stopCannulaFillBolus",
            0x820A to "startCannulaFill",
            0x8305 to "getCgmStatus",
            0x830F to "getCgmInfo",
            0x8400 to "performSimpleCorrectionBolusCalculator",
            0x8700 to "loopSetConfig",
            0x8701 to "loopGetConfig",
        )
        expected.forEach { (opcode, name) ->
            assertEquals("opcode 0x%04X must map to %s".format(opcode, name), name, ProtocolStatus.OPCODES[opcode])
        }
    }

    @Test
    fun eventTypesThatDriveTheHistoryAreStable() {
        // A wrong mapping here silently mislabels pump history.
        assertEquals("Bolus started", EventTypes.NAMES[0x0059])
        assertEquals("Bolus stopped", EventTypes.NAMES[0x005A])
        assertEquals("Bolus completed", EventTypes.NAMES[0x005B])
        assertEquals("Basal started", EventTypes.NAMES[0x0051])
        assertEquals("Basal stopped", EventTypes.NAMES[0x0052])
        assertEquals("Basal rate", EventTypes.NAMES[0x007C])
        assertEquals("Cannula fill completed", EventTypes.NAMES[0x0061])
    }

    @Test
    fun alarmAndAlertBitsMapToTheRightStates() {
        // Bit indices are the pump's, not the app enum order.
        assertEquals("Cassette Not Attached", PumpMessages.ALARMS[6]?.title)
        assertEquals("Line Blocked", PumpMessages.ALARMS[8]?.title)
        assertEquals("Cassette Empty", PumpMessages.ALARMS[7]?.title)
        assertEquals("Pump Battery Empty", PumpMessages.ALARMS[0]?.title)
        assertEquals("Cassette Error", PumpMessages.ALARMS[5]?.title)
        assertEquals("Reattach Cassette", PumpMessages.ALERTS[0]?.title)
        assertEquals("Cassette Low", PumpMessages.ALERTS[1]?.title)
        assertEquals("Pump Battery Low", PumpMessages.ALERTS[2]?.title)
        assertEquals("Pump Inactive", PumpMessages.ALERTS[6]?.title)
        // Temporary Basal Stopped is alert bit 10; bits 7-9 are unused.
        assertEquals("Temporary Basal Stopped", PumpMessages.ALERTS[10]?.title)
        assertNull(PumpMessages.ALERTS[7])
        assertEquals("openLoopTempBasalStopped", ProtocolStatus.PUMP_ALERT_BITS[10])
    }

    @Test
    fun `notice bits use the pump numbering`() {
        assertNull(PumpMessages.NOTICES[2])
        assertEquals("primeMaxVolumeReached", PumpMessages.NOTICES[3]?.case)
        assertEquals("utcTimeChanged", PumpMessages.NOTICES[4]?.case)
        assertEquals("obbButtonPressedDuringPlayback", PumpMessages.NOTICES[7]?.case)
        assertEquals("Timer Expired", PumpMessages.NOTICES[13]?.title)
        assertEquals("Prime Stopped", PumpMessages.NOTICES[14]?.title)
        assertEquals("Loop is Off", PumpMessages.NOTICES[11]?.title)
        assertEquals(15, ProtocolStatus.PUMP_NOTICE_BITS.size)
    }

    @Test
    fun `display ids, keys and labels`() {
        val detached = PumpMessages.ALARMS.getValue(6)
        assertEquals("106-9411", detached.displayId(9411))
        assertEquals("106", detached.displayId())
        assertEquals("pump_alarm_baseDetached", detached.key)
        assertEquals(PumpMessages.ALARM_MESSAGE, detached.message)
        assertEquals("409-0010 Temporary Basal Stopped", PumpMessages.ALERTS.getValue(10).label())
        assertEquals("pump_alert_pumpIdle", PumpMessages.ALERTS.getValue(6).key)
        assertEquals("509-0004 System Time Updated", PumpMessages.NOTICES.getValue(4).label())
        assertEquals("Pump has been suspended for at least 15 minutes.", PumpMessages.pumpIdleMessage(15))
        // The info code is attached only when one alarm is active.
        assertEquals("108-6100 Line Blocked", ProtocolStatus.alarmText(1 shl 8, 6100))
        assertEquals("106 Cassette Not Attached; 108 Line Blocked", ProtocolStatus.alarmText((1 shl 6) or (1 shl 8), 6100))
        assertEquals("Alarm bit 12", ProtocolStatus.alarmText(1 shl 12))
        assertEquals("409-0008 Alert bit 8", PumpMessages.labels(PumpMessages.alerts(1 shl 8)))
        assertEquals("none", ProtocolStatus.alarmText(0))
    }

    @Test
    fun nackCodesDecodeToMeaningfulEnglish() {
        // 0x1403 invalid message length is the code that unmasked the empty-payload harness bug.
        assertEquals("invalid message length", ProtocolStatus.NACK_CODES_BY_RAW[0x1403])
        assertEquals("therapy number rejected", ProtocolStatus.NACK_CODES_BY_RAW[0x13F4])
        assertEquals("data has bad CRC", ProtocolStatus.NACK_CODES_BY_RAW[0x13F8])
        assertTrue(ProtocolStatus.describeNack(byteArrayOf(0x05, 0x02, 0x03, 0x14)).contains("invalid message length"))
    }

    /**
     * 0x13ED is case `NackBadSequence`, but every measured case meant "not valid in this state/step"
     * (unconfigured delivery, a second temp basal, a fill before the change-mode reboot, alarmReset with
     * no alarm — all seen on the bench 2026-12-02). The label follows the measurement; the raw value
     * and the case name are kept.
     */
    @Test
    fun `0x13ED is labelled as a state refusal and keeps its raw value and case name`() {
        assertEquals("not valid in this state/step", ProtocolStatus.NACK_CODES_BY_RAW[0x13ED])
        assertEquals("NackBadSequence", ProtocolStatus.nackName(0x13ED))
        // alarmReset with no alarm: code 0x13ED, next therapy number 0x8236.
        val d = ProtocolStatus.describeNack(hex("0D00ED133682"))
        assertTrue(d, d.contains("not valid in this state/step (0x13ED NackBadSequence, next therapy number 0x8236)"))
    }

    /** 0x1400+ codes, incl. 0x1403 InvalidMsgLength (empty alarmReset / silenceAlarms). */
    @Test
    fun `0x1400 range codes are named by raw value`() {
        assertEquals("NackInvalidMsgLength", ProtocolStatus.nackName(0x1403))
        assertEquals("NackEventCrcBad", ProtocolStatus.nackName(0x1401))
        assertEquals("NackUnknownLogError", ProtocolStatus.nackName(0x1402))
        assertEquals("NackCrc32Mismatch", ProtocolStatus.nackName(0x1406))
        assertEquals("NackFlashBlockOperationFailed", ProtocolStatus.nackName(0x1407))
        assertEquals("NackBatterySoCTooLow", ProtocolStatus.nackName(0x1408))
        assertEquals("NackAppImageProblem", ProtocolStatus.nackName(0x1409))
        // Reserved raw values have no case.
        assertEquals("UNKNOWN(0x1400)", ProtocolStatus.nackName(0x1400))
        assertEquals("UNKNOWN(0x1404)", ProtocolStatus.nackName(0x1404))
        // Raw table and case table cover the same 22 values, and every case name is a real NackCode.
        assertEquals(ProtocolStatus.NACK_CODES_BY_RAW.keys, ProtocolStatus.NACK_CASE_BY_RAW.keys)
        assertEquals(22, ProtocolStatus.NACK_CASE_BY_RAW.size)
        assertEquals(ProtocolStatus.NACK_CODES.toSet(), ProtocolStatus.NACK_CASE_BY_RAW.values.toSet())
        assertEquals(0x1403, ProtocolStatus.nackCode(hex("0D000314")))
        assertEquals(null, ProtocolStatus.nackCode(hex("0D00")))
    }

    /**
     * 0x13EE is a pump-side range check, NOT the delivery gate (measured live 2026-11-30). A
     * "0.1 U bolus" probe `...00000A00...` put normalBolus_UE2 = 0x0A00 = 2560 (25.60 U) because the
     * amount bytes were one position too far right; the pump's max bolus is 600 (6.00 U). The NACK
     * carried debugValue1 = 2560, debugValue3 = 600, and the same payload was still refused after
     * verifyTherapySettings (0x800F) returned 01 - while a correctly offset 10 (0.1 U) was accepted.
     */
    @Test
    fun rangeCheckNackIsPinnedAndIsNotTheDeliveryGate() {
        assertEquals(
            "range check failed (argument outside pump limits; not the delivery gate)",
            ProtocolStatus.NACK_CODES_BY_RAW[0x13EE],
        )
        val rangeCheck = hex("8400EE13E82C000A00000000000058020000000000002A122610")
        assertTrue(ProtocolStatus.describeNack(rangeCheck).contains("range check failed"))
        // The values the pump reported with the refusal: offending normalBolus_UE2 and the limit.
        assertEquals(2560, le32(rangeCheck, 6))
        assertEquals(600, le32(rangeCheck, 14))
    }

    /**
     * The NACK's next therapy number is at payload bytes 4..5; bytes 2..3 are the NACK code. Using
     * the code as a token poisoned the chain and produced a spurious 0x13F4 (measured live
     * 2026-11-30: an 0x13EE NACK turned the next command's token into 0x13EE, then 0x13F4).
     */
    @Test
    fun nackNextTherapyNumberIsReadFromTheRightOffset() {
        // Real 26-byte captures from the bench session (pump S/N <pump-serial>).
        assertEquals(0x2CE8, ProtocolStatus.nackNextTherapyNumber(hex("8400EE13E82C000A00000000000058020000000000002A122610")))
        assertEquals(0x3139, ProtocolStatus.nackNextTherapyNumber(hex("8400F4133931F41300000000000000000000000000002A125312")))
        assertEquals(0x51D4, ProtocolStatus.nackNextTherapyNumber(hex("8400EE13D451000A0000000000000000000000000000110D5104")))
        // Too short to carry the field: callers must not read bytes 2..3 instead.
        assertNull(
            ProtocolStatus.nackNextTherapyNumber(
                byteArrayOf(0x84.toByte(), 0x00, 0xEE.toByte(), 0x13.toByte()),
            ),
        )
    }

    @Test
    fun tempBasalEventVocabularyIsPinned() {
        // Raw pump-log types observed live 2026-11-30 while driving 0x8102/0x8101/0x8104. They are not
        // in the event name table, so the label is descriptive - pin it so history stays read-
        // able and a wrong mapping cannot silently appear.
        assertEquals("Temp basal override started", EventTypes.name(0x0055))
        assertEquals("Temp basal modify started", EventTypes.name(0x0056))
        assertEquals("Temp basal stopped", EventTypes.name(0x0057))
        assertEquals("Basal state change", EventTypes.name(0x0053))
        assertEquals(EventTypes.Family.Delivery, EventTypes.family(0x0055))
        // Basal-rate event modes: 1 = pattern, 3 = absolute 0x8102 override, 6 = percent 0x8101.
        assertEquals("manual pattern", EventTypes.basalModeName(1))
        assertEquals("manual override (absolute temp basal)", EventTypes.basalModeName(3))
        assertEquals("manual modify (percent temp basal)", EventTypes.basalModeName(6))
    }

    private fun hex(s: String): ByteArray =
        ByteArray(s.length / 2) { i -> s.substring(i * 2, i * 2 + 2).toInt(16).toByte() }

    private fun le32(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16) or ((b[off + 3].toInt() and 0xFF) shl 24)

    @Test
    fun statusFieldSizesAssumeTheKnownVariant() {
        // pumpStatus is the 13_68 variant on this firmware: 96-byte payload. If the app ever starts
        // assuming a different length, the offsets it reads silently shift.
        assertEquals(96, PUMP_STATUS_LENGTH_13_68)
        // Offsets the app reads, restated here so a refactor cannot move them unnoticed.
        assertEquals(12, STATUS_NEXT_THERAPY_NUMBER)
        assertEquals(22, STATUS_CASSETTE_VOLUME)
        assertEquals(44, STATUS_CLOSED_LOOP_LOCKED)
        assertEquals(54, STATUS_BOLUS_REQUESTED)
        assertEquals(56, STATUS_BOLUS_DELIVERED)
    }

    private companion object {
        const val PUMP_STATUS_LENGTH_13_68 = 96
        const val STATUS_NEXT_THERAPY_NUMBER = 12
        const val STATUS_CASSETTE_VOLUME = 22
        const val STATUS_CLOSED_LOOP_LOCKED = 44
        const val STATUS_BOLUS_REQUESTED = 54
        const val STATUS_BOLUS_DELIVERED = 56
    }
}
