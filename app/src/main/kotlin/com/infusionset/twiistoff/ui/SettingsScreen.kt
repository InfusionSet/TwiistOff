package com.infusionset.twiistoff.ui

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.infusionset.twiistoff.MainViewModel
import com.infusionset.twiistoff.protocol.SetTimePayload
import com.infusionset.twiistoff.pump.PumpConditions
import com.infusionset.twiistoff.pump.PumpSettings
import com.infusionset.twiistoff.pump.PumpSettings.Setting
import com.infusionset.twiistoff.pump.RecoveryWizards
import com.infusionset.twiistoff.ui.components.SectionCard
import com.infusionset.twiistoff.ui.nav.Routes
import com.infusionset.twiistoff.ui.pages.ConfigureReport

/**
 * Therapy settings: an editor for every setting TwiistOff writes to the pump (all 20; two are fixed).
 *
 * The values are this app's stored record, the only copy (the pump cannot read its settings back). Saving
 * an edit stores it and writes that setting to the pump, then re-verifies (`verifyTherapySettings`). A
 * setting that could not be written stays marked "not written yet" until it is. "Rewrite all" is Configure:
 * all 20 writes. Export and import move the record to another phone.
 *
 * Every write goes through [com.infusionset.twiistoff.pump.SetupRunner], the same path as the REST routes.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    vm: MainViewModel,
    onEditPattern: (PumpSettings.Pattern) -> Unit = {},
    onNavigate: (String) -> Unit = {},
) {
    val s by vm.pumpSettings.collectAsState()
    val unwritten by vm.unwrittenSettings.collectAsState()
    val progress by vm.setupProgress.collectAsState()
    val pump by vm.pumpState.collectAsState()
    val result by vm.pumpResult.collectAsState()
    val loopConfig by vm.loopConfig.collectAsState()
    val timeSync by vm.timeSync.collectAsState()
    val ctx = LocalContext.current

    var pasteImport by remember { mutableStateOf(false) }
    var loopWarning by remember { mutableStateOf(false) }
    var presetAsk by remember { mutableStateOf<Pair<String, PumpSettings>?>(null) }

    val saveLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) {
            runCatching { ctx.contentResolver.openOutputStream(uri)?.use { it.write(vm.exportSettingsJson().toByteArray()) } }
        }
    }
    val openLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            runCatching { ctx.contentResolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) } }
                .getOrNull()?.let { vm.importSettingsJson(it) }
        }
    }

    fun save(next: PumpSettings) = vm.applySettings(next)

    // The pump refuses new delivery limits while basal runs: those go through the Change delivery limits wizard.
    val basalRunning = PumpConditions.basalRunning(pump)
    val limitsNeedWizard = basalRunning && Setting.DELIVERY_LIMITS in unwritten && vm.limitsHeld() == false
    fun openLimitsWizard() {
        vm.beginRecovery(RecoveryWizards.Kind.CHANGE_LIMITS)
        onNavigate(Routes.recovery(RecoveryWizards.Kind.CHANGE_LIMITS.name))
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Therapy settings", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
        Text(
            "This app holds the only copy of the pump's settings: the pump cannot read them back. Saving a value " +
                "stores it here, writes that setting to the pump, and re-verifies.",
            style = MaterialTheme.typography.bodySmall,
        )

        SectionCard(title = "Pump vs app") {
            Text(
                when (progress.lastVerifyMatch) {
                    true -> "verify 01: the pump holds this app's settings."
                    false -> "verify 00: the pump's settings differ from this app's. Rewrite them, or import the export from the phone that set this pump up."
                    null -> "Not verified this session."
                },
                fontWeight = FontWeight.Medium,
            )
            pump.configurationState?.let { Text("configurationState 0x%04X".format(it), style = MaterialTheme.typography.bodySmall) }
            if (unwritten.isNotEmpty()) {
                Text(
                    "Not written to the pump yet: " + unwritten.sortedBy { it.ordinal }.joinToString { it.title },
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                )
                val (provable, writeOnly) = unwritten.sortedBy { it.ordinal }.partition { it.provenByVerify }
                Hint(
                    when {
                        writeOnly.isEmpty() -> "A verify that answers 01 proves the pump holds all of these and clears the mark."
                        provable.isEmpty() -> "Verify cannot check these: write them (the pump takes them while basal runs)."
                        else -> "A verify 01 clears ${provable.size} of these. Verify cannot check " +
                            writeOnly.joinToString { it.title } + ": write them (the pump takes them while basal runs)."
                    },
                )
            }
            if (limitsNeedWizard) {
                Text(
                    "The delivery limits changed, and the pump takes new limits only with basal stopped.",
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Button(onClick = { vm.verifySettings() }, enabled = pump.armed) { Text("Verify") }
                if (limitsNeedWizard) {
                    Button(onClick = { openLimitsWizard() }) { Text("Change delivery limits") }
                } else if (unwritten.isNotEmpty()) {
                    Button(onClick = { vm.writeUnwrittenSettings() }, enabled = pump.armed) { Text("Write ${unwritten.size} unwritten") }
                }
                OutlinedButton(onClick = { vm.configurePump() }, enabled = pump.armed) { Text("Rewrite all settings to the pump") }
            }
            if (basalRunning) {
                Hint("Basal is running: an unchanged delivery-limits setting is not rewritten (the pump refuses that write while basal runs).")
            }
            ConfigureReport(progress.configureReport)
        }

        SectionCard(title = "Move settings between phones") {
            Text(
                "Export on the old phone, import on the new one. Importing changes only this app; write or verify afterwards. " +
                    "Each export is also kept in the app's data folder (exports/).",
                style = MaterialTheme.typography.bodySmall,
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedButton(onClick = { vm.saveSettingsExport(); saveLauncher.launch("twiistoff-settings.json") }) { Text("Export to file") }
                OutlinedButton(onClick = {
                    vm.saveSettingsExport()
                    val send = Intent(Intent.ACTION_SEND).setType("application/json").putExtra(Intent.EXTRA_TEXT, vm.exportSettingsJson())
                    ctx.startActivity(Intent.createChooser(send, "Share TwiistOff settings"))
                }) { Text("Share") }
                OutlinedButton(onClick = { openLauncher.launch(arrayOf("application/json", "text/plain", "*/*")) }) { Text("Import file") }
                OutlinedButton(onClick = { pasteImport = true }) { Text("Paste") }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                TextButton(onClick = { presetAsk = "the bench defaults" to PumpSettings.DEFAULTS }) { Text("Load bench defaults") }
                TextButton(onClick = { presetAsk = "the bench replay values" to PumpSettings.BENCH_REPLAY }) { Text("Load bench replay values") }
            }
        }

        SettingCard(Setting.DELIVERY_LIMITS, s, unwritten) {
            NumberRow("Max basal", "%.2f".format(s.maxBasalUe2 / 100.0), "U/h") { t -> ue2(t)?.let { save(s.copy(maxBasalUe2 = it)) } }
            NumberRow("Max bolus", "%.2f".format(s.maxBolusUe2 / 100.0), "U") { t -> ue2(t)?.let { save(s.copy(maxBolusUe2 = it)) } }
            Hint(
                "The pump takes new delivery limits only with basal stopped. While basal runs, saving here keeps the new " +
                    "limits in the app; Change delivery limits then suspends delivery, writes them, verifies and starts basal.",
            )
            OutlinedButton(onClick = { openLimitsWizard() }) { Text("Change delivery limits") }
        }

        SectionCard(title = "Patterns (48 half-hour slots from midnight)") {
            PumpSettings.Pattern.entries.forEach { p ->
                val marked = p.setting in unwritten
                OutlinedButton(onClick = { onEditPattern(p) }, modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.fillMaxWidth()) {
                        Text(p.title + if (marked) "  (not written)" else "", style = MaterialTheme.typography.titleSmall)
                        Text(
                            PumpSettings.Pattern.entries.first { it == p }.let { patternSummary(s, it) },
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        }

        SettingCard(Setting.LOW_INSULIN, s, unwritten) {
            Choices(PumpSettings.LOW_INSULIN_CHOICES_UE2.map { (if (it == 0) "off" else "${it / 100} U") to it }, s.lowInsulinUe2) { save(s.copy(lowInsulinUe2 = it)) }
            NumberRow("Threshold", "%.0f".format(s.lowInsulinUe2 / 100.0), "U (0 = off, max 100)") { t -> ue2(t)?.let { save(s.copy(lowInsulinUe2 = it)) } }
            Hint("A pump alert when the reservoir drops to this level. The pump refuses more than 100 U.")
        }
        SettingCard(Setting.IDLE_ALERT, s, unwritten) {
            Choices(PumpSettings.IDLE_ALERT_CHOICES.map { "$it min" to it }, s.idleAlertMinutes) { save(s.copy(idleAlertMinutes = it)) }
            Hint("Alert when the pump has not delivered for this long. Values the pump has accepted; \"off\" has no known encoding yet.")
        }
        SettingCard(Setting.WALKAWAY, s, unwritten) {
            Choices(PumpSettings.WALKAWAY_CHOICES.map { (if (it == 0) "off" else "$it min") to it }, s.walkawayMinutes) { save(s.copy(walkawayMinutes = it)) }
            Hint("Alert when the phone has been out of range this long.")
        }
        SettingCard(Setting.ONE_BUTTON_BOLUS, s, unwritten) {
            Toggle("Bolus from the pump's own button", s.oneButtonBolus) { save(s.copy(oneButtonBolus = it)) }
        }
        SettingCard(Setting.AUDIO, s, unwritten) {
            Toggle("Quiet mode", s.quietMode) { save(s.copy(quietMode = it)) }
            Choices(listOf("low" to 1, "medium" to 2, "high" to 3), s.audioLevel) { save(s.copy(audioLevel = it)) }
        }
        SettingCard(Setting.CASSETTE_REMINDER, s, unwritten) {
            Toggle("Remind me to prepare a cassette change", s.cassetteReminderEnabled) { save(s.copy(cassetteReminderEnabled = it)) }
            NumberRow("After", s.cassetteReminderHours.toString(), "h (48-72)") { t -> t.toIntOrNull()?.let { save(s.copy(cassetteReminderHours = it)) } }
        }
        SettingCard(Setting.INSULIN_MODEL, s, unwritten) {
            Choices(listOf("Humalog/Novolog adult" to 1, "Humalog/Novolog child" to 0), s.insulinModel) { save(s.copy(insulinModel = it)) }
        }
        SettingCard(Setting.LOOP_CONFIG, s, unwritten) {
            NumberRow("Safety limit", mg(s.safetyLimitE2), "mg/dL") { t -> e2(t)?.let { save(s.copy(safetyLimitE2 = it)) } }
            NumberRow("Pre-meal low", mg(s.preMealLowE2), "mg/dL") { t -> e2(t)?.let { save(s.copy(preMealLowE2 = it)) } }
            NumberRow("Pre-meal high", mg(s.preMealHighE2), "mg/dL") { t -> e2(t)?.let { save(s.copy(preMealHighE2 = it)) } }
            NumberRow("Workout low", mg(s.workoutLowE2), "mg/dL") { t -> e2(t)?.let { save(s.copy(workoutLowE2 = it)) } }
            NumberRow("Workout high", mg(s.workoutHighE2), "mg/dL") { t -> e2(t)?.let { save(s.copy(workoutHighE2 = it)) } }
            OutlinedButton(onClick = { vm.readLoopConfig() }, enabled = pump.armed) { Text("Read loop config from the pump") }
            loopConfig?.let { Hint(it) }
        }
        SettingCard(Setting.CLOSED_LOOP, s, unwritten, container = MaterialTheme.colorScheme.errorContainer) {
            Text(
                "With the loop ON the pump doses by itself, even with no CGM attached, and can set a high basal rate " +
                    "from calculator BG and carbs alone. Keep it OFF. Pump reports: " +
                    when (pump.closedLoopEnabled) { true -> "ON"; false -> "off"; null -> "not reported" },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onErrorContainer,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { save(s.copy(closedLoop = false)) }) { Text("Loop OFF") }
                OutlinedButton(onClick = { loopWarning = true }) { Text("Turn loop on…") }
            }
        }
        SettingCard(Setting.CGM_SIGNAL_LOSS, s, unwritten) {
            Toggle("Alert on CGM signal loss", s.cgmSignalLossEnabled) { save(s.copy(cgmSignalLossEnabled = it)) }
            NumberRow("After", s.cgmSignalLossMinutes.toString(), "min") { t -> t.toIntOrNull()?.let { save(s.copy(cgmSignalLossMinutes = it)) } }
            Hint("Off unless a CGM is paired to the pump. CGM ranges are not confirmed on the pump; a refused value is reported.")
        }
        SettingCard(Setting.CGM_LOW_ALERT, s, unwritten) {
            Toggle("Enabled", s.cgmLowAlertEnabled) { save(s.copy(cgmLowAlertEnabled = it)) }
            NumberRow("Below", mg(s.cgmLowAlertE2), "mg/dL") { t -> e2(t)?.let { save(s.copy(cgmLowAlertE2 = it)) } }
        }
        SettingCard(Setting.CGM_HIGH_ALERT, s, unwritten) {
            Toggle("Enabled", s.cgmHighAlertEnabled) { save(s.copy(cgmHighAlertEnabled = it)) }
            NumberRow("Above", mg(s.cgmHighAlertE2), "mg/dL") { t -> e2(t)?.let { save(s.copy(cgmHighAlertE2 = it)) } }
        }
        SettingCard(Setting.DISPLAY_RANGE, s, unwritten) {
            NumberRow("Low", mg(s.displayLowE2), "mg/dL") { t -> e2(t)?.let { save(s.copy(displayLowE2 = it)) } }
            NumberRow("High", mg(s.displayHighE2), "mg/dL") { t -> e2(t)?.let { save(s.copy(displayHighE2 = it)) } }
        }
        SectionCard(title = "Fixed (written by Configure, not editable)") {
            Hint("${Setting.CGM_SLEEP.title}: ${s.describe(Setting.CGM_SLEEP)}")
            Hint("${Setting.CGM_INFO.title}: ${s.describe(Setting.CGM_INFO)}")
        }

        SectionCard(title = "Pump clock") {
            val pumpSeconds = pump.pumpTimeUtcSeconds
            Text(
                if (pumpSeconds != null) "Pump time: ${SetTimePayload.utcIso(pumpSeconds)}" + (pump.timeOffsetMinutes?.let { " (tz $it min)" } ?: "")
                else "Pump time: unknown (waiting for a status)",
            )
            Button(onClick = { vm.syncPumpClock() }, enabled = pump.armed) { Text("Sync pump clock (0x800B)") }
            timeSync?.let { Text(it, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall) }
        }

        result?.let { SectionCard(title = "Last result") { Text(it, style = MaterialTheme.typography.bodySmall) } }
    }

    if (pasteImport) {
        var text by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { pasteImport = false },
            title = { Text("Import settings") },
            text = {
                OutlinedTextField(value = text, onValueChange = { text = it }, label = { Text("Paste the exported JSON") }, minLines = 4)
            },
            confirmButton = { Button(onClick = { vm.importSettingsJson(text); pasteImport = false }, enabled = text.isNotBlank()) { Text("Import") } },
            dismissButton = { TextButton(onClick = { pasteImport = false }) { Text("Cancel") } },
        )
    }
    if (loopWarning) {
        AlertDialog(
            onDismissRequest = { loopWarning = false },
            title = { Text("Turn the pump's closed loop ON?") },
            text = {
                Text(
                    "The pump will dose insulin by itself. It does this even with NO CGM attached, and can set a high " +
                        "basal rate from calculator BG and carbs alone. Every other delivery control stays blocked while " +
                        "the loop is on. Bench, " +
                        "saline only; turn it off again with Loop OFF.",
                )
            },
            confirmButton = { Button(onClick = { loopWarning = false; save(s.copy(closedLoop = true)) }) { Text("Pump is on the bench. Turn loop ON.") } },
            dismissButton = { TextButton(onClick = { loopWarning = false }) { Text("Cancel") } },
        )
    }
    presetAsk?.let { (name, preset) ->
        AlertDialog(
            onDismissRequest = { presetAsk = null },
            title = { Text("Load $name?") },
            text = {
                Text(
                    "Replaces this app's settings with $name. Nothing is written to the pump: the changed settings show as " +
                        "\"not written\", and verify tells you whether the pump already holds them.",
                )
            },
            confirmButton = { Button(onClick = { vm.loadSettingsPreset(preset, name); presetAsk = null }) { Text("Load") } },
            dismissButton = { TextButton(onClick = { presetAsk = null }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun SettingCard(
    setting: Setting,
    s: PumpSettings,
    unwritten: Set<Setting>,
    container: androidx.compose.ui.graphics.Color? = null,
    content: @Composable () -> Unit,
) {
    SectionCard(title = setting.title + " (0x%04X)".format(setting.opcode), container = container) {
        Text(
            "Stored: " + s.describe(setting) + if (setting in unwritten) "  ·  NOT WRITTEN to the pump yet" else "",
            style = MaterialTheme.typography.bodySmall,
            color = if (setting in unwritten) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        )
        content()
    }
}

@Composable
private fun Hint(text: String) = Text(text, style = MaterialTheme.typography.bodySmall)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun <T> Choices(options: List<Pair<String, T>>, selected: T, onSelect: (T) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        options.forEach { (label, value) ->
            FilterChip(selected = value == selected, onClick = { if (value != selected) onSelect(value) }, label = { Text(label) })
        }
    }
}

@Composable
private fun Toggle(label: String, value: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, modifier = Modifier.weight(1f))
        Switch(checked = value, onCheckedChange = onChange)
    }
}

@Composable
private fun NumberRow(label: String, initial: String, unit: String, onSave: (String) -> Unit) {
    var text by remember(initial) { mutableStateOf(initial) }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            value = text,
            onValueChange = { text = it },
            label = { Text(label) },
            suffix = { Text(unit) },
            singleLine = true,
            modifier = Modifier.weight(1f),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
        )
        Button(onClick = { onSave(text) }, enabled = text != initial) { Text("Save") }
    }
}

private fun patternSummary(s: PumpSettings, p: PumpSettings.Pattern): String {
    val values = s.pattern(p)
    if (values.all { it == values[0] }) return p.format(values[0]) + " " + p.unit + " all day"
    return "${values.distinct().size} different values; " + (values.minOrNull()?.let(p::format) ?: "") + "-" +
        (values.maxOrNull()?.let(p::format) ?: "") + " " + p.unit
}

/** "1.5" -> 150 (hundredths); null when not a number. */
private fun ue2(text: String): Int? = text.trim().toDoubleOrNull()?.let { Math.round(it * 100).toInt() }

/** "80" mg/dL -> 8000 (hundredths). */
private fun e2(text: String): Int? = ue2(text)

private fun mg(e2: Int): String = "%.0f".format(e2 / 100.0)
