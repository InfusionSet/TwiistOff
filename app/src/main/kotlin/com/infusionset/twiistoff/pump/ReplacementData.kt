package com.infusionset.twiistoff.pump

import java.security.MessageDigest
import java.time.Instant

/**
 * Replacement / provisioning blob and its exact read/write shape on characteristic `e5332027`.
 *
 * **Layout** (bench-verified):
 *
 * ```
 * replacement.info (538 B, big-endian header)
 *   off  0  u32  recoverVersion                = 0
 *   off  4  u32  recoverSigVersion             = 1
 *   off  8  u32  recoverCryptVersion           = 1
 *   off 12  u64  recoverExpirationDate_UTC     Unix seconds = issue time + exactly 180 days
 *   off 20  390  recoverBLOB                   opaque, pump-bound ciphertext-like material
 *   off 410 128  reserved                      all zero
 * then the DER ECDSA P-256 signature is appended (70-72 B), giving a total of 608-610 bytes.
 * ```
 *
 * The DER length byte makes the total data-dependent: **608-610 B, never a fixed 609.** The write
 * path sends `blob || crc32Le(blob)` as packet-numbered BLE writes `[n | up to 243 data]`, n from 1
 * (244/244/127, 244/244/128 or 244/244/129 depending on the signature length; [framedChunks]). The read path is notifications on
 * `e5332027`: `[packetNum(1 byte) | up to 243 bytes data]`, packets 1..N, then packet 255 with a
 * 1-byte status (0 = success); a plain GATT read is refused ([PumpLink.readReplacementBlob]).
 *
 * This object is pure (no BLE, no Android) so chunking, size validation and the expiration field
 * are pinned by unit tests.
 *
 * SAFETY: a wrong or foreign blob can de-provision the pump and force a re-pair /
 * re-registration. This is credential material: bench-only, never on a pump that is in use.
 */
object ReplacementData {

    /** Short UUID of the replacement-data characteristic (write / notify). */
    const val CHARACTERISTIC = "e5332027"

    /** Payload bytes per BLE write/notification packet. */
    const val CHUNK_SIZE = 243

    /** `replacement.info` size: 20 + 390 + 128. */
    const val INFO_BYTES = 538

    /** DER ECDSA P-256 signature length range (the DER length byte varies 70-72). */
    const val SIGNATURE_MIN = 70
    const val SIGNATURE_MAX = 72

    /** Smallest/largest complete replacement blob: 538 + 70..72. */
    const val MIN_BYTES = INFO_BYTES + SIGNATURE_MIN
    const val MAX_BYTES = INFO_BYTES + SIGNATURE_MAX

    /** Offset of `recoverExpirationDate_UTC` in `info`: u64 big-endian Unix seconds. */
    const val EXPIRATION_OFFSET = 12

    /** A blob is valid for exactly 180 days from issue. */
    const val VALIDITY_DAYS = 180L

    /** What a pasted blob looks like before it is written. Never writes anything. */
    data class Preview(
        val size: Int,
        val valid: Boolean,
        val error: String? = null,
        val sha256: String = "",
        /** The BLE write sizes ([framedChunks]: packet number + data, CRC32 in the last); empty when the size is invalid. */
        val chunkSizes: List<Int> = emptyList(),
        /** Total minus [INFO_BYTES]; expected 70-72 for a DER ECDSA P-256 signature. */
        val signatureBytes: Int = 0,
        /** DER SEQUENCE + length byte sanity check of the appended signature. */
        val derSignatureOk: Boolean = false,
        /** `info[12..19]` as a UTC ISO-8601 string (issue time + 180 days). */
        val expirationUtc: String? = null,
    )

    /**
     * Split a 608-610-byte blob into its 243-byte data pieces (no packet number, no CRC). The pump's
     * write format is [framedChunks]; this split is the shape of the readback's data packets.
     */
    fun chunks(blob: ByteArray): List<ByteArray> {
        require(blob.size in MIN_BYTES..MAX_BYTES) {
            "replacement blob must be $MIN_BYTES-$MAX_BYTES bytes (538 info + 70-72 DER signature), " +
                "got ${blob.size}"
        }
        return blob.toList().chunked(CHUNK_SIZE).map { it.toByteArray() }
    }

