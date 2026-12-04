package io.github.infusionset.twiistoff.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.infusionset.twiistoff.MainViewModel
import io.github.infusionset.twiistoff.protocol.EventTypes
import io.github.infusionset.twiistoff.pump.PumpLink
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** Pump's own therapy log, read with getLogRecord (0x0502), rendered in plain English. */
@Composable
fun HistoryScreen(vm: MainViewModel) {
    val events by vm.events.collectAsState()
    val loading by vm.eventsLoading.collectAsState()
    val syncText by vm.syncText.collectAsState()
    val clock = remember {
        SimpleDateFormat("HH:mm", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
    }
    val day = remember {
        SimpleDateFormat("MMM d", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
    }
    var showHeartbeats by remember { mutableStateOf(false) }
    var family by remember { mutableStateOf<EventTypes.Family?>(null) }
    var expanded by remember { mutableStateOf<Long?>(null) }
    // Snapshot runs are keyed by their newest record's id.
    var openRuns by remember { mutableStateOf(setOf<Long>()) }

    val filtered = events
        .filterNot { !showHeartbeats && EventTypes.isNoise(it.type) }
        .filter { family == null || EventTypes.family(it.type) == family }

    LaunchedEffect(Unit) {
        vm.loadCachedEvents()
        if (events.isEmpty()) vm.refreshEvents(40)
    }

    Column(Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Column {
                Text("History", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                Text(syncText ?: "not synced", style = MaterialTheme.typography.bodySmall)
            }
            Button(onClick = { vm.refreshEvents(40) }, enabled = !loading) {
                Text(if (loading) "Reading..." else "Sync")
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            FilterChip(selected = family == null, onClick = { family = null }, label = { Text("All") })
            FilterChip(
                selected = family == EventTypes.Family.Delivery,
                onClick = { family = EventTypes.Family.Delivery },
                label = { Text("Delivery") },
            )
            FilterChip(
                selected = family == EventTypes.Family.Settings,
                onClick = { family = EventTypes.Family.Settings },
                label = { Text("Settings") },
            )
            FilterChip(
                selected = family == EventTypes.Family.Alarm,
                onClick = { family = EventTypes.Family.Alarm },
                label = { Text("Alerts") },
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            FilterChip(
                selected = showHeartbeats,
                onClick = { showHeartbeats = !showHeartbeats },
                label = { Text(if (showHeartbeats) "Heartbeats shown" else "Heartbeats hidden") },
            )
        }
        if (loading) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                CircularProgressIndicator(Modifier.padding(8.dp))
            }
        }
        LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            val grouped = filtered.groupBy { day.format(Date(pumpMillis(it.timestamp, it.timeOffsetMinutes))) }
            grouped.forEach { (label, list) ->
                item { Text(label, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary) }
                for (row in collapseSnapshots(list) { it.type }) {
                    when (row) {
                        is HistoryRow.Single -> item {
                            val e = row.item
                            EventRow(
                                e, clock,
                                expanded = expanded == e.eventId,
                                onClick = { expanded = if (expanded == e.eventId) null else e.eventId },
                            )
                        }
                        is HistoryRow.Snapshots -> {
                            val key = row.items.first().eventId
                            val open = key in openRuns
                            item {
                                SnapshotRunRow(row.items, clock, open) {
                                    openRuns = if (open) openRuns - key else openRuns + key
                                }
                            }
                            if (open) {
                                items(row.items) { e ->
                                    EventRow(
                                        e, clock,
                                        expanded = expanded == e.eventId,
                                        onClick = { expanded = if (expanded == e.eventId) null else e.eventId },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** A collapsed run of 10-minute snapshots: count, time span and the newest one's reading. */
@Composable
private fun SnapshotRunRow(run: List<PumpLink.PumpEvent>, clock: SimpleDateFormat, open: Boolean, onClick: () -> Unit) {
    val newest = run.first()
    val oldest = run.last()
    val span = if (run.size == 1) {
        clock.format(Date(pumpMillis(newest.timestamp, newest.timeOffsetMinutes)))
    } else {
        clock.format(Date(pumpMillis(oldest.timestamp, oldest.timeOffsetMinutes))) + "–" +
            clock.format(Date(pumpMillis(newest.timestamp, newest.timeOffsetMinutes)))
    }
    Card(
        Modifier.fillMaxWidth().clickable(onClick = { onClick() }),
        colors = CardDefaults.cardColors(MaterialTheme.colorScheme.surfaceContainer),
    ) {
        Row(Modifier.padding(10.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(span, style = MaterialTheme.typography.labelMedium)
            Column(Modifier.fillMaxWidth()) {
                Text(
                    (if (open) "▾ " else "▸ ") +
                        if (run.size == 1) "10-min snapshot" else "${run.size} × 10-min snapshot",
                    fontWeight = FontWeight.SemiBold,
                )
                EventTypes.summary(newest.type, newest.data, newest.timeOffsetMinutes)?.let {
                    Text("latest: $it", style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

@Composable
private fun EventRow(e: PumpLink.PumpEvent, clock: SimpleDateFormat, expanded: Boolean, onClick: () -> Unit) {
    val title = EventTypes.name(e.type) ?: "Pump record 0x%04X".format(e.type)
    val detail = EventTypes.summary(e.type, e.data, e.timeOffsetMinutes)
    Card(
        Modifier.fillMaxWidth().clickable(onClick = { onClick() }),
        colors = CardDefaults.cardColors(MaterialTheme.colorScheme.surfaceContainerHigh),
    ) {
        Row(Modifier.padding(10.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(clock.format(Date(pumpMillis(e.timestamp, e.timeOffsetMinutes))), style = MaterialTheme.typography.labelMedium)
            Column(Modifier.fillMaxWidth()) {
                Text(title, fontWeight = FontWeight.SemiBold)
                if (detail != null) {
                    Text(detail, style = MaterialTheme.typography.bodySmall)
                } else if (e.data.isNotEmpty()) {
                    Text("${e.data.size} bytes recorded", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (expanded) {
                    Text(
                        "event #${e.eventId} · type 0x%04X · %d bytes\n%s".format(
                            e.type, e.data.size, e.data.joinToString("") { "%02X".format(it) },
                        ),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

/** Pump timestamps are seconds since 2008-01-01 UTC; the record also carries a local offset. */
fun pumpMillis(seconds: Long, offsetMinutes: Int): Long =
    1199145600000L + seconds * 1000L + offsetMinutes * 60_000L
