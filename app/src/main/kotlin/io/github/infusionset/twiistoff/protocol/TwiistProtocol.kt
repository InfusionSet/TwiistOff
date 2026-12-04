package io.github.infusionset.twiistoff.protocol

/**
 * ============================================================================================
 *  PLACEHOLDER PROTOCOL LAYER. NOTHING IN THIS FILE IS A REAL TWIIST PUMP VALUE.
 * ============================================================================================
 *
 * The real Twiist BLE protocol (services, characteristics, framing, opcodes, pairing handshake,
 * encryption) is NOT yet known. For this placeholder layer it is
 * deliberately not real (the verified stack is in protocol/ and pump/). Until captures and analysis confirm a value,
 * it must not appear here as if it were real.
 *
 * Everything below exists so the app compiles and the UI can be exercised end to end:
 *  - [PlaceholderCodes] are indices into this file's own table, deliberately NOT meant to match any
 *    pump opcode. Frames are prefixed with [PLACEHOLDER_MAGIC] (ASCII) so a placeholder frame is
 *    unmistakable in any capture or log.
 *  - Decoders do not interpret pump responses. They return [TwiistResponse.Unknown] with the raw bytes.
 *
 * TODO(unverified): replace each section as soon as it is confirmed from a capture:
 *   - TODO(unverified) GATT service / characteristic UUIDs used for the command channel
 *   - TODO(unverified) frame structure (length, sequence, CRC, encryption / session keys)
 *   - TODO(unverified) pairing handshake (PIN entry, key exchange, bonding behaviour)
 *   - TODO(unverified) status / reservoir / battery / delivery state encodings
 *   - TODO(unverified) bolus, basal (temp and profile) encodings and acknowledgements
 *   - TODO(unverified) history record format and paging
 */

/** ASCII "TWOFF-PLACEHOLDER", prepended to every placeholder frame so it can never pass for a real one. */
val PLACEHOLDER_MAGIC: ByteArray = "TWOFF-PLACEHOLDER".toByteArray(Charsets.US_ASCII)

/** Indices into this app's own placeholder table. They are NOT pump opcodes. */
object PlaceholderCodes {
    const val PAIR: Int = 1
    const val GET_STATUS: Int = 2
    const val BOLUS: Int = 3
    const val SET_TEMP_BASAL: Int = 4
    const val CANCEL_TEMP_BASAL: Int = 5
    const val GET_HISTORY: Int = 6
}

/**
 * Commands TwiistOff can attempt to send. Placeholders only; see file header.
 * [affectsDelivery] marks commands that would change or start delivery on a real pump; the UI asks the
 * operator to confirm those (bench equipment only, never connected to a person).
 */
sealed class TwiistCommand(val label: String, val affectsDelivery: Boolean) {

    /** TODO(unverified): real pairing involves a PIN shown on the pump; modelled here as an optional string. */
    data class StartPairing(val pin: String? = null) : TwiistCommand("Pair (placeholder)", false)

    data object GetStatus : TwiistCommand("Get status (placeholder)", false)

    data class Bolus(val units: Double) : TwiistCommand("Bolus ${units}U (placeholder)", true)

    data class SetTempBasal(val unitsPerHour: Double, val durationMinutes: Int) :
        TwiistCommand("Temp basal ${unitsPerHour}U/h x ${durationMinutes}min (placeholder)", true)

    data object CancelTempBasal : TwiistCommand("Cancel temp basal (placeholder)", true)

    data class GetHistory(val sinceIndex: Int = 0) : TwiistCommand("Get history since #$sinceIndex (placeholder)", false)
}

/** Decoded pump output. Only [Unknown] is produced until the real protocol is understood. */
sealed interface TwiistResponse {
    /** Raw bytes we do not (yet) understand. */
    data class Unknown(val raw: ByteArray) : TwiistResponse {
        override fun toString(): String = "Unknown(${raw.toHex()})"
        override fun equals(other: Any?): Boolean = other is Unknown && raw.contentEquals(other.raw)
        override fun hashCode(): Int = raw.contentHashCode()
    }
}

/** Placeholder encoder/decoder pair. NOT the real wire format. */
object TwiistCodec {

    fun encode(command: TwiistCommand): ByteArray {
        val code = when (command) {
            is TwiistCommand.StartPairing -> PlaceholderCodes.PAIR
            TwiistCommand.GetStatus -> PlaceholderCodes.GET_STATUS
            is TwiistCommand.Bolus -> PlaceholderCodes.BOLUS
            is TwiistCommand.SetTempBasal -> PlaceholderCodes.SET_TEMP_BASAL
            TwiistCommand.CancelTempBasal -> PlaceholderCodes.CANCEL_TEMP_BASAL
            is TwiistCommand.GetHistory -> PlaceholderCodes.GET_HISTORY
        }
        // TODO(unverified): body encodings are intentionally empty; amounts are NOT serialized into
        // placeholder frames, so a placeholder frame never carries a dose.
        return PLACEHOLDER_MAGIC + byteArrayOf(code.toByte())
    }

    fun decode(bytes: ByteArray): TwiistResponse = TwiistResponse.Unknown(bytes)
}

fun ByteArray.toHex(): String = joinToString(" ") { "%02X".format(it) }

/** Parses "AA BB 0xCC dd" style input. Returns null if malformed. */
fun parseHex(text: String): ByteArray? {
    val tokens = text.trim().split(Regex("[\\s,]+")).filter { it.isNotEmpty() }
        .map { it.removePrefix("0x").removePrefix("0X") }
    if (tokens.isEmpty()) return ByteArray(0)
    // Allow a single unspaced string like "A1B2C3".
    val flat = if (tokens.size == 1 && tokens[0].length > 2) tokens[0].chunked(2) else tokens
    return try {
        ByteArray(flat.size) { i ->
            require(flat[i].length in 1..2)
            flat[i].toInt(16).toByte()
        }
    } catch (_: IllegalArgumentException) {
        null
    }
}
