package com.infusionset.twiistoff.pump

/**
 * Firmware gates: commands that need a minimum pump RIS messages version.
 *
 * The pump announces its versions on `e5332001` as five u16 LE values: messages major, messages minor,
 * events major, events minor, operating mode (0 = bootloader, 1 = full application). Versions compare
 * as `major * 1000 + minor` (13.76 → 13076). A command below its minimum is not sent: a settings write
 * is skipped and reported, and a battery change is refused. No other command is sent in its place.
 *
 * TwiistOff is tested only on RIS messages 13.76 / events 14.32 ([TESTED_MESSAGES], [TESTED_EVENTS]).
 * Any other firmware gets [firmwareWarning]; reading status is never blocked on it.
 *
 * When the version is unknown (no `e5332001` value seen yet) nothing is gated.
 */
object RisGate {

    /** The RIS messages version TwiistOff is tested on (13.76). */
    const val TESTED_MESSAGES = 13_076

    /** The RIS events version TwiistOff is tested on (14.32). */
    const val TESTED_EVENTS = 14_032

    /** True when the pump reports the tested firmware; null while the version is unknown. */
    fun tested(messages: Int?, events: Int?): Boolean? {
        if (messages == null) return null
        return messages == TESTED_MESSAGES && (events == null || events == TESTED_EVENTS)
    }

    /**
     * Null on the tested firmware (or while the version is unknown); otherwise e.g.
     * "untested pump firmware 13.53 / 14.09 (tested: 13.76 / 14.32)".
     */
    fun firmwareWarning(messages: Int?, events: Int?): String? {
        if (tested(messages, events) != false) return null
        return "untested pump firmware %s (tested: %s)".format(pair(messages, events), pair(TESTED_MESSAGES, TESTED_EVENTS))
    }

    /** "13.53 / 14.09", or "13.53" when the events version is not known. */
    fun pair(messages: Int?, events: Int?): String = format(messages) + (events?.let { " / " + format(it) } ?: "")

    /**
     * Why [opcode] is not sent on pump firmware [version]: "0x8017 is not tested on pump firmware 13.50;
     * TwiistOff sends it only on 13.68 or later". Null when the opcode may be sent.
     */
    fun notSentReason(opcode: Int, version: Int?): String? {
        if (supported(opcode, version)) return null
        return "0x%04X is not tested on pump firmware %s; TwiistOff sends it only on %s or later".format(
            opcode, format(version), format(MIN_VERSION[opcode]),
        )
    }

    /** Minimum RIS messages version per gated opcode (major * 1000 + minor). */
    val MIN_VERSION: Map<Int, Int> = mapOf(
        0x8805 to 13_054, // batteryChange
        0x8308 to 13_056, // clearCgmNotice
        0x8000 to 13_056, // setPumpIdleAlertDuration
        0x8015 to 13_058,
        0x8017 to 13_068, // setCassetteChangeReminder
        0x8016 to 13_069, // setAudioSettings
        0x8018 to 13_070, // playPumpAudioLevel
        0x8020 to 13_070, // setCheckGlucoseReminder
        0x801F to 13_071, // setCGMSleepSettings
        0x8904 to 13_072, // primeTubingStart
    )

    /** True when [opcode] may be sent to a pump whose RIS messages version is [version] (null = unknown). */
    fun supported(opcode: Int, version: Int?): Boolean {
        val min = MIN_VERSION[opcode] ?: return true
        return version == null || version >= min
    }

    /** The decoded `e5332001` block. */
    data class Versions(
        val messagesMajor: Int,
        val messagesMinor: Int,
        val eventsMajor: Int,
        val eventsMinor: Int,
        val operatingMode: Int,
    ) {
        val messages: Int get() = messagesMajor * 1000 + messagesMinor
        val events: Int get() = eventsMajor * 1000 + eventsMinor

        /** 0 = bootloader, 1 = full application. */
        val fullApplication: Boolean get() = operatingMode == 1
    }

    /** Decode the 10-byte `e5332001` value; null when it is shorter. */
    fun decode(bytes: ByteArray): Versions? {
        if (bytes.size < 10) return null
        fun u16(i: Int) = (bytes[i].toInt() and 0xFF) or ((bytes[i + 1].toInt() and 0xFF) shl 8)
        return Versions(u16(0), u16(2), u16(4), u16(6), u16(8))
    }

    /** "13.76" for 13076; "unknown" for null. */
    fun format(version: Int?): String = version?.let { "%d.%02d".format(it / 1000, it % 1000) } ?: "unknown"

    /** Opcodes this pump refuses as invalid and the app never sends (acknowledge notification audio). */
    val UNSUPPORTED: Set<Int> = setOf(0x0E00, 0x0E01, 0x0E02)
}
