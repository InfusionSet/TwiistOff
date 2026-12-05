package com.infusionset.twiistoff.pump

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the replacement / provisioning blob shape and the readback framing.
 *
 * Established by bench analysis of the blob's own structure:
 *  - blob = 538-byte `info` block + a 70-72-byte DER ECDSA P-256 signature => **608-610 bytes**
 *  - `info[12..19]` = u64 big-endian Unix-seconds expiry, always issue time + 180 days
 *  - write/read chunks are 243 bytes max; the number of chunks depends on the actual length
 *  - readback = notifications `[packetNum(1B) | data]`, packets 1..N then packet 255 + 1B status
 *
 * The blobs here are synthetic; the real provisioning blob is unit credential material and must
 * never be committed.
 */
class ReplacementDataTest {

    private fun synthetic(size: Int = 609): ByteArray =
        ByteArray(size) { (it % 256).toByte() }

    private fun syntheticHex(size: Int = 609): String =
        synthetic(size).joinToString("") { "%02X".format(it) }

    /** A plausible DER tail so the informational signature sanity check passes. */
    private fun withDerSignature(blob: ByteArray): ByteArray {
        val sigLen = blob.size - ReplacementData.INFO_BYTES
        blob[ReplacementData.INFO_BYTES] = 0x30
        blob[ReplacementData.INFO_BYTES + 1] = (sigLen - 2).toByte()
        return blob
    }

    private fun withExpiration(blob: ByteArray, unixSeconds: Long): ByteArray {
        for (i in 0 until 8) {
            blob[ReplacementData.EXPIRATION_OFFSET + i] =
                ((unixSeconds shr ((7 - i) * 8)) and 0xFF).toByte()
        }
        return blob
    }

    private fun readPackets(blob: ByteArray, status: Int = 0): List<ByteArray> {
        val out = ReplacementData.chunks(blob).mapIndexed { i, chunk ->
            byteArrayOf((i + 1).toByte()) + chunk
        }.toMutableList()
        out.add(byteArrayOf(255.toByte(), status.toByte()))
        return out
    }

    @Test
    fun layoutConstantsArePinned() {
        assertEquals("e5332027", ReplacementData.CHARACTERISTIC)
        assertEquals(243, ReplacementData.CHUNK_SIZE)
        assertEquals(538, ReplacementData.INFO_BYTES)
        assertEquals(70, ReplacementData.SIGNATURE_MIN)
        assertEquals(72, ReplacementData.SIGNATURE_MAX)
        assertEquals(608, ReplacementData.MIN_BYTES)
        assertEquals(610, ReplacementData.MAX_BYTES)
        assertEquals(12, ReplacementData.EXPIRATION_OFFSET)
        assertEquals(180L, ReplacementData.VALIDITY_DAYS)
        assertEquals(3, ReplacementData.chunks(synthetic(610)).size)
    }

    @Test
    fun chunkSizesAreDerivedFromTheActualBlobLength() {
        assertEquals(listOf(243, 243, 122), ReplacementData.chunks(synthetic(608)).map { it.size })
        assertEquals(listOf(243, 243, 123), ReplacementData.chunks(synthetic(609)).map { it.size })
        assertEquals(listOf(243, 243, 124), ReplacementData.chunks(synthetic(610)).map { it.size })
    }

    @Test
    fun chunksConcatenateBackToTheBlob() {
        val blob = synthetic(609)
        val rejoined = ReplacementData.chunks(blob).fold(ByteArray(0)) { acc, c -> acc + c }
        assertTrue(rejoined.contentEquals(blob))
    }

    @Test
    fun chunkBoundariesCarryTheExpectedBytes() {
        val blob = synthetic(609)
        val chunks = ReplacementData.chunks(blob)
        assertEquals(0, chunks[0][0].toInt() and 0xFF)
        assertEquals(242, chunks[0][242].toInt() and 0xFF)
        assertEquals(243, chunks[1][0].toInt() and 0xFF)
        assertEquals(485 % 256, chunks[1][242].toInt() and 0xFF)
        assertEquals(486 % 256, chunks[2][0].toInt() and 0xFF)
        assertEquals(608 % 256, chunks[2][122].toInt() and 0xFF)
    }

    @Test(expected = IllegalArgumentException::class)
    fun shortBlobIsRejected() {
        ReplacementData.chunks(ByteArray(607))
    }

