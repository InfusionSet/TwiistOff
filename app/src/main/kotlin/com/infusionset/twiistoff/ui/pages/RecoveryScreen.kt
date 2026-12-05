package com.infusionset.twiistoff.ui.pages

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.infusionset.twiistoff.MainViewModel
import com.infusionset.twiistoff.pump.PumpSettings
import com.infusionset.twiistoff.pump.RecoveryWizards
import com.infusionset.twiistoff.pump.RecoveryWizards.Act
import com.infusionset.twiistoff.pump.RecoveryWizards.StepState
import com.infusionset.twiistoff.ui.components.BenchConfirmSheet
import com.infusionset.twiistoff.ui.components.SectionCard
import com.infusionset.twiistoff.ui.nav.Routes
import kotlinx.coroutines.delay

/** Recovery hub: every wizard, with the one the pump's current state calls for first. */
@Composable
fun RecoveryHubScreen(vm: MainViewModel, onNavigate: (String) -> Unit) {
    val conditions by vm.conditions.collectAsState()
    val suggested = RecoveryWizards.suggest(conditions)
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Set-up & recovery", style = MaterialTheme.typography.headlineSmall)
        if (conditions.blocking.isNotEmpty()) {
            SectionCard(title = "The pump right now", container = MaterialTheme.colorScheme.errorContainer) {
                conditions.blocking.forEach { Text("• ${it.text}. ${it.action}", style = MaterialTheme.typography.bodySmall) }
            }
        }
        SectionCard(title = "Cassette set-up") {
            Text("Attach, fill, prime, configure, verify and start basal.", style = MaterialTheme.typography.bodySmall)
            Button(onClick = { onNavigate(Routes.SETUP) }, modifier = Modifier.fillMaxWidth()) { Text("Open cassette set-up") }
        }
        RecoveryWizards.Kind.entries.sortedBy { if (it == suggested) 0 else 1 }.forEach { kind ->
            SectionCard(
                title = kind.title + if (kind == suggested) "  (suggested now)" else "",
                container = if (kind == suggested) MaterialTheme.colorScheme.primaryContainer else null,
            ) {
                Text(kind.summary, style = MaterialTheme.typography.bodySmall)
                OutlinedButton(
                    onClick = { vm.beginRecovery(kind); onNavigate(Routes.recovery(kind.name)) },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Open") }
            }
        }
    }
}

