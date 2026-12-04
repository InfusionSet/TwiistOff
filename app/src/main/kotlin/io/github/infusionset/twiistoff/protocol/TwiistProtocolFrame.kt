package io.github.infusionset.twiistoff.protocol

/**
 * Real Twiist frame layout:
 *
 *   len(4 LE) | seq(4 LE) | opcode(2 BE) | payload | auth(8) | crc16(2 LE)
 *
 * `len` counts the whole frame including the CRC. The `auth` field is the pump's 8-byte
 * authentication/MAC field (docs/driver/crypto-and-transport.md §3) — this
 * builder lets a caller supply a candidate field and have the frame structurally well-formed.
 */
object TwiistProtocolFrame {

    /** CRC-16/MCRF4XX: reflected poly 0x8408, init 0xFFFF, little-endian on the wire. */
    fun crc16Mcrf4xx(data: ByteArray): Int {
        var crc = 0xFFFF
        for (b in data) {
            crc = crc xor (b.toInt() and 0xFF)
            repeat(8) {
                crc = if (crc and 1 != 0) (crc shr 1) xor 0x8408 else crc shr 1
            }
        }
        return crc and 0xFFFF
    }

    fun build(
        seq: Long,
        opcode: Int,
        payload: ByteArray = ByteArray(0),
        auth: ByteArray = ByteArray(0),
    ): ByteArray {
        val len = 4 + 4 + 2 + payload.size + auth.size + 2
        val out = java.nio.ByteBuffer.allocate(len).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        out.putInt(len)
        out.putInt(seq.toInt())
        out.putShort(opcode.toShort())
        out.put(payload)
        out.put(auth)
        val crc = crc16Mcrf4xx(out.array().copyOf(len - 2))
        out.putShort(crc.toShort())
        return out.array()
    }
}