    @Test(expected = IllegalArgumentException::class)
    fun longBlobIsRejected() {
        ReplacementData.chunks(ByteArray(611))
    }

    @Test
    fun previewPinsTheSyntheticBlobSha256AndShape() {
        val p = ReplacementData.preview(syntheticHex(609))
        assertTrue(p.valid)
        assertNull(p.error)
        assertEquals(609, p.size)
        assertEquals(listOf(244, 244, 128), p.chunkSizes)
        assertEquals(71, p.signatureBytes)
        // SHA-256 of bytes 0x00, 0x01, ... (i % 256), computed independently of this code.
        assertEquals("e17d3c7364b6f1a6808ad7796a01c266eb3c0159b72210c94a8dfed24ae6d19d", p.sha256)
        // All-zero tail is not a DER SEQUENCE - flagged, but size-valid.
        assertFalse(p.derSignatureOk)
        assertNull(p.expirationUtc)
    }

    @Test
    fun previewAccepts608And610AndFlagsDer() {
        val p608 = ReplacementData.preview(withDerSignature(synthetic(608)).joinToString("") { "%02X".format(it) })
        assertTrue(p608.valid)
        assertEquals(70, p608.signatureBytes)
        assertTrue(p608.derSignatureOk)
        assertEquals(listOf(244, 244, 127), p608.chunkSizes)

        val p610 = ReplacementData.preview(withDerSignature(synthetic(610)).joinToString("") { "%02X".format(it) })
        assertTrue(p610.valid)
        assertEquals(72, p610.signatureBytes)
        assertTrue(p610.derSignatureOk)
        assertEquals(listOf(244, 244, 129), p610.chunkSizes)
    }

    @Test
    fun previewRejectsWrongSizeAndNonHex() {
        val short = ReplacementData.preview(syntheticHex(607))
        assertFalse(short.valid)
        assertNotNull(short.error)
        assertTrue(short.error!!.contains("607"))

        val long = ReplacementData.preview(syntheticHex(611))
        assertFalse(long.valid)

        val bad = ReplacementData.preview("not hex at all")
        assertFalse(bad.valid)
        assertNotNull(bad.error)
    }

    @Test
    fun expirationIsU64BigEndianUnixSeconds() {
        // 1_811_466_093 = 2027-05-28T01:01:33Z: an example expiry (issuance + exactly 180 days).
        val blob = withExpiration(synthetic(609), 1_811_466_093L)
        assertEquals(1_811_466_093L, ReplacementData.expirationUnixSeconds(blob))
        assertEquals("2027-05-28T01:01:33Z", ReplacementData.expirationUtc(blob))
        val p = ReplacementData.preview(blob.joinToString("") { "%02X".format(it) })
        assertEquals("2027-05-28T01:01:33Z", p.expirationUtc)
        // Big-endian, not little-endian: the first 4 bytes are zero.
        assertEquals(0, blob[ReplacementData.EXPIRATION_OFFSET].toInt())
        assertEquals(0, blob[ReplacementData.EXPIRATION_OFFSET + 3].toInt())
        assertEquals(0x6B, blob[ReplacementData.EXPIRATION_OFFSET + 4].toInt() and 0xFF)
    }

    @Test
    fun expirationIsNullWhenTooShortOrZero() {
        assertNull(ReplacementData.expirationUnixSeconds(ByteArray(12)))
        assertNull(ReplacementData.expirationUtc(ByteArray(609))) // all-zero -> 0 -> null
    }

    @Test
    fun parseHexToleratesScriptStyleSeparators() {
        assertEquals(
            listOf(0xAA, 0xBB, 0x01),
            ReplacementData.parseHex("AA BB:01")!!.map { it.toInt() and 0xFF },
        )
        assertEquals(listOf(0xAB), ReplacementData.parseHex("0xab")!!.map { it.toInt() and 0xFF })
        assertEquals(listOf(0x12, 0x34), ReplacementData.parseHex("12-34")!!.map { it.toInt() and 0xFF })
    }

    @Test
    fun parseHexRejectsOddLengthAndNonHex() {
        assertNull(ReplacementData.parseHex("AAB"))
        assertNull(ReplacementData.parseHex("ZZ"))
        assertNull(ReplacementData.parseHex(""))
        assertNull(ReplacementData.parseHex("   "))
    }

