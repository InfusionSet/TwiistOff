package io.github.infusionset.twiistoff.pump

/**
 * Firmware gates: commands that need a minimum pump RIS messages version.
 *
 * The pump announces its versions on `e5332001` as five u16 LE values: messages major, messages minor,
 * events major, events minor, operating mode (0 = bootloader, 1 = full application). Versions compare
 * as `major * 1000 + minor` (13.76 → 13076). A command below its minimum is not sent: `batteryChange`
 * falls back to `cassetteChange`, and a settings write is skipped and reported.
 *
 * When the version is unknown (no `e5332001` value seen yet) nothing is gated.
 */
object RisGate {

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
