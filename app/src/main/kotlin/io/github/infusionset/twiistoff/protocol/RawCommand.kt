package io.github.infusionset.twiistoff.protocol

/**
 * Generic raw-opcode command assembly for the Dev "Raw command" panel and for documentation of the
 * `/pump/command` vs `/pump/command-token` split (see docs/using/rest-api.md).
 *
 * Two command families exist (docs/driver/crypto-and-transport.md §4):
 *
 *  - **Simple**: payload is fields only, no prefix (`getPumpIdentification` 0x0310,
 *    `getLogRecord` 0x0502, `verifyTherapySettings` 0x800F, CGM getters 0x8305/0x830F,
 *    `loopGetConfig` 0x8701, every opcode below 0x8000).
 *  - **Therapy**: payload is `therapyNumber(u16 LE) || fields` (settings writes and delivery).
 *
 * Getting this wrong is silent corruption: sending `verifyTherapySettings` through the token path
 * makes the pump reject a record that is otherwise accepted. [effectiveMode] encodes the rule in
 * one place, and is pinned by a unit test.
 */
object RawCommand {

    /** Prefix mode requested by the operator. */
    enum class PrefixMode(val wire: String, val label: String) {
        /** Pick Simple or Therapy from the opcode. */
        AUTO("auto", "Auto"),
        /** Never prepend the therapy number. */
        SIMPLE("simple", "Simple"),
        /** Always prepend the running therapy number. */
        THERAPY("therapy", "Therapy"),
        ;

        companion object {
            /** Parse a REST/UI value; null when it is not one of [wire]. */
            fun parse(raw: String?): PrefixMode? =
                entries.firstOrNull { it.wire.equals(raw?.trim(), ignoreCase = true) }
        }
    }

    /**
     * Known Simple commands that live in the 0x80xx-0x87xx range. Everything >= 0x8000 is a
     * Therapy command unless listed here (settings writes and delivery carry the number).
     */
    val SIMPLE_EXCEPTIONS: Set<Int> = setOf(0x800F, 0x8305, 0x830F, 0x8701)

    /** Ranges whose opcodes can start/stop/change delivery or prime: extra confirm required in the UI. */
    private val DELIVERY_RANGES = listOf(0x8100..0x84FF, 0x8900..0x8904)

    /** True when [opcode] is in the delivery-affecting range. */
    fun isDeliveryRange(opcode: Int): Boolean = DELIVERY_RANGES.any { opcode in it }

    /** The family an opcode belongs to, ignoring the request. */
    fun familyOf(opcode: Int): PrefixMode =
        if (opcode < 0x8000 || opcode in SIMPLE_EXCEPTIONS) PrefixMode.SIMPLE else PrefixMode.THERAPY

    /** Resolve [requested] to a concrete Simple or Therapy mode (never AUTO). */
    fun effectiveMode(opcode: Int, requested: PrefixMode = PrefixMode.AUTO): PrefixMode =
        if (requested == PrefixMode.AUTO) familyOf(opcode) else requested

    /** What will go on the wire: the effective mode and the full payload (prefix included). */
    data class Assembly(
        val requested: PrefixMode,
        val effective: PrefixMode,
        val payload: ByteArray,
        /** The therapy number used as prefix, or null for a Simple command. */
        val token: Int?,
    )

    /** Build the payload for [opcode] under [mode], prefixing `u16 LE(therapyToken)` for Therapy. */
    fun assemble(
        opcode: Int,
        payload: ByteArray,
        mode: PrefixMode = PrefixMode.AUTO,
        therapyToken: Int = 0,
    ): Assembly {
        val effective = effectiveMode(opcode, mode)
        return if (effective == PrefixMode.THERAPY) {
            Assembly(mode, effective, le16(therapyToken) + payload, therapyToken)
        } else {
            Assembly(mode, effective, payload, null)
        }
    }

    /** "0x800B setTime" style label for logs and the result card. */
    fun describe(opcode: Int): String = "0x%04X %s".format(opcode, ProtocolStatus.opcodeName(opcode))

    /** Extra line shown before sending a delivery-range opcode, or null for a read/settings command. */
    fun deliveryWarning(opcode: Int): String? =
        if (!isDeliveryRange(opcode)) {
            null
        } else {
            "0x%04X is in the delivery/prime range: the pump may start, change or stop insulin " +
                "delivery. Confirm the pump is on the bench and not connected to a person."
                .format(opcode)
        }

    private fun le16(v: Int): ByteArray =
        byteArrayOf((v and 0xFF).toByte(), ((v shr 8) and 0xFF).toByte())
}