    @Test
    fun completeBlobRequiresThe608To610Range() {
        assertNotNull(ReplacementData.completeBlob(syntheticHex(608)))
        assertNotNull(ReplacementData.completeBlob(syntheticHex(610)))
        assertNull(ReplacementData.completeBlob(syntheticHex(607)))
        assertNull(ReplacementData.completeBlob(syntheticHex(611)))
    }

    @Test
    fun largestChunkFitsInOneAttWriteAtMtu247() {
        // A 243-byte attribute value needs MTU 246 (243 + 3 ATT overhead); 247 is what the pump
        // requires anyway, so a chunk always fits in one write with response.
        assertEquals(243, ReplacementData.CHUNK_SIZE)
        assertTrue(ReplacementData.CHUNK_SIZE + 4 <= 247)
    }

    // ---- Readback framing ---------------------------------------------------------------------

    @Test
    fun readbackReassemblesPacketNumberedChunksAndEndStatus() {
        val blob = synthetic(609)
        val r = ReplacementData.reassemble(readPackets(blob, status = 0))
        assertTrue(r.complete)
        assertEquals(listOf(243, 243, 123), r.chunkSizes)
        assertTrue(r.blob.contentEquals(blob))
        assertEquals(0, r.statusCode)
        assertTrue(r.statusSeen)
        assertTrue(r.missingPackets.isEmpty())
        assertNull(r.error)
    }

    @Test
    fun readbackHandles608And610Shapes() {
        val blob608 = synthetic(608)
        val r608 = ReplacementData.reassemble(readPackets(blob608))
        assertTrue(r608.complete)
        assertEquals(listOf(243, 243, 122), r608.chunkSizes)

        val blob610 = synthetic(610)
        val r610 = ReplacementData.reassemble(readPackets(blob610))
        assertTrue(r610.complete)
        assertEquals(listOf(243, 243, 124), r610.chunkSizes)
    }

    @Test
    fun readbackDoesNotIncludeTheEndPacketInTheBlob() {
        val blob = synthetic(608)
        val r = ReplacementData.reassemble(readPackets(blob, status = 7))
        assertEquals(608, r.blob.size)
        assertTrue(r.blob.contentEquals(blob))
        assertEquals(7, r.statusCode)
    }

    @Test
    fun readbackReportsMissingPackets() {
        val packets = readPackets(synthetic(609)).toMutableList()
        packets.removeAt(1) // drop packet 2
        val r = ReplacementData.reassemble(packets)
        assertFalse(r.complete)
        assertEquals(listOf(2), r.missingPackets)
        assertEquals(listOf(243, 123), r.chunkSizes)
    }

    @Test
    fun readbackFlagsDuplicatePacket() {
        val packets = readPackets(synthetic(608)).toMutableList()
        packets.add(1, packets[1]) // duplicate packet 2
        val r = ReplacementData.reassemble(packets)
        assertNotNull(r.error)
        assertTrue(r.error!!.contains("duplicate"))
    }

    @Test
    fun readbackRejectsOversizePacket() {
        val packets = mutableListOf(byteArrayOf(1) + ByteArray(ReplacementData.CHUNK_SIZE + 1))
        val r = ReplacementData.reassemble(packets)
        assertNotNull(r.error)
        assertTrue(r.error!!.contains("max ${ReplacementData.CHUNK_SIZE}"))
    }

    @Test
    fun readbackSummaryCarriesSizeShaExpiryAndSignatureChecks() {
        val blob = withDerSignature(withExpiration(synthetic(609), 1_811_466_093L))
        val summary = ReplacementData.describeReadback(ReplacementData.reassemble(readPackets(blob)))
        assertNotNull(summary)
        assertEquals(609, summary!!.bytes)
        assertEquals(ReplacementData.sha256Hex(blob), summary.sha256)
        assertEquals(71, summary.signatureBytes)
        assertTrue(summary.derSignatureOk)
        assertEquals("2027-05-28T01:01:33Z", summary.expirationUtc)
    }

    @Test
    fun readbackEmptyPacketsGivesNoSummary() {
        val r = ReplacementData.reassemble(emptyList())
        assertNull(ReplacementData.describeReadback(r))
        assertFalse(r.complete)
    }

    @Test
    fun parseReadPacketSplitsNumberFromData() {
        val p = ReplacementData.parseReadPacket(byteArrayOf(3, 0xAA.toByte(), 0xBB.toByte()))
        assertNotNull(p)
        assertEquals(3, p!!.number)
        assertArrayEquals(byteArrayOf(0xAA.toByte(), 0xBB.toByte()), p.data)
        assertNull(ReplacementData.parseReadPacket(ByteArray(0)))
        assertEquals(255, ReplacementData.parseReadPacket(byteArrayOf(255.toByte(), 0))!!.number)
    }