    /**
     * The blob's **write** packets: each `[packetNum | up to 243 data]`, numbered from 1, over
     * `blob || crc32Le(blob)`.
     *
     * e5332027 traffic is packet-numbered. The readback is `[packetNum | data]`, packets 1..N then
     * `255 | status`, and a write of `00` — packet 0 — is the readback trigger. The blob write is the same
     * shape, with the blob's CRC32 (IEEE, little-endian) appended: 244/244/128 bytes for a 609-byte
     * blob, answered `FF 00`; a write without the CRC is answered `FF 02`. The CRC covers the blob
     * only, not the packet numbers.
     */
    fun framedChunks(blob: ByteArray): List<ByteArray> {
        val body = blob + crc32Le(blob)
        return body.toList().chunked(CHUNK_SIZE)
            .mapIndexed { i, chunk -> byteArrayOf((i + 1).toByte()) + chunk.toByteArray() }
    }

    /** CRC32 (IEEE, zlib polynomial) of the blob, little-endian — the 4 bytes the pump validates. */
    fun crc32Le(data: ByteArray): ByteArray {
        val crc = java.util.zip.CRC32()
        crc.update(data)
        val v = crc.value
        return byteArrayOf(
            (v and 0xFF).toByte(),
            ((v shr 8) and 0xFF).toByte(),
            ((v shr 16) and 0xFF).toByte(),
            ((v shr 24) and 0xFF).toByte(),
        )
    }

