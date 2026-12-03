package com.applehat.twiistoff.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.applehat.twiistoff.MainViewModel
import com.applehat.twiistoff.protocol.SetTimePayload
import com.applehat.twiistoff.pump.SettingsStore

/**
 * User-facing settings. Values are the app's persisted record; saving writes them to the pump and
 * keeps the record in step, so "Confirm all settings" (verifyTherapySettings) checks the real record
 * rather than a hardcoded constant.
 */
@Composable
fun SettingsScreen(vm: MainViewModel, onEditPattern: (SettingsStore.PatternKind) -> Unit = {}) {
    val store = vm.settings
    val initial = remember { store.scalars() }
    var maxBasal by remember { mutableStateOf("%.2f".format(initial.maxBasalUe2 / 100.0)) }
    var maxBolus by remember { mutableStateOf("%.2f".format(initial.maxBolusUe2 / 100.0)) }
    var safety by remember { mutableStateOf("%.0f".format(initial.safetyLimitE2 / 100.0)) }
    var preMealLow by remember { mutableStateOf("%.0f".format(initial.preMealLowE2 / 100.0)) }
    var preMealHigh by remember { mutableStateOf("%.0f".format(initial.preMealHighE2 / 100.0)) }
    var workoutLow by remember { mutableStateOf("%.0f".format(initial.workoutLowE2 / 100.0)) }
    var workoutHigh by remember { mutableStateOf("%.0f".format(initial.workoutHighE2 / 100.0)) }
    var model by remember { mutableStateOf(initial.insulinModel.toString()) }
    var cassette by remember { mutableStateOf("") }

    val loopConfig by vm.loopConfig.collectAsState()
    val settingsCheck by vm.settingsCheck.collectAsState()
    val settingsLog by vm.settingsLog.collectAsState()
    val result by vm.pumpResult.collectAsState()
    val pumpState by vm.pumpState.collectAsState()
    val timeSync by vm.timeSync.collectAsState()

    fun current(): SettingsStore.Scalars = SettingsStore.Scalars(
        maxBasalUe2 = ue2(maxBasal),
        maxBolusUe2 = ue2(maxBolus),
        safetyLimitE2 = e2(safety),
        preMealLowE2 = e2(preMealLow),
        preMealHighE2 = e2(preMealHigh),
        workoutLowE2 = e2(workoutLow),
        workoutHighE2 = e2(workoutHigh),
        insulinModel = model.toIntOrNull()?.coerceIn(0, 255) ?: 1,
    )

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Settings", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
        Text(
            "Saving stores the value in this app AND writes it to the pump. \"Confirm all settings\" then " +
                "asks the pump whether its stored record matches this app's.",
            style = MaterialTheme.typography.bodySmall,
        )

        SettingsCard("Read / confirm") {
            Button(onClick = { vm.readLoopConfig() }) { Text("Read loop config from pump") }
            Text(loopConfig ?: "-", fontWeight = FontWeight.Medium)
            Button(onClick = { vm.confirmSettings() }) { Text("Confirm all settings") }
            Text(settingsCheck ?: "-", fontWeight = FontWeight.Medium)
            Button(onClick = { vm.readSettingsFromLog() }) { Text("Read settings from pump log") }
            Text(settingsLog ?: "-", fontWeight = FontWeight.Medium)
        }

        SettingsCard("Pump clock") {
            val pumpSeconds = pumpState.pumpTimeUtcSeconds
            val tz = pumpState.timeOffsetMinutes?.let { " (tz $it min)" } ?: ""
            Text(
                if (pumpSeconds != null) {
                    "Pump time: ${SetTimePayload.utcIso(pumpSeconds)}$tz"
                } else {
                    "Pump time: unknown (waiting for a status broadcast)"
                },
                fontWeight = FontWeight.Medium,
            )
            Text(
                "Sync writes setTime (0x800B): host UTC as u32 LE seconds since 2008-01-01 plus the " +
                    "i16 LE timezone offset, then checks the pump's next status broadcast " +
                    "(pumpStatus bytes 8-11). The acknowledgement alone is not proof the clock moved.",
                style = MaterialTheme.typography.bodySmall,
            )
            Button(onClick = { vm.syncPumpClock() }, enabled = pumpState.armed) { Text("Sync pump clock") }
            Text(timeSync ?: "-", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
        }

        SettingsCard("Cassette") {
            Text(
                "The pump cannot measure how much you filled - it counts delivery from the volume you " +
                    "declare. If the declared fill is wrong, everything derived from it (remaining U, %, " +
                    "low/empty alerts) is wrong. 0x8002 adjusts by the difference.",
                style = MaterialTheme.typography.bodySmall,
            )
            ValueRow("Declared fill", cassette, "U", { cassette = it }) {
                val ue2 = ((cassette.toDoubleOrNull() ?: 0.0) * 100.0).toInt().coerceIn(0, 0xFFFF)
                vm.pumpCommand(0x8002, "%02X%02X".format(ue2 and 0xFF, (ue2 ushr 8) and 0xFF))
            }
        }

        SettingsCard("Delivery limits") {
            ValueRow("Max basal", maxBasal, "U/h", { maxBasal = it }) {
                store.save(current())
                vm.saveSettingAndReadBack(0x800A, hexOf(store.deliveryLimitsPayload()))
            }
            ValueRow("Max bolus", maxBolus, "U", { maxBolus = it }) {
                store.save(current())
                vm.saveSettingAndReadBack(0x800A, hexOf(store.deliveryLimitsPayload()))
            }
        }

        SettingsCard("Loop targets (mg/dL)") {
            ValueRow("Safety limit", safety, "mg/dL", { safety = it }) { saveLoop(store, ::current, vm) }
            ValueRow("Pre-meal low", preMealLow, "mg/dL", { preMealLow = it }) { saveLoop(store, ::current, vm) }
            ValueRow("Pre-meal high", preMealHigh, "mg/dL", { preMealHigh = it }) { saveLoop(store, ::current, vm) }
            ValueRow("Workout low", workoutLow, "mg/dL", { workoutLow = it }) { saveLoop(store, ::current, vm) }
            ValueRow("Workout high", workoutHigh, "mg/dL", { workoutHigh = it }) { saveLoop(store, ::current, vm) }
        }

        SettingsCard("Insulin") {
            ValueRow("Model (0-3)", model, "model", { model = it }) {
                store.save(current())
                vm.saveSettingAndReadBack(0x800C, "%02X".format(current().insulinModel))
            }
        }

        SettingsCard("Patterns") {
            SettingsStore.PatternKind.entries.forEach { kind ->
                OutlinedButton(onClick = { onEditPattern(kind) }, modifier = Modifier.fillMaxWidth()) {
                    Text(kind.label)
                }
            }
        }

        Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(MaterialTheme.colorScheme.surfaceContainerHigh)) {
            Column(Modifier.padding(12.dp)) {
                Text("Last result", style = MaterialTheme.typography.labelMedium)
                Text(result ?: "-", fontWeight = FontWeight.Medium)
            }
        }
    }
}

private fun saveLoop(store: SettingsStore, current: () -> SettingsStore.Scalars, vm: MainViewModel) {
    store.save(current())
    vm.saveSettingAndReadBack(0x8700, hexOf(store.loopConfigPayload()))
}

@Composable
private fun SettingsCard(title: String, content: @Composable ColumnScope.() -> Unit) {
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(MaterialTheme.colorScheme.surfaceContainerHigh)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            content()
        }
    }
}

@Composable
private fun ValueRow(label: String, value: String, unit: String, onValue: (String) -> Unit, onSave: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            value = value,
            onValueChange = onValue,
            label = { Text(label) },
            suffix = { Text(unit) },
            singleLine = true,
            modifier = Modifier.weight(1f),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
        )
        Button(onClick = onSave) { Text("Save") }
    }
}

/** "1.5" -> 150 (hundredths). */
private fun ue2(text: String): Int = ((text.toDoubleOrNull() ?: 0.0) * 100.0).toInt().coerceIn(0, 0xFFFF)

/** "80" mg/dL -> 8000 (hundredths). */
private fun e2(text: String): Int = ue2(text)

private fun hexOf(bytes: ByteArray): String = bytes.joinToString("") { "%02X".format(it) }
