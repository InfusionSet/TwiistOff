package io.github.infusionset.twiistoff.protocol

import io.github.infusionset.twiistoff.protocol.RawCommand.PrefixMode
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the Simple vs Therapy prefix rules used by the Dev "Raw command" panel and documented for
 * `/pump/command` vs `/pump/command-token`.
 *
 * This is exactly the class of mistake that silently corrupts a command: `verifyTherapySettings`
 * (0x800F) sent through the token path is rejected by the pump, and a delivery command sent
 * without the therapy number is refused or misread.
 */
class RawCommandTest {

    @Test
    fun autoTreatsReadsAndKnownExceptionsAsSimple() {
        val simple = listOf(
            0x0310, // getPumpIdentification
            0x0400, // clearPumpAlert
            0x0502, // getLogRecord
            0x0700, // silenceAlarms
            0x0D00, // alarmReset
            0x800F, // verifyTherapySettings - Simple despite 0x80xx
            0x8305, // getCgmStatus
            0x830F, // getCgmInfo
            0x8701, // loopGetConfig
        )
        simple.forEach {
            assertEquals("0x%04X must be Simple".format(it), PrefixMode.SIMPLE, RawCommand.effectiveMode(it))
        }
        assertTrue(RawCommand.SIMPLE_EXCEPTIONS.containsAll(setOf(0x800F, 0x8305, 0x830F, 0x8701)))
    }

    @Test
    fun autoTreatsSettingsWritesAndDeliveryAsTherapy() {
        val therapy = listOf(
            0x8000, 0x8003, 0x8009, 0x800A, 0x800B /* setTime */, 0x8019, 0x801B, 0x801D,
            0x8100 /* startBasal */, 0x8103 /* stopBasal */, 0x8104,
            0x8200 /* stopNormalBolus */, 0x820A /* startCannulaFill */,
            0x8400 /* bolus calculator/delivery */,
            0x8700 /* loopSetConfig */, 0x8804, 0x8900,
        )
        therapy.forEach {
            assertEquals("0x%04X must be Therapy".format(it), PrefixMode.THERAPY, RawCommand.effectiveMode(it))
        }
    }

    @Test
    fun explicitModeOverridesAuto() {
        assertEquals(PrefixMode.SIMPLE, RawCommand.effectiveMode(0x8100, PrefixMode.SIMPLE))
        assertEquals(PrefixMode.THERAPY, RawCommand.effectiveMode(0x0310, PrefixMode.THERAPY))
        // Auto never leaks through as the effective mode.
        assertEquals(PrefixMode.SIMPLE, RawCommand.effectiveMode(0x0310, PrefixMode.AUTO))
    }

    @Test
    fun therapyAssemblyPrefixesLittleEndianTherapyNumber() {
        val assembly = RawCommand.assemble(
            opcode = 0x800B,
            payload = byteArrayOf(0x00, 0x3A, 0x93.toByte(), 0x23),
            mode = PrefixMode.AUTO,
            therapyToken = 0x6A7A,
        )
        assertEquals(PrefixMode.THERAPY, assembly.effective)
        assertEquals(0x6A7A, assembly.token)
        assertArrayEquals(
            byteArrayOf(0x7A, 0x6A, 0x00, 0x3A, 0x93.toByte(), 0x23),
            assembly.payload,
        )
    }

    @Test
    fun simpleAssemblyLeavesThePayloadUntouched() {
        val payload = byteArrayOf(0x00, 0x00, 0x01, 0x00)
        val assembly = RawCommand.assemble(0x0502, payload, PrefixMode.AUTO, therapyToken = 0x1234)
        assertEquals(PrefixMode.SIMPLE, assembly.effective)
        assertNull(assembly.token)
        assertArrayEquals(payload, assembly.payload)
    }

    @Test
    fun explicitTherapyOnASimpleOpcodeStillPrefixes() {
        // The operator asked for it; the tool must not silently "correct" the mode.
        val assembly = RawCommand.assemble(0x800F, byteArrayOf(0x01), PrefixMode.THERAPY, 0xBEEF)
        assertEquals(PrefixMode.THERAPY, assembly.effective)
        assertEquals(0xBEEF, assembly.token)
        assertEquals(3, assembly.payload.size)
    }

    @Test
    fun parseAcceptsOnlyTheDocumentedWireValues() {
        assertEquals(PrefixMode.AUTO, PrefixMode.parse("auto"))
        assertEquals(PrefixMode.SIMPLE, PrefixMode.parse(" Simple "))
        assertEquals(PrefixMode.THERAPY, PrefixMode.parse("THERAPY"))
        assertNull(PrefixMode.parse("token"))
        assertNull(PrefixMode.parse(null))
        assertNull(PrefixMode.parse(""))
    }

    @Test
    fun deliveryRangeCoversDeliveryPrimingAndStops() {
        listOf(
            0x8100, 0x8101, 0x8103, 0x8104, // basal start/temp/stop
            0x8200, 0x8201, 0x820A, // bolus stop/start and cannula fill
            0x8400, 0x8401, 0x8402, 0x8403, // bolus calculators (0x8400 delivers)
            0x8900, 0x8901, // prime start/stop
        ).forEach { assertTrue("0x%04X must be flagged delivery-range".format(it), RawCommand.isDeliveryRange(it)) }
    }

    @Test
    fun settingsAndReadsAreNotDeliveryRange() {
        listOf(0x0310, 0x0502, 0x800B, 0x800F, 0x8019, 0x801B, 0x801D, 0x8700, 0x8701, 0x8804, 0x8805)
            .forEach { assertFalse("0x%04X must not be delivery-range".format(it), RawCommand.isDeliveryRange(it)) }
    }

    @Test
    fun deliveryWarningOnlyForDeliveryRange() {
        assertNotNull(RawCommand.deliveryWarning(0x8400))
        assertNull(RawCommand.deliveryWarning(0x800F))
        assertNull(RawCommand.deliveryWarning(0x800B))
    }

    @Test
    fun describeNamesKnownOpcodes() {
        assertEquals("0x800B setTime", RawCommand.describe(0x800B))
        assertEquals("0x0310 getPumpIdentification", RawCommand.describe(0x0310))
        assertTrue(RawCommand.describe(0x7FFF).startsWith("0x7FFF"))
    }
}
