package com.infusionset.twiistoff.pump

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The app's persisted therapy settings: the one copy of what the pump should hold.
 *
 * The pump cannot read its settings back, so this record is the only copy. It is what "Configure
 * pump" writes, what each setting editor writes, and what `verifyTherapySettings` (0x800F) is compared
 * against. Values are never reset when the app restarts or the pump reconnects; [PumpSettings.DEFAULTS]
 * apply only to a value that was never set. Move the record between phones with [exportJson] /
 * [importJson].
 *
 * [unwritten] lists the settings whose stored value the pump is not known to hold (an import, a preset,
 * or an edit whose write failed); the Settings page offers to write them. What the pump last confirmed
 * per setting (accepted writes, verify `01`) is kept with it, in a [SettingsLedger].
 */
class SettingsStore(context: Context) {

    private val prefs = context.getSharedPreferences("pump_settings", Context.MODE_PRIVATE)

    private val _state = MutableStateFlow(load())
    val state: StateFlow<PumpSettings> = _state.asStateFlow()

    private var ledger = SettingsLedger(loadUnwritten(), SettingsLedger.parseConfirmed(prefs.getString(KEY_CONFIRMED, null)))

    private val _unwritten = MutableStateFlow(ledger.unwritten)
    val unwritten: StateFlow<Set<PumpSettings.Setting>> = _unwritten.asStateFlow()

    fun current(): PumpSettings = _state.value

    /** True when the pump is known to hold [setting]'s stored value, false when known to differ, null when unknown. */
    @Synchronized
    fun pumpHolds(setting: PumpSettings.Setting): Boolean? = ledger.pumpHolds(current(), setting)

    /** True once this app has saved a record (so a max bolus shown is the app's own, not a default). */
    fun everSaved(): Boolean = prefs.contains(KEY_RECORD) || prefs.contains("maxBolusUe2")

    /** Kept for the Deliver page: whether the max bolus came from a saved record. */
    fun maxBolusConfigured(): Boolean = everSaved()

    /**
     * Replace the record (an edit or a preset). Returns the settings whose encoded value changed; see
     * [SettingsLedger.replaced] for which become unwritten.
     */
    @Synchronized
    fun replace(next: PumpSettings): Set<PumpSettings.Setting> {
        val prev = _state.value
        val changed = changedSettings(prev, next)
        save(next)
        setLedger(ledger.replaced(prev, next))
        return changed
    }

    /** The pump accepted [valueHex] for [setting]. */
    @Synchronized
    fun markWritten(setting: PumpSettings.Setting, valueHex: String) = setLedger(ledger.written(current(), setting, valueHex))

    /** The pump answered verify (`01` = [match]) for the record built from [sent]. */
    @Synchronized
    fun markVerified(sent: PumpSettings, match: Boolean) = setLedger(ledger.verified(current(), sent, match))

    fun exportJson(): String = current().toJson()

    /**
     * Import an export. A setting equal to the value the pump last confirmed stays written; every other
     * one is "not written yet" until it is written, or a verify `01` proves the pump holds it.
     */
    @Synchronized
    fun importJson(text: String): Result<PumpSettings> =
        PumpSettings.fromJson(text, current()).onSuccess { imported ->
            save(imported)
            setLedger(ledger.imported(imported))
        }

    private fun save(next: PumpSettings) {
        _state.value = next
        prefs.edit().putString(KEY_RECORD, next.toJson()).apply()
    }

    private fun setLedger(next: SettingsLedger) {
        ledger = next
        _unwritten.value = next.unwritten
        prefs.edit()
            .putString(KEY_UNWRITTEN, next.unwritten.joinToString(",") { it.name })
            .putString(KEY_CONFIRMED, next.confirmedText())
            .apply()
    }

    private fun loadUnwritten(): Set<PumpSettings.Setting> =
        prefs.getString(KEY_UNWRITTEN, null).orEmpty().split(",")
            .mapNotNull { name -> PumpSettings.Setting.entries.firstOrNull { it.name == name } }
            .toSet()

    private fun load(): PumpSettings {
        prefs.getString(KEY_RECORD, null)?.let { json ->
            PumpSettings.fromJson(json).getOrNull()?.let { return it }
        }
        return legacy()
    }

    /**
     * Records saved by earlier app versions kept a few scalars and patterns under separate keys. Read
     * them (only the keys that exist), keeping [PumpSettings.DEFAULTS] for everything else.
     */
    private fun legacy(): PumpSettings {
        val d = PumpSettings.DEFAULTS
        fun int(k: String, def: Int) = if (prefs.contains(k)) prefs.getInt(k, def) else def
        fun pattern(k: String, def: List<Int>): List<Int> {
            val raw = prefs.getString("p_$k", null) ?: return def
            val parts = raw.split(",").mapNotNull { it.trim().toIntOrNull()?.and(0xFFFF) }
            return if (parts.size == PumpSettings.SLOTS) parts else def
        }
        val s = d.copy(
            maxBasalUe2 = int("maxBasalUe2", d.maxBasalUe2),
            maxBolusUe2 = int("maxBolusUe2", d.maxBolusUe2),
            safetyLimitE2 = int("safetyLimitE2", d.safetyLimitE2),
            preMealLowE2 = int("preMealLowE2", d.preMealLowE2),
            preMealHighE2 = int("preMealHighE2", d.preMealHighE2),
            workoutLowE2 = int("workoutLowE2", d.workoutLowE2),
            workoutHighE2 = int("workoutHighE2", d.workoutHighE2),
            insulinModel = int("insulinModel", d.insulinModel),
            basal = pattern("basal", d.basal),
            isf = pattern("isf", d.isf),
            carbRatio = pattern("carbs", d.carbRatio),
            targetLow = pattern("targetSleep", d.targetLow),
            targetHigh = pattern("targetActive", d.targetHigh),
        )
        return if (s.problems().isEmpty()) s else d
    }

    companion object {
        private const val KEY_RECORD = "record_v1"
        private const val KEY_UNWRITTEN = "unwritten_v1"
        private const val KEY_CONFIRMED = "confirmed_v1"

        /** Settings whose wire value differs between two records. */
        fun changedSettings(a: PumpSettings, b: PumpSettings): Set<PumpSettings.Setting> =
            PumpSettings.Setting.entries.filter { !a.encode(it).contentEquals(b.encode(it)) }.toSet()
    }
}
