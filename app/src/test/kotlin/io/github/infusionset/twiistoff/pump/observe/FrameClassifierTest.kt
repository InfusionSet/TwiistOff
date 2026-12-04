package io.github.infusionset.twiistoff.pump.observe

import org.junit.Assert.assertEquals
import org.junit.Test

class FrameClassifierTest {

    private val tempBasal = InFlightRequest(seq = 1653, opcode = 0x8102, sentAtMs = 0)

    @Test
    fun `status pushes are pushes whatever is in flight`() {
        for (inFlight in listOf(null, tempBasal)) {
            assertEquals(FrameKind.PUMP_STATUS, FrameClassifier.classify(0x0200, 36, ByteArray(96), inFlight))
            assertEquals(FrameKind.LOOP_STATUS, FrameClassifier.classify(0x8705, 37, ByteArray(27), inFlight))
            assertEquals(FrameKind.CGM_STATUS, FrameClassifier.classify(0x8304, 38, ByteArray(102), inFlight))
        }
    }

    @Test
    fun `response rule is request or 0x80 with the request seq echoed`() {
        assertEquals(0x8182, FrameClassifier.expectedResponseOpcode(0x8102))
        assertEquals(0x0390, FrameClassifier.expectedResponseOpcode(0x0310))
        assertEquals(0x808F, FrameClassifier.expectedResponseOpcode(0x800F))
        assertEquals(FrameKind.RESPONSE, FrameClassifier.classify(0x8182, 1653, ByteArray(4), tempBasal))
    }

    @Test
    fun `right opcode wrong seq, or wrong opcode right seq, is a mismatch`() {
        assertEquals(FrameKind.RESPONSE_MISMATCH, FrameClassifier.classify(0x8182, 1652, ByteArray(4), tempBasal))
        assertEquals(FrameKind.RESPONSE_MISMATCH, FrameClassifier.classify(0x8184, 1653, ByteArray(4), tempBasal))
    }

    @Test
    fun `nack must name the request opcode AND echo the request seq`() {
        val nackFor8102 = byteArrayOf(0x81.toByte(), 0x02, 0xED.toByte(), 0x13)
        val nackForOther = byteArrayOf(0x84.toByte(), 0x00, 0xED.toByte(), 0x13)
        assertEquals(0x8102, FrameClassifier.nackRequestOpcode(nackFor8102))
        assertEquals(FrameKind.NACK, FrameClassifier.classify(0xFF80, 1653, nackFor8102, tempBasal))
        // A NACK for another command, or an old NACK for the same opcode, is not this command's reply.
        assertEquals(FrameKind.RESPONSE_MISMATCH, FrameClassifier.classify(0xFF80, 1653, nackForOther, tempBasal))
        assertEquals(FrameKind.RESPONSE_MISMATCH, FrameClassifier.classify(0xFF80, 9, nackFor8102, tempBasal))
        assertEquals(FrameKind.RESPONSE_MISMATCH, FrameClassifier.classify(0xFF80, 9, nackForOther, tempBasal))
    }

    @Test
    fun `seq is compared as the u32 that goes on the wire`() {
        val high = InFlightRequest(seq = 0x1_0000_0005L, opcode = 0x0502, sentAtMs = 0)
        assertEquals(FrameKind.RESPONSE, FrameClassifier.classify(0x0582, 5, ByteArray(4), high))
    }

    @Test
    fun `anything non-push with nothing in flight is unsolicited`() {
        assertEquals(FrameKind.UNSOLICITED, FrameClassifier.classify(0x8182, 1653, ByteArray(4), null))
        assertEquals(FrameKind.UNSOLICITED, FrameClassifier.classify(0xFF80, 1, ByteArray(26), null))
        assertEquals(FrameKind.UNSOLICITED, FrameClassifier.classify(0x1234, 1, ByteArray(0), null))
    }
}
