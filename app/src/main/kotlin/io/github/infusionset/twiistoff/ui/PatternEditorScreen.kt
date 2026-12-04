package io.github.infusionset.twiistoff.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.infusionset.twiistoff.MainViewModel
import io.github.infusionset.twiistoff.pump.PumpSettings

/**
 * 48-slot pattern editor (basal, insulin sensitivity, carb ratio, glucose targets low / high). One slot
 * is one half hour, slot 0 starting at midnight. Values are shown in real units (U/h, mg/dL per U, g per U,
 * mg/dL) and stored in the pump's wire scale.
 *
 * Edit a slot by tapping it, a time range with "Set a range", or every slot with "Set all day". Nothing is
 * sent until "Save and write": that stores the pattern and writes it (one settings write), then re-verifies.
 */
@Composable
fun PatternEditorScreen(vm: MainViewModel, pattern: PumpSettings.Pattern, onBack: () -> Unit) {
    val stored by vm.pumpSettings.collectAsState()
    val result by vm.pumpResult.collectAsState()
    var values by remember(pattern, stored) { mutableStateOf(stored.pattern(pattern)) }
    var editing by remember { mutableStateOf<Int?>(null) }
    var rangeDialog by remember { mutableStateOf(false) }
    val draft = stored.withPattern(pattern, values)
    val problems = draft.problems()
    val changed = values != stored.pattern(pattern)

    Column(Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(pattern.title, style = MaterialTheme.typography.headlineSmall)
        Text(
            "48 half-hour slots from midnight · ${pattern.unit}" +
                if (pattern == PumpSettings.Pattern.BASAL) " · %.2f U per day · max basal %.2f U/h".format(draft.basalTotalPerDayUe2() / 100.0, stored.maxBasalUe2 / 100.0) else "",
            style = MaterialTheme.typography.bodySmall,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { rangeDialog = true }) { Text("Set a range…") }
            OutlinedButton(onClick = { values = stored.pattern(pattern) }, enabled = changed) { Text("Undo changes") }
        }
        LazyVerticalGrid(
            GridCells.Fixed(6),
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            items(PumpSettings.SLOTS) { i ->
                val differs = values[i] != stored.pattern(pattern)[i]
                Surface(
                    color = if (differs) MaterialTheme.colorScheme.tertiaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier.padding(1.dp),
                    onClick = { editing = i },
                ) {
                    Column(Modifier.padding(4.dp)) {
                        Text(PumpSettings.slotLabel(i), fontSize = 9.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(pattern.format(values[i]), fontSize = 12.sp)
                    }
                }
            }
        }
        problems.firstOrNull()?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { vm.applySettings(draft) }, enabled = changed && problems.isEmpty()) { Text("Save and write") }
            OutlinedButton(onClick = onBack) { Text("Back") }
        }
        result?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    }

    editing?.let { idx ->
        var text by remember(idx) { mutableStateOf(pattern.format(values[idx])) }
        AlertDialog(
            onDismissRequest = { editing = null },
            title = { Text("${PumpSettings.slotLabel(idx)} - ${PumpSettings.slotLabel((idx + 1) % PumpSettings.SLOTS)}") },
            text = {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    label = { Text(pattern.unit) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    pattern.parse(text)?.let { v -> values = values.toMutableList().also { it[idx] = v } }
                    editing = null
                }) { Text("Set") }
            },
            dismissButton = { TextButton(onClick = { editing = null }) { Text("Cancel") } },
        )
    }

    if (rangeDialog) {
        var from by remember { mutableStateOf("00:00") }
        var to by remember { mutableStateOf("24:00") }
        var value by remember { mutableStateOf("") }
        val fromSlot = slotOf(from)
        val toSlot = slotOf(to)
        val wire = pattern.parse(value)
        val ok = fromSlot != null && toSlot != null && toSlot > fromSlot && wire != null
        AlertDialog(
            onDismissRequest = { rangeDialog = false },
            title = { Text("Set a range") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Times on the half hour. 00:00 to 24:00 is all day.", style = MaterialTheme.typography.bodySmall)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedTextField(value = from, onValueChange = { from = it }, label = { Text("From") }, singleLine = true, modifier = Modifier.weight(1f))
                        OutlinedTextField(value = to, onValueChange = { to = it }, label = { Text("To") }, singleLine = true, modifier = Modifier.weight(1f))
                    }
                    OutlinedTextField(
                        value = value,
                        onValueChange = { value = it },
                        label = { Text(pattern.unit) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    if (ok) values = stored.withPattern(pattern, values).withPatternRange(pattern, fromSlot!!, toSlot!!, wire!!).pattern(pattern)
                    rangeDialog = false
                }, enabled = ok) { Text("Set") }
            },
            dismissButton = { TextButton(onClick = { rangeDialog = false }) { Text("Cancel") } },
        )
    }
}

/** "07:30" -> slot 15; "24:00" -> 48; null when not on a half hour. */
internal fun slotOf(text: String): Int? {
    val parts = text.trim().split(":")
    val h = parts.getOrNull(0)?.toIntOrNull() ?: return null
    val m = parts.getOrNull(1)?.toIntOrNull() ?: 0
    if (m != 0 && m != 30) return null
    val slot = h * 2 + m / 30
    return slot.takeIf { it in 0..PumpSettings.SLOTS }
}
