package io.github.infusionset.twiistoff.protocol

import io.github.infusionset.twiistoff.log.LogEntry

/**
 * Turns the structured pump log lines (`PUMP` tag, `TX op=0x… payload=…` / `RX …`) into plain
 * English using the recovered opcode/status tables. Anything that is not a pump frame is returned
 * as-is so the log stays complete.
 */
object PumpLogFormat {

    private val FRAME = Regex("""^(TX|RX) op=0x([0-9A-Fa-f]{1,4}) payload=([0-9A-Fa-f]*)$""")

    fun isFrame(e: LogEntry): Boolean = e.tag == "PUMP" && FRAME.matches(e.message)

    /**
     * True for BLE-layer lines that only carry sealed ciphertext (NOTIFY/READ/WRITE hex).
     * English mode hides these: they are the encrypted bytes, not protocol meaning.
     */
    fun isSealedNoise(e: LogEntry): Boolean {
        if (isFrame(e)) return false
        val m = e.message
        return m.startsWith("NOTIFY ") || m.startsWith("WRITE ") || m.startsWith("READ ")
    }

    /** English rendering, or null if the entry is not a pump frame. */
    fun english(e: LogEntry): String? {
        val m = FRAME.matchEntire(e.message) ?: return null
        val dir = m.groupValues[1]
        val op = m.groupValues[2].toInt(16)
        val payload = hexToBytes(m.groupValues[3])
        val arrow = if (dir == "TX") "\u2192" else "\u2190"
        val name = ProtocolStatus.opcodeName(op)

        if (op == 0x0200) return "$arrow ${ProtocolStatus.describePumpStatus(payload)}"
        if (op == 0xFF80) {
            val codeAt = nackCodeGuess(payload)
            val code = codeAt?.let { " (${ProtocolStatus.nackName(it)})" } ?: ""
            return "$arrow NACK$code for 0x%04X  %s".format(
                payload.take(2).fold(0) { acc, b -> (acc shl 8) or (b.toInt() and 0xFF) },
                payload.joinToString("") { "%02X".format(it) },
            )
        }

        val detail = describeValue(op, payload)
        return "$arrow $name$detail"
    }

    /**
     * NACK code: the raw `NackCode` u16 LE at payload bytes 2..3 (docs/driver/crypto-and-transport.md §4). Bytes
     * 6..7 are the low half of debugValue1, not a code.
     */
    private fun nackCodeGuess(p: ByteArray): Int? = ProtocolStatus.nackCode(p)

    private fun describeValue(op: Int, p: ByteArray): String {
        if (p.isEmpty()) return ""
        // Control payloads begin with the 2-byte running token.
        val v = if (p.size > 2) p.copyOfRange(2, p.size) else ByteArray(0)
        fun u16(b: ByteArray, i: Int) = (b[i].toInt() and 0xFF) or ((b[i + 1].toInt() and 0xFF) shl 8)
        fun u32(b: ByteArray) = (b[0].toLong() and 0xFF) or ((b[1].toLong() and 0xFF) shl 8) or
            ((b[2].toLong() and 0xFF) shl 16) or ((b[3].toLong() and 0xFF) shl 24)
        return when {
            op == 0x8003 || op == 0x8006 -> if (v.size >= 2) "  ${u16(v, 0) / 100.0} U" else "  token only"
            op == 0x820A -> if (v.size >= 4) "  ${u32(v) / 100.0} U" else "  ${v.size} bytes"
            op == 0x800F || op == 0x8100 -> "  digest ${v.size} bytes"
            op == 0x8804 || op == 0x8900 || op == 0x8901 || op == 0x8902 || op == 0x8903 ||
                op == 0x8103 -> "  token only"
            else -> if (v.isEmpty()) "" else "  0x" + v.joinToString("") { "%02X".format(it) }
        }
    }

    private fun hexToBytes(s: String): ByteArray {
        if (s.length % 2 != 0) return ByteArray(0)
        return ByteArray(s.length / 2) { i ->
            ((Character.digit(s[i * 2], 16) shl 4) or Character.digit(s[i * 2 + 1], 16)).toByte()
        }
    }
}
