package io.github.infusionset.twiistoff.protocol

/**
 * Already-sealed wire bytes for the transport / counter-replay experiments.
 *
 * A sealed frame is `LE64(packet) || AES-CCM(appKey, nonce=packet)(frame)`, i.e. exactly the bytes
 * a client writes to `e5332018`. Bench replay tooling wrote these verbatim with
 * `POST /write?key=e5332018`; `POST /pump/raw-wire` gives the same capability from the phone.
 *
 * This object is pure so the size rule and hex parsing are unit-tested. The bytes themselves are
 * NOT validated cryptographically here - the arm/decrypt check happens in `PumpLink.rawWire`.
 */
object RawWireBytes {

    /** Short UUID of the command characteristic every sealed frame is written to. */
    const val COMMAND_CHARACTERISTIC = "e5332018"

    /**
     * Hard cap for a single write. Pre-sealed command frames stay under 255 bytes; larger blobs are
     * almost certainly a paste error and are refused explicitly instead of being chunked (chunking
     * would change the wire bytes and invalidate the counter experiment).
     */
    const val MAX_BYTES = 255

    /**
     * Parse hex bytes as pasted from a script (`"0100…"`, `"01 00 …"`, with optional `0x` prefix).
     * Returns null for non-hex or an odd number of nibbles.
     */
    fun parse(text: String): ByteArray? {
        var cleaned = text.trim()
        if (cleaned.startsWith("0x", ignoreCase = true)) cleaned = cleaned.substring(2)
        cleaned = cleaned.replace(Regex("[\\s,:_-]"), "")
        if (cleaned.isEmpty() || cleaned.length % 2 != 0) return null
        if (!cleaned.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) return null
        return ByteArray(cleaned.length / 2) { i ->
            ((Character.digit(cleaned[i * 2], 16) shl 4) or Character.digit(cleaned[i * 2 + 1], 16)).toByte()
        }
    }

    /** Operator-facing reason the bytes cannot be written, or null when they can. */
    fun rejectReason(bytes: ByteArray?): String? = when {
        bytes == null -> "hex is not valid bytes"
        bytes.isEmpty() -> "hex is empty"
        bytes.size > MAX_BYTES ->
            "wire frame is ${bytes.size} bytes; refusing more than $MAX_BYTES (a sealed frame this " +
                "large is a paste error - the app would need chunking, which changes the wire bytes)"
        else -> null
    }
}
