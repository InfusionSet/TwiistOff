package com.infusionset.twiistoff.pump

/**
 * What this app knows about the pump's copy of each setting, next to the app's own record.
 *
 * [confirmed] holds, per setting, the wire value the pump last confirmed it holds: a write the pump
 * accepted, or a `verifyTherapySettings` (0x800F) answer `01` for a record that carries the whole
 * setting ([PumpSettings.Setting.provenByVerify]). [unwritten] is what the Settings page marks "not
 * written yet": a setting whose stored value differs from the confirmed one, or, when nothing is
 * confirmed for it, a setting the app changed (or imported) and has not written since.
 *
 * So an import of the values the pump already holds marks nothing, and a verify `01` clears the
 * settings it proves. Settings the verify record does not carry whole (the pump-idle alert, the
 * cassette reminder, the CGM sleep schedule, the closed-loop switch, the CGM info, the audio level and
 * the CGM signal-loss minutes), and the two the pump does not compare (the low-insulin and walk-away
 * alerts), are cleared only by writing them.
 *
 * Pure Kotlin (no Android imports) so the rules are unit-tested; [SettingsStore] persists it.
 */
data class SettingsLedger(
    val unwritten: Set<PumpSettings.Setting> = emptySet(),
    /** Setting → the wire value (uppercase hex) the pump last confirmed. */
    val confirmed: Map<PumpSettings.Setting, String> = emptyMap(),
) {

    /** True when the pump is known to hold [setting]'s value in [s], false when known to differ, null when unknown. */
    fun pumpHolds(s: PumpSettings, setting: PumpSettings.Setting): Boolean? =
        confirmed[setting]?.let { it == hex(s.encode(setting)) }

    /**
     * The app record changed from [prev] to [next] (an edit or a preset). A setting whose confirmed value
     * is known is unwritten exactly when [next] differs from it; any other setting that changed is
     * unwritten until written.
     */
    fun replaced(prev: PumpSettings, next: PumpSettings): SettingsLedger =
        reconcile(next, unwritten + SettingsStore.changedSettings(prev, next))

    /**
     * [next] was imported (from another phone or an earlier export). A setting whose value equals the
     * one the pump last confirmed is not marked; every other setting is unwritten until it is written
     * or a verify `01` proves the pump holds it.
     */
    fun imported(next: PumpSettings): SettingsLedger = reconcile(next, PumpSettings.Setting.entries.toSet())

    /** The pump accepted [valueHex] for [setting]; [current] is the app record now. */
    fun written(current: PumpSettings, setting: PumpSettings.Setting, valueHex: String): SettingsLedger {
        val next = copy(confirmed = confirmed + (setting to valueHex.uppercase()))
        val held = next.pumpHolds(current, setting) == true
        return next.copy(unwritten = if (held) unwritten - setting else unwritten + setting)
    }

    /**
     * The pump answered verify for the record built from [sent]; [current] is the app record now (it may
     * have changed while the verify was in flight).
     *
     * `01`: the pump holds every value in that record, so each setting the record carries whole is
     * confirmed at [sent]'s value, and cleared when [current] still has it.
     *
     * `00`: some compared value differs, and verify does not say which. When the app believed the pump
     * held every compared value, that belief was wrong (a battery reset, another phone): those
     * confirmations are dropped, so a later import does not trust them. The flags are left alone.
     */
    fun verified(current: PumpSettings, sent: PumpSettings, match: Boolean): SettingsLedger {
        if (!match) {
            val compared = PumpSettings.Setting.entries.filter { it.comparedByVerify }
            val believedHeld = compared.all { pumpHolds(sent, it) == true }
            return if (believedHeld) copy(confirmed = confirmed - compared.toSet()) else this
        }
        val proven = PumpSettings.Setting.entries.filter { it.provenByVerify }
        var next = copy(confirmed = confirmed + proven.associateWith { hex(sent.encode(it)) })
        val cleared = proven.filter { next.pumpHolds(current, it) == true }.toSet()
        next = next.copy(unwritten = next.unwritten - cleared)
        return next
    }

    private fun reconcile(next: PumpSettings, fallback: Set<PumpSettings.Setting>): SettingsLedger =
        copy(unwritten = PumpSettings.Setting.entries.filter { pumpHolds(next, it)?.not() ?: (it in fallback) }.toSet())

    /** Persisted form of [confirmed]: `NAME=HEX;NAME=HEX`. */
    fun confirmedText(): String = confirmed.entries.sortedBy { it.key.ordinal }.joinToString(";") { "${it.key.name}=${it.value}" }

    companion object {
        fun hex(b: ByteArray): String = b.joinToString("") { "%02X".format(it) }

        /** Reads [confirmedText]; unknown names and malformed entries are dropped. */
        fun parseConfirmed(text: String?): Map<PumpSettings.Setting, String> =
            text.orEmpty().split(";").mapNotNull { part ->
                val (name, value) = part.split("=", limit = 2).takeIf { it.size == 2 } ?: return@mapNotNull null
                val setting = PumpSettings.Setting.entries.firstOrNull { it.name == name } ?: return@mapNotNull null
                if (!HEX_RE.matches(value) || value.length != setting.valueLength * 2) return@mapNotNull null
                setting to value.uppercase()
            }.toMap()

        private val HEX_RE = Regex("[0-9A-Fa-f]*")
    }
}

/**
 * Whether a settings batch sends the delivery-limits write (`setDeliveryLimits` 0x800A).
 *
 * The pump refuses 0x800A with NACK `0x13ED` while basal runs, even with an unchanged value, and accepts
 * it once basal is stopped. So on a delivering pump the write is never sent: an unchanged value is
 * skipped, a changed one waits for the "Change delivery limits" wizard (stop basal, write, verify,
 * start basal), and an unknown one is settled by the verify after the other writes.
 */
enum class LimitsWrite {
    /** Basal is not running: send it like any other write. */
    SEND,

    /** Basal runs and the pump is known to hold this value: not rewritten. */
    SKIP_UNCHANGED,

    /** Basal runs and the value differs from the pump's: refuse the batch, offer the wizard. */
    NEEDS_BASAL_STOPPED,

    /** Basal runs and the pump's value is unknown: write the rest, then the verify decides. */
    SETTLE_BY_VERIFY,
    ;

    companion object {
        fun decide(basalRunning: Boolean, pumpHolds: Boolean?): LimitsWrite = when {
            !basalRunning -> SEND
            pumpHolds == true -> SKIP_UNCHANGED
            pumpHolds == false -> NEEDS_BASAL_STOPPED
            else -> SETTLE_BY_VERIFY
        }
    }
}
