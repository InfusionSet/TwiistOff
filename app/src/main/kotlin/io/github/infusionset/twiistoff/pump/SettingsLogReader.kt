package io.github.infusionset.twiistoff.pump

/**
 * Reconstructs the pump's therapy settings from its own log records.
 *
 * The pump writes a "settings block" (pattern chunks + scalars) on every settings write, on boot and at
 * local midnight. Decoding it gives a REAL settings readback — verified in
 * docs/driver/index.md: the reconstructed 42-byte record matched the captured
 * `verifyTherapySettings` payload byte-for-byte.
 *
 * Record layouts (offsets into payloadData, little-endian):
 *  0x0089 basal chunk : u8 chunkIndex (0..3) then 12 x u16
 *  0x009E ISF chunk   : u16 chunkIndex then 12 x u16 then u16 pad
 *  0x009D carb chunk  : same as 0x009E
 *  0x00DC target-low  : same
 *  0x00DD target-high : same
 *  0x009B maxBasal UE2/u, 0x009C maxBolus UE2, 0x0025 loop config (5 x u16),
 *  0x0049 insulin model (u8), 0x00E0 lowInsulin (u16), 0x008E display range (2 x u16),
 *  0x00DF CGM alerts, 0x0050 basal pattern CRC
 */
object SettingsLogReader {

    data class Snapshot(
        val maxBasalUe2: Int?,
        val maxBolusUe2: Int?,
        val loopConfig: IntArray?,
        val insulinModel: Int?,
        val lowInsulinUe2: Int?,
        val displayRange: IntArray?,
        val basalCrc: Int?,
        val chunks: Map<Int, Int> = emptyMap(),
        val recordsScanned: Int = 0,
    ) {
        val complete: Boolean
            get() = maxBasalUe2 != null && maxBolusUe2 != null && loopConfig != null &&
                insulinModel != null && (chunks.values.sum()) >= 20

        fun summary(): String {
            val parts = mutableListOf<String>()
            maxBasalUe2?.let { parts.add("max basal %.2f U/h".format(it / 100.0)) }
            maxBolusUe2?.let { parts.add("max bolus %.2f U".format(it / 100.0)) }
            loopConfig?.let {
                if (it.size >= 5) parts.add(
                    "loop safety %.0f, pre-meal %.0f/%.0f, workout %.0f/%.0f mg/dL".format(
                        it[0] / 100.0, it[1] / 100.0, it[2] / 100.0, it[3] / 100.0, it[4] / 100.0,
                    ),
                )
            }
            insulinModel?.let { parts.add("insulin model $it") }
            lowInsulinUe2?.let { parts.add("low-insulin alert %.2f U".format(it / 100.0)) }
            displayRange?.let {
                if (it.size >= 2) parts.add("display %.0f-%.0f mg/dL".format(it[0] / 100.0, it[1] / 100.0))
            }
            basalCrc?.let { parts.add("basal CRC 0x%04X".format(it)) }
            return if (parts.isEmpty()) "no settings records decoded" else parts.joinToString("\n")
        }
    }

    private fun u16(d: ByteArray, i: Int): Int =
        if (i + 1 < d.size) (d[i].toInt() and 0xFF) or ((d[i + 1].toInt() and 0xFF) shl 8) else 0

    /**
     * Scan records newest-first and assemble the newest settings block.
     * Stops early once every pattern type has all four chunks and the scalars are present.
     */
    fun read(events: List<PumpLink.PumpEvent>): Snapshot {
        val chunks = HashMap<Int, MutableMap<Int, IntArray>>()
        fun chunk(type: Int, idx: Int, values: IntArray) {
            chunks.getOrPut(type) { HashMap() }.putIfAbsent(idx, values)
        }

        var maxBasal: Int? = null
        var maxBolus: Int? = null
        var loop: IntArray? = null
        var model: Int? = null
        var lowInsulin: Int? = null
        var display: IntArray? = null
        var basalCrc: Int? = null
        var scanned = 0

        for (e in events) {
            scanned++
            val d = e.data
            when (e.type) {
                0x0089 -> if (d.size >= 25) {
                    val idx = d[0].toInt() and 0xFF
                    if (idx in 0..3) chunk(e.type, idx, IntArray(12) { u16(d, 1 + it * 2) })
                }
                0x009E, 0x009D, 0x00DC, 0x00DD -> if (d.size >= 26) {
                    val idx = u16(d, 0)
                    if (idx in 0..3) chunk(e.type, idx, IntArray(12) { u16(d, 2 + it * 2) })
                }
                0x009B -> if (maxBasal == null && d.size >= 2) maxBasal = u16(d, 0)
                0x009C -> if (maxBolus == null && d.size >= 2) maxBolus = u16(d, 0)
                0x0025 -> if (loop == null && d.size >= 10) loop = IntArray(5) { u16(d, it * 2) }
                0x0049 -> if (model == null && d.isNotEmpty()) model = d[0].toInt() and 0xFF
                0x00E0 -> if (lowInsulin == null && d.size >= 2) lowInsulin = u16(d, 0)
                0x008E -> if (display == null && d.size >= 4) display = IntArray(2) { u16(d, it * 2) }
                0x0050 -> if (basalCrc == null && d.size >= 2) basalCrc = u16(d, 0)
            }
            val haveAllChunks = listOf(0x0089, 0x009E, 0x009D, 0x00DC, 0x00DD).all {
                (chunks[it]?.size ?: 0) >= 4
            }
            if (haveAllChunks && maxBasal != null && maxBolus != null && loop != null) break
        }

        return Snapshot(
            maxBasalUe2 = maxBasal,
            maxBolusUe2 = maxBolus,
            loopConfig = loop,
            insulinModel = model,
            lowInsulinUe2 = lowInsulin,
            displayRange = display,
            basalCrc = basalCrc,
            chunks = chunks.mapValues { it.value.size },
            recordsScanned = scanned,
        )
    }
}
