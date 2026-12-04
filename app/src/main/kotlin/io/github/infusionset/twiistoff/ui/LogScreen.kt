package io.github.infusionset.twiistoff.ui

import android.util.Log
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.infusionset.twiistoff.log.LogBuffer
import io.github.infusionset.twiistoff.protocol.PumpLogFormat

/**
 * Session log. Two views:
 *  - Raw: every line as emitted (including hex payloads and sealed frames).
 *  - English: pump frames rendered with the recovered opcode/status tables; non-pump lines unchanged.
 */
@Composable
fun LogScreen(export: ExportActions, showHistoryToggle: Boolean = true) {
    val entries by LogBuffer.entries.collectAsState()
    var english by remember { mutableStateOf(true) }
    var showHistory by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().padding(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Button(onClick = export.share) { Text("Export session") }
            OutlinedButton(onClick = export.copyAll) { Text("Copy all") }
            OutlinedButton(onClick = LogBuffer::clear) { Text("Clear") }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            FilterChip(selected = !english, onClick = { english = false }, label = { Text("Raw hex") })
            FilterChip(selected = english, onClick = { english = true }, label = { Text("Plain English") })
            if (showHistoryToggle) {
                FilterChip(selected = showHistory, onClick = { showHistory = !showHistory }, label = { Text("Pump history") })
            }
            Text(
                if (english) "Pump frames decoded; other lines unchanged." else "Every line verbatim.",
                style = MaterialTheme.typography.bodySmall,
            )
        }
        Text("${entries.size} log lines. Export bundles the log with device, bond and GATT info into one file.", style = MaterialTheme.typography.bodySmall)
        if (showHistory) {
            PumpHistoryScreen()
        } else {
            val visible = if (english) entries.filterNot { PumpLogFormat.isSealedNoise(it) } else entries
            LazyColumn(Modifier.fillMaxSize(), reverseLayout = true) {
                items(visible.asReversed()) { e ->
                    val text = if (english) (PumpLogFormat.english(e) ?: e.format()) else e.format()
                    Text(
                        text,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        color = when (e.priority) {
                            Log.ERROR -> MaterialTheme.colorScheme.error
                            Log.WARN -> Color(0xFFB26A00)
                            else -> MaterialTheme.colorScheme.onSurface
                        },
                    )
                }
            }
        }
    }
}