    // Finalisation ack: the pump pushes [responseCode | transferResult] on e5332027 after a write.
    // Only FF00 is accepted (adopted); FF01 is a flagged/refused write. The transport is a
    // notification because a GATT read of e5332027 is refused.
    @Test
    fun parseWriteAckFF00IsAdopted() {
        val ack = ReplacementData.parseWriteAck(byteArrayOf(0xFF.toByte(), 0x00))
        assertNotNull(ack)
        assertEquals(0xFF, ack!!.responseCode)
        assertEquals(0, ack.transferResult)
        assertTrue(ack.adopted)
        assertEquals("FF00", ack.hex)
    }

    @Test
    fun parseWriteAckNonFF00IsNotAdopted() {
        assertFalse(ReplacementData.parseWriteAck(byteArrayOf(0xFF.toByte(), 0x01))!!.adopted) // FF01
        assertEquals("FF01", ReplacementData.parseWriteAck(byteArrayOf(0xFF.toByte(), 0x01))!!.hex)
        assertFalse(ReplacementData.parseWriteAck(byteArrayOf(0x01, 0x00))!!.adopted)          // wrong code
        assertTrue(ReplacementData.parseWriteAck(byteArrayOf(0xFF.toByte()))!!.adopted)        // lone FF = FF00
        assertNull(ReplacementData.parseWriteAck(ByteArray(0)))
    }

    /** Write packets are `[n | data]`, n from 1, over the blob plus its CRC32 little-endian. */
    @Test
    fun writePacketsArePacketNumberedFromOne() {
        val blob = synthetic(609)
        val frames = ReplacementData.framedChunks(blob)
        // blob (609) + CRC32 (4) = 613 data bytes -> [n | 243] x2, [n | 127] = 244/244/128
        assertEquals(listOf(244, 244, 128), frames.map { it.size })
        assertEquals(listOf(1.toByte(), 2.toByte(), 3.toByte()), frames.map { it[0] })
        val reassembled = frames.map { it.copyOfRange(1, it.size) }.reduce { a, b -> a + b }
        assertArrayEquals(blob + ReplacementData.crc32Le(blob), reassembled)
        // The 4 trailing bytes are crc32(blob) little-endian.
        val crc = reassembled.copyOfRange(reassembled.size - 4, reassembled.size)
        assertArrayEquals(ReplacementData.crc32Le(blob), crc)
    }

    /** A record push's terminator must not be read as the write ack. */
    @Test
    fun writeWindowIgnoresPushTerminatorAndTakesTheRealAck() {
        val pushPacket = ByteArray(244) { 0x11 }  // [packetNum | data]
        val w = ReplacementData.classifyWriteWindow(
            listOf(pushPacket, pushPacket, pushPacket, byteArrayOf(0xFF.toByte(), 0x00), byteArrayOf(0xFF.toByte(), 0x01)),
        )
        assertEquals(3, w.pushPackets)
        assertEquals(ReplacementData.Note.Kind.PUSH_END, w.notes[3].kind)
        assertEquals(ReplacementData.Note.Kind.ACK, w.notes[4].kind)
        assertEquals("FF01", w.ack!!.hex)
        assertTrue(w.rejected)
        assertFalse(w.accepted)
    }

    /** A standalone FF00 with no push is the normal accepted write. */
    @Test
    fun writeWindowStandaloneFF00IsAccepted() {
        val w = ReplacementData.classifyWriteWindow(listOf(byteArrayOf(0xFF.toByte(), 0x00)))
        assertEquals(0, w.pushPackets)
        assertEquals("FF00", w.ack!!.hex)
        assertTrue(w.accepted)
        assertFalse(w.rejected)
    }

    /** A push alone (no standalone ack) leaves the verdict unconfirmed rather than accepted. */
    @Test
    fun writeWindowPushOnlyIsNotAnAck() {
        val w = ReplacementData.classifyWriteWindow(
            listOf(ByteArray(244) { 0x22 }, byteArrayOf(0xFF.toByte(), 0x00)),
        )
        assertEquals(1, w.pushPackets)
        assertNull(w.ack)
        assertFalse(w.accepted)
        assertFalse(w.rejected)
    }
}
