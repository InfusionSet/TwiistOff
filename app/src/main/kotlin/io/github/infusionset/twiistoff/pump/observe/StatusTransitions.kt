package io.github.infusionset.twiistoff.pump.observe

import io.github.infusionset.twiistoff.protocol.ProtocolStatus
import io.github.infusionset.twiistoff.protocol.PumpMessages

/**
 * The `pumpStatus` fields whose *changes* are pump events. On this pump, conditions such as an
 * alarm, an alert, a cassette removal or the start of a prime are reported by bits/values in the
 * ~2 s `pumpStatus` push (plus records in the pump log), not by separate unsolicited frames — no
 * pump-initiated frame other than the three status pushes has been observed. Diffing
 * consecutive pushes is therefore the primary event source. See docs/driver/state-model.md.
 */
data class StatusFields(
    /** u16 `PumpState` bit set, bytes 0-1. Reported as raw hex plus per-bit working names gained/lost. */
    val pumpState: Int?,
    val alarmBits: Int?,
    val alertBits: Int?,
    val noticeBits: Int?,
    val primingStatus: Int?,
    /** u32 `PumpStatusConfigurationState` bit set, bytes 86-89 (0x1FFF = fully configured). */
    val configurationState: Long?,
    val closedLoopEnabled: Boolean?,
    /** Whether bytes 42-43 report a basal rate > 0. */
    val basalDelivering: Boolean?,
    val tempBasalActive: Boolean?,
    /** True while the startup self-test is running (byte 15 in 1..99). */
    val selfTestRunning: Boolean?,
    /** `firstReportedAlarmInfoCode`, bytes 6-7 (the alarm display id's last four digits). */
    val alarmCode: Int? = null,
)

/** One detected change between two consecutive `pumpStatus` pushes. */
data class StatusTransition(val field: String, val description: String)

object StatusTransitions {

    /**
     * Changes from [prev] to [cur]. Returns an empty list for the first status of a session
     * (prev == null) — the first push is a baseline, not an event.
     */
    fun diff(prev: StatusFields?, cur: StatusFields): List<StatusTransition> {
        if (prev == null) return emptyList()
        val out = mutableListOf<StatusTransition>()

        if (prev.pumpState != cur.pumpState) {
            out += StatusTransition(
                "pumpState",
                "pumpState %s -> %s%s".format(
                    hex4(prev.pumpState), hex4(cur.pumpState), pumpStateBitDelta(prev.pumpState, cur.pumpState),
                ),
            )
        }
        bitDiff(out, "alarm", prev.alarmBits, cur.alarmBits) { PumpMessages.alarms(it, cur.alarmCode) }
        bitDiff(out, "alert", prev.alertBits, cur.alertBits) { PumpMessages.alerts(it) }
        bitDiff(out, "notice", prev.noticeBits, cur.noticeBits) { PumpMessages.notices(it) }

        if (prev.primingStatus != cur.primingStatus) {
            out += StatusTransition(
                "primingStatus",
                "priming %s -> %s".format(primingName(prev.primingStatus), primingName(cur.primingStatus)),
            )
        }
        if (prev.configurationState != cur.configurationState) {
            out += StatusTransition(
                "configurationState",
                "configurationState %s -> %s".format(hex8(prev.configurationState), hex8(cur.configurationState)),
            )
        }
        flag(out, "closedLoopEnabled", "closed loop", prev.closedLoopEnabled, cur.closedLoopEnabled, "ENABLED", "disabled")
        flag(out, "basalDelivering", "basal", prev.basalDelivering, cur.basalDelivering, "delivering", "stopped (rate 0)")
        flag(out, "tempBasalActive", "temp basal", prev.tempBasalActive, cur.tempBasalActive, "started", "ended")
        flag(out, "selfTestRunning", "self-test", prev.selfTestRunning, cur.selfTestRunning, "running", "not running")
        return out
    }

    private fun bitDiff(
        out: MutableList<StatusTransition>,
        kind: String,
        prev: Int?,
        cur: Int?,
        decode: (Int) -> List<PumpMessages.Active>,
    ) {
        if (prev == cur) return
        val p = prev ?: 0
        val c = cur ?: 0
        val raised = c and p.inv()
        val cleared = p and c.inv()
        fun text(bits: Int) = decode(bits).joinToString("; ") { "${it.label} (${it.caseName})" }
        if (raised != 0) out += StatusTransition("${kind}Bits", "$kind RAISED: " + text(raised))
        if (cleared != 0) out += StatusTransition("${kind}Bits", "$kind cleared: " + text(cleared))
        if (raised == 0 && cleared == 0) {
            // null <-> 0: the field appeared/disappeared without any bit set.
            out += StatusTransition("${kind}Bits", "$kind bits ${prev?.let { "0x%04X".format(it) }} -> ${cur?.let { "0x%04X".format(it) }}")
        }
    }

    private fun flag(
        out: MutableList<StatusTransition>, field: String, label: String,
        prev: Boolean?, cur: Boolean?, onText: String, offText: String,
    ) {
        if (prev == cur || cur == null) return
        out += StatusTransition(field, "$label " + if (cur) onText else offText)
    }

    private fun primingName(v: Int?): String =
        v?.let { ProtocolStatus.PRIMING_STATUS.getOrElse(it) { "status($it)" } } ?: "null"

    private fun hex4(v: Int?): String = v?.let { "0x%04X".format(it) } ?: "null"

    /** " (+therapy-ready, -cassette attached)": per-bit working names gained/lost; "" if either side is unknown. */
    private fun pumpStateBitDelta(prev: Int?, cur: Int?): String {
        if (prev == null || cur == null) return ""
        val gained = cur and prev.inv()
        val lost = prev and cur.inv()
        val parts = mutableListOf<String>()
        if (gained != 0) parts += ProtocolStatus.pumpStateBitNames(gained).map { "+$it" }
        if (lost != 0) parts += ProtocolStatus.pumpStateBitNames(lost).map { "-$it" }
        return if (parts.isEmpty()) "" else parts.joinToString(", ", prefix = " (", postfix = ")")
    }
    private fun hex8(v: Long?): String = v?.let { "0x%08X".format(it) } ?: "null"
}