/**
 * One recovery wizard: the steps from [RecoveryWizards.plan] (live pump state + recorded choices), the
 * current one highlighted, each with its physical instruction and its buttons. Every button calls the
 * same [com.infusionset.twiistoff.pump.SetupRunner] method as the matching REST route.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RecoveryWizardScreen(vm: MainViewModel, kind: RecoveryWizards.Kind, onNavigate: (String) -> Unit) {
    @Suppress("UNUSED_VARIABLE") val s by vm.pumpState.collectAsState()
    @Suppress("UNUSED_VARIABLE") val progress by vm.setupProgress.collectAsState()
    @Suppress("UNUSED_VARIABLE") val tick by vm.setupTick.collectAsState()
    val result by vm.pumpResult.collectAsState()
    val settings by vm.pumpSettings.collectAsState()

    LaunchedEffect(kind) {
        while (true) {
            vm.setupPoll()
            delay(2_000)
        }
    }

    val steps = vm.recoveryPlan(kind)
    val current = RecoveryWizards.current(steps)
    var confirm by remember { mutableStateOf<Pair<String, () -> Unit>?>(null) }
    var askKey by remember { mutableStateOf(false) }
    var askVolume by remember { mutableStateOf(false) }

    fun run(act: Act) {
        when (act) {
            Act.OPEN_CONNECT -> onNavigate(Routes.CONNECT)
            Act.STORE_KEY -> askKey = true
            Act.ARM -> vm.armStored()
            Act.REARM -> vm.rearm()
            Act.IMPORT_SETTINGS -> onNavigate(Routes.SETTINGS)
            Act.LOAD_BENCH_PRESET -> vm.loadSettingsPreset(PumpSettings.BENCH_REPLAY, "the bench replay values")
            Act.CONFIGURE -> vm.configurePump()
            Act.VERIFY -> vm.verifySettings()
            Act.STOP_BASAL -> vm.stopBasal()
            Act.BATTERY_CHANGE -> confirm = "Start the battery change (batteryChange 0x8805)" to { vm.batteryChange() }
            Act.ALARM_RESET -> confirm = "Reset the alarm (alarmReset 0x0D00): the pump restarts" to { vm.alarmReset() }
            Act.SILENCE -> vm.silenceAlarms()
            Act.SAME_CASSETTE -> vm.recoveryChoice(sameCassette = true)
            Act.NEW_CASSETTE -> { vm.recoveryChoice(sameCassette = false); vm.beginNewCassette() }
            Act.LINE_FIXED -> vm.recoveryChoice(lineFixed = true)
            Act.SET_CHANGED -> { vm.recoveryChoice(lineFixed = false); vm.beginNewCassette() }
            Act.OPEN_CASSETTE_SETUP -> onNavigate(Routes.SETUP)
            Act.OPEN_ALARM_WIZARD -> { vm.beginRecovery(RecoveryWizards.Kind.ALARM); onNavigate(Routes.recovery(RecoveryWizards.Kind.ALARM.name)) }
            Act.OPEN_BATTERY_WIZARD -> { vm.beginRecovery(RecoveryWizards.Kind.BATTERY_CHANGE); onNavigate(Routes.recovery(RecoveryWizards.Kind.BATTERY_CHANGE.name)) }
            Act.ADJUST_VOLUME -> askVolume = true
            Act.WRITE_LIMITS -> confirm = "Write the delivery limits (setDeliveryLimits 0x800A): " +
                settings.describe(PumpSettings.Setting.DELIVERY_LIMITS) + ", and any other unwritten setting" to { vm.writeLimits() }
            Act.START_BASAL -> confirm ="Verify + start basal (0x800F, 0x8100): " + settings.describe(PumpSettings.Setting.BASAL_PATTERN) to { vm.resumeBasal() }
        }
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(kind.title, style = MaterialTheme.typography.headlineSmall)
        Text(kind.summary, style = MaterialTheme.typography.bodySmall)
        steps.forEachIndexed { index, step ->
            val isCurrent = step === current
            val mark = when (step.state) {
                StepState.DONE -> "✓"
                StepState.NOW -> "→"
                StepState.WAIT -> "…"
                StepState.LATER -> "·"
                StepState.SKIPPED -> "–"
            }
            SectionCard(
                title = "$mark ${index + 1}. ${step.title}",
                container = when {
                    isCurrent -> MaterialTheme.colorScheme.primaryContainer
                    step.state == StepState.DONE -> MaterialTheme.colorScheme.surfaceContainerHigh
                    else -> null
                },
            ) {
                Text(step.text, style = MaterialTheme.typography.bodyMedium)
                if (step.actions.isNotEmpty() && step.state != StepState.LATER && step.state != StepState.DONE) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        step.actions.forEachIndexed { i, act ->
                            if (i == 0) {
                                Button(onClick = { run(act) }) { Text(act.label) }
                            } else {
                                OutlinedButton(onClick = { run(act) }) { Text(act.label) }
                            }
                        }
                    }
                }
            }
        }
        if (current == null) {
            SectionCard(title = "Done", container = MaterialTheme.colorScheme.tertiaryContainer) {
                Text("Every step is done. Confirm the result in the next status (Monitor).")
            }
        }
        result?.let { SectionCard(title = "Last result") { Text(it, style = MaterialTheme.typography.bodySmall) } }
    }

    confirm?.let { (action, go) ->
        BenchConfirmSheet(action = action, onConfirm = { confirm = null; go() }, onDismiss = { confirm = null })
    }
    if (askKey) {
        var key by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { askKey = false },
            title = { Text("Pump key (LTSS)") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("16 bytes as 32 hex characters (separators are ignored). Stored on this phone only; never shown again.")
                    OutlinedTextField(
                        value = key,
                        onValueChange = { key = it },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    )
                }
            },
            confirmButton = { Button(onClick = { vm.storeLtss(key); askKey = false }, enabled = key.isNotBlank()) { Text("Store key") } },
            dismissButton = { TextButton(onClick = { askKey = false }) { Text("Cancel") } },
        )
    }
    if (askVolume) {
        var vol by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { askVolume = false },
            title = { Text("Correct the cassette volume") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("adjustStartingCassetteVolume 0x8002: the cassette's starting volume, in units. Only when the reservoir shown is wrong.")
                    OutlinedTextField(
                        value = vol,
                        onValueChange = { vol = it },
                        singleLine = true,
                        suffix = { Text("U") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    )
                }
            },
            confirmButton = {
                val ue2 = vol.toDoubleOrNull()?.let { Math.round(it * 100).toInt() }
                Button(onClick = { ue2?.let { vm.adjustCassetteVolume(it) }; askVolume = false }, enabled = ue2 != null && ue2 in 1..30000) { Text("Send") }
            },
            dismissButton = { TextButton(onClick = { askVolume = false }) { Text("Cancel") } },
        )
    }
}
