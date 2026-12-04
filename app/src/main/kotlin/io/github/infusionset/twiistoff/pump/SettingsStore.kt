package io.github.infusionset.twiistoff.pump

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
 * [unwritten] lists the settings changed in the app since they were last written to the pump (an
 * import, a preset, or an edit whose write failed); the Settings page offers to write them.
 */
class SettingsStore(context: Context) {

    private val prefs = context.getSharedPreferences("pump_settings", Context.MODE_PRIVATE)

    private val _state = MutableStateFlow(load())
    val state: StateFlow<PumpSettings> = _state.asStateFlow()

    private val _unwritten = MutableStateFlow(loadUnwritten())
    val unwritten: StateFlow<Set<PumpSettings.Setting>> = _unwritten.asStateFlow()

    fun current(): PumpSettings = _state.value

    /** True once this app has saved a record (so a max bolus shown is the app's own, not a default). */
    fun everSaved(): Boolean = prefs.contains(KEY_RECORD) || prefs.contains("maxBolusUe2")

    /** Kept for the Deliver page: whether the max bolus came from a saved record. */
    fun maxBolusConfigured(): Boolean = everSaved()

    /**
     * Replace the record. Settings whose encoded value changed are added to [unwritten] unless
     * [writtenToPump] says the caller has just written them.
     */
    @Synchronized
    fun replace(next: PumpSettings, writtenToPump: Set<PumpSettings.Setting> = emptySet()): Set<PumpSettings.Setting> {
        val changed = changedSettings(_state.value, next)
        _state.value = next
        prefs.edit().putString(KEY_RECORD, next.toJson()).apply()
        setUnwritten((_unwritten.value + changed) - writtenToPump)
        return changed
    }

    /** The pump accepted [setting]'s current value. */
    @Synchronized
    fun markWritten(setting: PumpSettings.Setting) = setUnwritten(_unwritten.value - setting)

    /** The pump accepted every setting (a complete configure). */
    @Synchronized
    fun markAllWritten() = setUnwritten(emptySet())

    fun exportJson(): String = current().toJson()

    /** Import an export; every setting becomes "not written yet" until it is written to the pump. */
    fun importJson(text: String): Result<PumpSettings> =
        PumpSettings.fromJson(text, current()).onSuccess { imported ->
            replace(imported)
            setUnwritten(PumpSettings.Setting.entries.toSet())
        }

    private fun setUnwritten(set: Set<PumpSettings.Setting>) {
        _unwritten.value = set
        prefs.edit().putString(KEY_UNWRITTEN, set.joinToString(",") { it.name }).apply()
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

        /** Settings whose wire value differs between two records. */
        fun changedSettings(a: PumpSettings, b: PumpSettings): Set<PumpSettings.Setting> =
            PumpSettings.Setting.entries.filter { !a.encode(it).contentEquals(b.encode(it)) }.toSet()
    }
}
