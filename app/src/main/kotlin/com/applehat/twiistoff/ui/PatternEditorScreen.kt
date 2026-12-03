package com.applehat.twiistoff.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.applehat.twiistoff.MainViewModel
import com.applehat.twiistoff.pump.SettingsStore
import com.applehat.twiistoff.pump.TherapySettings

/**
 * 48-slot pattern editor. Each slot is one half-hour segment, in the pump's wire units (hundredths for
 * U/h and mg/dL; 0x0708-style raw for ISF/carb as the pump stores them).
 *
 * The pump writes patterns as `values48 || trailer` where the trailer layout differs per message
 * (see SettingsStore.patternPayload), so this screen edits values only and lets the store build the
 * correct payload.
 */
@Composable
fun PatternEditorScreen(vm: MainViewModel, kind: SettingsStore.PatternKind, onBack: () -> Unit) {
    val store = vm.settings
    val defaults = when (kind) {
        SettingsStore.PatternKind.Basal -> 200
        SettingsStore.PatternKind.Isf -> 0x0708
        SettingsStore.PatternKind.Carb -> 0x001F
        SettingsStore.PatternKind.Targets -> 0x2710
    }
    var lower by remember { mutableStateOf(store.loadPattern(kind.key, defaults, if (kind == SettingsStore.PatternKind.Targets) 0x2328 else null)) }
    var upper by remember { mutableStateOf(store.loadPattern("targetActive", defaults, 0x2328)) }
    var editUpper by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<Int?>(null) }
    var fill by remember { mutableStateOf("") }
    var saved by remember { mutableStateOf<String?>(null) }

    fun current(): ShortArray = if (editUpper && kind == SettingsStore.PatternKind.Targets) upper else lower
    fun setValue(index: Int, value: Short) {
        if (editUpper && kind == SettingsStore.PatternKind.Targets) {
            upper = upper.copyOf().also { it[index] = value }
        } else {
            lower = lower.copyOf().also { it[index] = value }
        }
    }

    Column(Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Column {
                Text(kind.label, style = MaterialTheme.typography.headlineSmall)
                Text("48 half-hour segments · ${kind.unit}", style = MaterialTheme.typography.bodySmall)
            }
            OutlinedButton(onClick = onBack) { Text("Back") }
        }
        if (kind == SettingsStore.PatternKind.Targets) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FilterChip(selected = !editUpper, onClick = { editUpper = false }, label = { Text("Low targets") })
                FilterChip(selected = editUpper, onClick = { editUpper = true }, label = { Text("High targets") })
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = fill,
                onValueChange = { fill = it },
                label = { Text("Set all") },
                singleLine = true,
                modifier = Modifier.weight(1f),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            )
            Button(onClick = {
                val v = fill.toIntOrNull()?.coerceIn(0, 0xFFFF)?.toShort() ?: return@Button
                if (editUpper && kind == SettingsStore.PatternKind.Targets) {
                    upper = ShortArray(48) { v }
                } else {
                    lower = ShortArray(48) { v }
                }
            }) { Text("Apply") }
        }
        LazyVerticalGrid(GridCells.Fixed(6), modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            items(48) { i ->
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier.padding(1.dp),
                    onClick = { editing = i },
                ) {
                    Column(Modifier.padding(4.dp)) {
                        Text("%02d:%02d".format(i / 2, (i % 2) * 30), fontSize = 8.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(current()[i].toInt().toString(), fontSize = 11.sp)
                    }
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = {
                store.savePattern(kind.key, lower)
                if (kind == SettingsStore.PatternKind.Targets) store.savePattern("targetActive", upper)
                vm.saveSettingAndReadBack(kind.opcode, store.patternPayload(kind).joinToString("") { "%02X".format(it) })
                saved = "written to pump"
            }) { Text("Save to pump") }
            Text(saved ?: "", style = MaterialTheme.typography.bodySmall)
        }
    }

    val idx = editing
    if (idx != null) {
        var text by remember(idx) { mutableStateOf(current()[idx].toInt().toString()) }
        AlertDialog(
            onDismissRequest = { editing = null },
            title = { Text("Segment %02d:%02d".format(idx / 2, (idx % 2) * 30)) },
            text = {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    label = { Text(kind.unit) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    text.toIntOrNull()?.let { setValue(idx, it.coerceIn(0, 0xFFFF).toShort()) }
                    editing = null
                }) { Text("Set") }
            },
            dismissButton = { TextButton(onClick = { editing = null }) { Text("Cancel") } },
        )
    }
}
