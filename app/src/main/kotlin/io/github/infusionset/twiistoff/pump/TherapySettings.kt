package io.github.infusionset.twiistoff.pump

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Therapy settings and the digest the pump checks before accepting delivery commands.
 *
 * Layout verified against a live set-change the pump accepted (2026-11-28). All pattern blocks are
 * `48 x u16 little-endian` followed by `CRC-16/MCRF4XX(values)` little-endian. The digest is the
 * concatenation below; the pump's `verifyTherapySettings` (0x800F) returns 01 only when its stored
 * settings produce exactly these bytes.
 *
 * ```
 * digest = carbCrc(2) | isfCrc(2) | targetCrc(2) | targetCrc2(2) | deliveryLimits(4) |
 *          flags(2) | loopConfig(8) | insulinModel(1) | fixed(7) | constantTail(8)
 * ```
 */
object TherapySettings {

    /** The 8-byte tail observed constant across every captured digest (this firmware). */
    val CONSTANT_TAIL = hex("581BA861581B5046")

    data class Values(
        val basal: ShortArray = ShortArray(48) { 200 },            // wire c800 (200 = 2.00 U/h units)
        val isf: ShortArray = ShortArray(48) { 0x0708 },           // wire 0807
        val carbs: ShortArray = ShortArray(48) { 0x001F },         // wire 1f00
        val targetSleep: ShortArray = ShortArray(48) { i -> if (i == 0) 0x2328 else 0x2710 },  // 2823 + 1027*47
        val targetActive: ShortArray = ShortArray(48) { i -> if (i == 0) 0x2328 else 0x2710 },
        val deliveryLimits: ByteArray = hex("98085802"),
        val loopConfig: ByteArray = hex("DC1E401F401FE02EB036"),
        val insulinModel: Byte = 0x01,
    )

    fun crc16Mcrf4xx(data: ByteArray): Int {
        var crc = 0xFFFF
        for (b in data) {
            crc = crc xor (b.toInt() and 0xFF)
            repeat(8) { crc = if (crc and 1 != 0) (crc shr 1) xor 0x8408 else crc shr 1 }
        }
        return crc and 0xFFFF
    }

    private fun le16(v: Int): ByteArray = byteArrayOf((v and 0xFF).toByte(), ((v shr 8) and 0xFF).toByte())

    /** Wire block for a pattern message: 48 x u16 values then the CRC of those 96 bytes. */
    fun patternBlock(values: ShortArray): ByteArray {
        val buf = ByteBuffer.allocate(values.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        values.forEach { buf.putShort(it) }
        val bytes = buf.array()
        return bytes + le16(crc16Mcrf4xx(bytes))
    }

    /** The exact payload value to send with 0x800D (two blocks). */
    fun targetPayload(v: Values): ByteArray = patternBlock(v.targetSleep) + patternBlock(v.targetActive)

    /** The full 40-byte therapy digest (carb CRC .. display upper). */
    fun digest(v: Values): ByteArray {
        val out = ByteArray(40)
        var o = 0
        fun put(b: ByteArray) { System.arraycopy(b, 0, out, o, b.size); o += b.size }

        put(le16(crc16Mcrf4xx(patternValues(v.carbs))))
        put(le16(crc16Mcrf4xx(patternValues(v.isf))))
        put(le16(crc16Mcrf4xx(patternValues(v.targetSleep))))
        put(le16(crc16Mcrf4xx(patternValues(v.targetActive))))
        put(v.deliveryLimits)
        put(byteArrayOf(0, 0))
        put(v.loopConfig)
        out[o++] = v.insulinModel
        put(hex("00000000010101"))
        put(CONSTANT_TAIL)
        return out
    }

    /**
     * The 42-byte `VerifyTherapySettingsMessage` record as it goes on the wire:
     * `basalPatternCrc16(2) || digest(40)`.
     *
     * `verifyTherapySettings` (0x800F) is a *Simple* command: this payload is sent with NO prefix.
     * `startBasal` (0x8100) is a *Therapy* command: `nextValidTherapyNumber(2) || this record`.
     */
    fun fullRecord(v: Values): ByteArray =
        le16(crc16Mcrf4xx(patternValues(v.basal))) + digest(v)

    private fun patternValues(values: ShortArray): ByteArray {
        val buf = ByteBuffer.allocate(values.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        values.forEach { buf.putShort(it) }
        return buf.array()
    }

    private fun hex(s: String): ByteArray {
        val out = ByteArray(s.length / 2)
        for (i in out.indices) out[i] = ((Character.digit(s[i * 2], 16) shl 4) or Character.digit(s[i * 2 + 1], 16)).toByte()
        return out
    }
}