    /** Standard lowercase SHA-256 hex of the blob (shown in the UI and the REST preview). */
    fun sha256Hex(blob: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(blob).joinToString("") { "%02x".format(it) }

    /**
     * Parse a blob pasted as hex (spaces, colons, commas, dashes and a leading `0x` are tolerated).
     * Returns null when the text is not valid hex or has an odd number of nibbles.
     */
    fun parseHex(text: String): ByteArray? {
        var cleaned = text.trim()
        if (cleaned.startsWith("0x", ignoreCase = true)) cleaned = cleaned.substring(2)
        cleaned = cleaned.replace(Regex("[\\s,:_-]"), "")
        if (cleaned.isEmpty()) return null
        if (cleaned.length % 2 != 0) return null
        if (!cleaned.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) return null
        return ByteArray(cleaned.length / 2) { i ->
            ((Character.digit(cleaned[i * 2], 16) shl 4) or Character.digit(cleaned[i * 2 + 1], 16)).toByte()
        }
    }

    /** Parse + validate a blob; null when it is not a complete 608-610-byte replacement blob. */
    fun completeBlob(text: String): ByteArray? =
        parseHex(text)?.takeIf { it.size in MIN_BYTES..MAX_BYTES }

    /** Build the review shown before the two-step confirm. Never writes anything. */
    fun preview(text: String): Preview {
        val blob = parseHex(text)
            ?: return Preview(
                size = 0,
                valid = false,
                error = "not valid hex (expected ${MIN_BYTES * 2}-${MAX_BYTES * 2} hex characters)",
            )
        val sizeOk = blob.size in MIN_BYTES..MAX_BYTES
        return Preview(
            size = blob.size,
            valid = sizeOk,
            error = if (sizeOk) {
                null
            } else {
                "blob is ${blob.size} bytes; the replacement record is a 538-byte info block plus a " +
                    "70-72-byte DER ECDSA signature = $MIN_BYTES-$MAX_BYTES bytes"
            },
            sha256 = sha256Hex(blob),
            chunkSizes = if (sizeOk) framedChunks(blob).map { it.size } else emptyList(),
            signatureBytes = (blob.size - INFO_BYTES).coerceAtLeast(0),
            derSignatureOk = derSignatureLooksValid(blob),
            expirationUtc = expirationUtc(blob),
        )
    }

    /** Raw u64 big-endian expiration (Unix seconds) from `info[12..19]`, or null when too short. */
    fun expirationUnixSeconds(blob: ByteArray): Long? {
        if (blob.size < EXPIRATION_OFFSET + 8) return null
        var v = 0L
        for (i in 0 until 8) {
            v = (v shl 8) or (blob[EXPIRATION_OFFSET + i].toLong() and 0xFF)
        }
        return v
    }

    /**
     * Expiration field as a UTC ISO-8601 string, e.g. `2027-05-28T01:01:33Z`. Returns null for an
     * all-zero or clearly nonsensical value (the raw u64 can exceed [java.time.Instant]'s range, and
     * a wrong/foreign blob may not carry a timestamp we should trust).
     */
    fun expirationUtc(blob: ByteArray): String? =
        expirationUnixSeconds(blob)
            ?.takeIf { it in 1..MAX_SANE_UNIX_SECONDS }
            ?.let { Instant.ofEpochSecond(it).toString() }

    /** 9999-12-31T23:59:59Z: generous upper bound that stays inside [java.time.Instant]'s range. */
    private const val MAX_SANE_UNIX_SECONDS = 253_402_300_799L

    /**
     * Sanity check: the appended signature should start with a DER SEQUENCE whose length byte
     * matches the remaining bytes. Informational - the pump/cloud are the authority, but a
     * non-DER tail usually means the paste was truncated or concatenated with something else.
     */
    fun derSignatureLooksValid(blob: ByteArray): Boolean {
        if (blob.size <= INFO_BYTES) return false
        val sigLen = blob.size - INFO_BYTES
        if (sigLen < SIGNATURE_MIN || sigLen > SIGNATURE_MAX) return false
        val seq = blob[INFO_BYTES].toInt() and 0xFF
        val lenByte = blob[INFO_BYTES + 1].toInt() and 0xFF
        return seq == 0x30 && lenByte == sigLen - 2
    }

    // ---- Readback framing ----------------------------------------------------------------------

    /** One notification value from `e5332027`: `[packetNum(1 B) | data]`. */
    data class ReadPacket(val number: Int, val data: ByteArray)

    /** Reassembled stored-blob readback plus its framing diagnostics. */
    data class Reassembled(
        val blob: ByteArray,
        val chunkSizes: List<Int>,
        /** Status byte from the packet-255 end notification; 0 = success. Null if it never arrived. */
        val statusCode: Int?,
        val statusSeen: Boolean,
        /** Packets were contiguous from 1 and the total is a complete 608-610-byte record. */
        val complete: Boolean,
        val missingPackets: List<Int>,
        val error: String? = null,
    )

    /** Split one raw `e5332027` notification value into packet number + data. */
    fun parseReadPacket(value: ByteArray): ReadPacket? {
        if (value.isEmpty()) return null
        return ReadPacket(value[0].toInt() and 0xFF, value.copyOfRange(1, value.size))
    }

    /**
     * The pump's **finalisation ack** after a blob write, pushed on `e5332027` as
     * `[responseCode(1 B) | transferResult(1 B)]` (byte0, byte1). The write is good only on
     * `responseCode == 0xFF && transferResult == 0` (`FF00`); `FF01` (transferResult = 1) is the
     * pump saying it did **not** accept the blob. Note this is the same wire shape as the readback
     * terminator (packet 255 + 1-byte status), so [reassemble] already extracts the status byte; this
     * parser names the two fields for the write path. The transport is a notification (a GATT read
     * of e5332027 is refused).
     */
    data class WriteAck(val responseCode: Int, val transferResult: Int) {
        /** True only for `FF00` — the pump accepted (adopted) the blob. */
        val adopted: Boolean get() = responseCode == 0xFF && transferResult == 0
        val hex: String get() = "%02X%02X".format(responseCode, transferResult)
    }

    /** Parse a finalisation-ack notification. Null if empty; a lone `0xFF` is treated as `FF00`. */
    fun parseWriteAck(value: ByteArray): WriteAck? {
        if (value.isEmpty()) return null
        val code = value[0].toInt() and 0xFF
        val result = if (value.size >= 2) value[1].toInt() and 0xFF else 0
        return WriteAck(code, result)
    }

    // ---- Write-window classification -----------------------------------------------------------

    /** One notification seen in a write window, classified. */
    data class Note(val kind: Kind, val hex: String, val status: Int? = null) {
        enum class Kind { PUSH_PACKET, PUSH_END, ACK, UNKNOWN }
    }

    /** What the notifications seen during a write say about the pump's verdict. */
    data class AckWindow(
        val notes: List<Note>,
        /** Data packets of record pushes the pump sent during the write. */
        val pushPackets: Int,
        /** The first standalone `FF|status` (the write ack), if one arrived. */
        val ack: WriteAck?,
        /** A standalone `FF|status` with a non-zero status: the pump flagged the write. */
        val rejected: Boolean,
        /** A standalone `FF00` and no contradicting standalone: the transfer was accepted. */
        val accepted: Boolean,
    )

    /**
     * Classify the notifications seen while writing chunks.
     *
     * The 2-byte `FF|status` shape is used for **two** things: the pump's finalisation ack for the
     * write, and the terminator of a stored-record push (`[packetNum | data]` … then `FF|readStatus`).
     * A push can arrive in the middle of a write, and its terminator is indistinguishable from the ack
     * by value alone. On 2026-12-04 the ack parser took that terminator (`FF00`) as a success while the
     * pump's actual answer was a later standalone `FF01`. So classify by **sequence**: a 2-byte FF that
     * follows data packets closes that push; a 2-byte FF with no open push is a standalone ack.
     */
    fun classifyWriteWindow(values: List<ByteArray>): AckWindow {
        val notes = mutableListOf<Note>()
        var pushOpen = false
        var pushes = 0
        var ack: WriteAck? = null
        var rejected = false
        var standaloneOk = false
        for (v in values) {
            val hex = v.joinToString("") { "%02X".format(it) }
            if (v.size == 2 && (v[0].toInt() and 0xFF) == 0xFF) {
                val w = parseWriteAck(v)!!
                if (pushOpen) {
                    notes += Note(Note.Kind.PUSH_END, hex, w.transferResult)
                    pushOpen = false
                } else {
                    notes += Note(Note.Kind.ACK, hex, w.transferResult)
                    if (ack == null) ack = w
                    if (w.transferResult != 0) rejected = true else standaloneOk = true
                }
            } else if (v.size > 2) {
                notes += Note(Note.Kind.PUSH_PACKET, hex.take(8) + "…")
                pushOpen = true
                pushes++
            } else {
                notes += Note(Note.Kind.UNKNOWN, hex)
            }
        }
        return AckWindow(
            notes = notes,
            pushPackets = pushes,
            ack = ack,
            rejected = rejected,
            accepted = standaloneOk && !rejected,
        )
    }

    /**
     * Reassemble the packet-numbered push the pump sends when the `e5332027` notify CCCD is
     * enabled: data packets numbered 1..N (each up to [CHUNK_SIZE] bytes), then packet 255 with a
     * 1-byte status. The end packet is not part of the blob.
     */
    fun reassemble(values: List<ByteArray>): Reassembled {
        var statusCode: Int? = null
        var statusSeen = false
        var error: String? = null
        val data = java.util.TreeMap<Int, ByteArray>()
        for (value in values) {
            val packet = parseReadPacket(value) ?: continue
            if (packet.number == 255) {
                statusCode = packet.data.firstOrNull()?.toInt()?.and(0xFF)
                statusSeen = true
                continue
            }
            if (packet.number == 0) continue // status/padding packet, not blob data
            if (packet.data.size > CHUNK_SIZE) {
                error = "packet ${packet.number} carried ${packet.data.size} bytes (max $CHUNK_SIZE)"
                continue
            }
            if (data.put(packet.number, packet.data) != null) {
                error = "duplicate packet ${packet.number}"
            }
        }
        val numbers = data.keys.sorted()
        if (numbers.isEmpty()) {
            return Reassembled(
                blob = ByteArray(0),
                chunkSizes = emptyList(),
                statusCode = statusCode,
                statusSeen = statusSeen,
                complete = false,
                missingPackets = emptyList(),
                error = error ?: "no data packets",
            )
        }
        val missing = (1..numbers.last()).filter { it !in data }
        val blob = numbers.fold(ByteArray(0)) { acc, n -> acc + data.getValue(n) }
        val complete = missing.isEmpty() && blob.size in MIN_BYTES..MAX_BYTES
        return Reassembled(
            blob = blob,
            chunkSizes = numbers.map { data.getValue(it).size },
            statusCode = statusCode,
            statusSeen = statusSeen,
            complete = complete,
            missingPackets = missing,
            error = error,
        )
    }

    /**
     * Package names for a reassembled readback, with the blob's size/SHA/expiry/signature checks.
     * Returns null when no data packets arrived.
     */
    fun describeReadback(reassembled: Reassembled): ReadbackSummary? {
        if (reassembled.blob.isEmpty()) return null
        return ReadbackSummary(
            bytes = reassembled.blob.size,
            sha256 = sha256Hex(reassembled.blob),
            hex = reassembled.blob.joinToString("") { "%02X".format(it) },
            chunkSizes = reassembled.chunkSizes,
            statusCode = reassembled.statusCode,
            complete = reassembled.complete,
            missingPackets = reassembled.missingPackets,
            expirationUtc = expirationUtc(reassembled.blob),
            signatureBytes = (reassembled.blob.size - INFO_BYTES).coerceAtLeast(0),
            derSignatureOk = derSignatureLooksValid(reassembled.blob),
        )
    }

    /** Compact, transport-agnostic description of a reassembled stored blob. */
    data class ReadbackSummary(
        val bytes: Int,
        val sha256: String,
        val hex: String,
        val chunkSizes: List<Int>,
        val statusCode: Int?,
        val complete: Boolean,
        val missingPackets: List<Int>,
        val expirationUtc: String?,
        val signatureBytes: Int,
        val derSignatureOk: Boolean,
    )
}
