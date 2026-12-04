package io.github.infusionset.twiistoff.protocol

import io.github.infusionset.twiistoff.crypto.AesCcm
import io.github.infusionset.twiistoff.crypto.Hkdf
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Twiist command-channel crypto and frame codec, recovered 2026-11-29 and verified on the bench:
 *
 *   appKey    = HKDF-SHA256(LTSS, salt = e5332024 value, info = "e15e86a87e870407d581", L = 16)
 *   risSigKey = HKDF-SHA256(LTSS, salt = e5332023[0:16],  info = "f093dbc006c3aa0b3eac", L = 16)
 *   wire      = LE64(packet) || AES-CCM(appKey, iv = LE64(packet), aad = LE64(packet))(frame)
 *   frame     = len(4 LE) | seq(4 LE) | opcode(2 BE) | payload | auth(8) | crc16(2 LE)
 *   auth(8)   = HMAC-SHA256(risSigKey, frame[0:len-10])[0:8]
 *   crc16     = CRC-16/MCRF4XX over frame[0:len-2], LE
 *
 * Packet numbers are shared by both directions and advance once per frame; a reply carries the
 * same packet number as its request. The first command of a session uses sequence number
 * `startSeq` (the u32 trailer of the e5332023 read).
 */
class TwiistChannel(
    private val ltss: ByteArray,
    private val sessionSalt: ByteArray,
    private val risSalt: ByteArray,
    val startSeq: Long,
) {
    val appKey: ByteArray = Hkdf.sha256(ltss, sessionSalt, APP_INFO, 16)
    val risKey: ByteArray = Hkdf.sha256(ltss, risSalt, RIS_INFO, 16)

    companion object {
        val APP_INFO = hex("e15e86a87e870407d581")
        val RIS_INFO = hex("f093dbc006c3aa0b3eac")
        const val TAG_LEN = 16

        fun hex(s: String): ByteArray {
            val out = ByteArray(s.length / 2)
            for (i in out.indices) out[i] = ((Character.digit(s[i * 2], 16) shl 4) or Character.digit(s[i * 2 + 1], 16)).toByte()
            return out
        }
    }

    /** Build the plaintext frame (header + payload + auth + crc). */
    fun buildFrame(seq: Long, opcode: Int, payload: ByteArray = ByteArray(0)): ByteArray {
        val bodyLen = 4 + 4 + 2 + payload.size
        val total = bodyLen + 8 + 2
        val body = ByteBuffer.allocate(bodyLen).order(ByteOrder.LITTLE_ENDIAN)
        body.putInt(total)
        body.putInt(seq.toInt())
        // opcode is big-endian on the wire
        body.put((opcode shr 8).toByte())
        body.put(opcode.toByte())
        body.put(payload)
        val auth = javax.crypto.Mac.getInstance("HmacSHA256").apply {
            init(javax.crypto.spec.SecretKeySpec(risKey, "HmacSHA256"))
        }.doFinal(body.array()).copyOf(8)
        val out = ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN)
        out.put(body.array())
        out.put(auth)
        val crc = TwiistProtocolFrame.crc16Mcrf4xx(out.array().copyOf(total - 2))
        out.putShort(crc.toShort())
        return out.array()
    }

    /** Encrypt a frame for the wire: LE64(packet) || ciphertext || tag. */
    fun seal(packet: Long, frame: ByteArray): ByteArray {
        val iv = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(packet).array()
        return iv + AesCcm.seal(appKey, iv, iv, frame, TAG_LEN)
    }

    /** Decrypt a wire value; verifies the AEAD tag. Returns null if it does not verify. */
    fun open(wire: ByteArray): ByteArray? {
        if (wire.size < 8 + TAG_LEN) return null
        val iv = wire.copyOf(8)
        return AesCcm.open(appKey, iv, iv, wire.copyOfRange(8, wire.size), TAG_LEN)
    }

    /** Packet number carried by a wire value. */
    fun packetOf(wire: ByteArray): Long =
        ByteBuffer.wrap(wire, 0, 8).order(ByteOrder.LITTLE_ENDIAN).long

    data class Frame(val seq: Long, val opcode: Int, val payload: ByteArray, val authOk: Boolean, val crcOk: Boolean) {
        val isResponseToStatus: Boolean get() = opcode == 0x0200 || opcode == 0x8304 || opcode == 0x8705
    }

    /** Parse + validate a decrypted frame. */
    fun parse(frame: ByteArray): Frame? {
        if (frame.size < 20) return null
        val bb = ByteBuffer.wrap(frame).order(ByteOrder.LITTLE_ENDIAN)
        val len = bb.int
        if (len != frame.size) return null
        val seq = bb.int.toLong() and 0xFFFFFFFFL
        // opcode is big-endian on the wire
        val opcode = ((frame[8].toInt() and 0xFF) shl 8) or (frame[9].toInt() and 0xFF)
        val payload = frame.copyOfRange(10, frame.size - 10)
        val auth = frame.copyOfRange(frame.size - 10, frame.size - 2)
        val crcField = ByteBuffer.wrap(frame, frame.size - 2, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xFFFF
        val crcOk = TwiistProtocolFrame.crc16Mcrf4xx(frame.copyOf(frame.size - 2)) == crcField
        val mac = javax.crypto.Mac.getInstance("HmacSHA256").apply {
            init(javax.crypto.spec.SecretKeySpec(risKey, "HmacSHA256"))
        }.doFinal(frame.copyOfRange(0, frame.size - 10)).copyOf(8)
        val authOk = auth.contentEquals(mac)
        return Frame(seq, opcode, payload, authOk, crcOk)
    }
}
