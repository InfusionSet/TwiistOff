package io.github.infusionset.twiistoff.ui.pages

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.infusionset.twiistoff.MainViewModel
import io.github.infusionset.twiistoff.pump.AutoReconnect
import io.github.infusionset.twiistoff.ui.components.MetricRow
import io.github.infusionset.twiistoff.ui.components.PillState
import io.github.infusionset.twiistoff.ui.components.SectionCard
import io.github.infusionset.twiistoff.ui.components.StatusPill
import kotlinx.coroutines.delay

/**
 * "Previous session" on Connect: the remembered pump, the automatic reconnect's stages as they run,
 * the Reconnect button, the start-up setting and "Forget this pump". The same [AutoReconnect] runs at
 * start-up and from `POST /setup/reconnect`, so this page shows whatever started it.
 */
@Composable
fun ReconnectPanel(vm: MainViewModel) {
    val st by vm.reconnectState.collectAsState()
    val enabled by vm.autoReconnectEnabled.collectAsState()
    val remembered by vm.rememberedPump.collectAsState()
    val offReason by vm.autoReconnectOffReason.collectAsState()
    var askForget by remember { mutableStateOf(false) }

    // Tick once a second while a retry is pending, so the countdown moves.
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(st.phase) {
        while (st.phase == AutoReconnect.Phase.BACKING_OFF) {
            now = System.currentTimeMillis()
            delay(1_000)
        }
    }

    SectionCard {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text("Previous session", style = MaterialTheme.typography.titleMedium)
            StatusPill(pillOf(st.phase), st.phase.label.lowercase())
        }
        Text(
            "When the app starts and remembers a pump, it reconnects and re-arms it by itself with the stored key. " +
                "Link set-up only: it sends nothing that changes delivery or settings.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        MetricRow("remembered pump", remembered?.let { (a, n) -> listOfNotNull(n, a).joinToString("  ·  ") } ?: "none")
        if (offReason.isNotBlank()) {
            Text(
                "Turned itself off: $offReason. Turn \"Reconnect at start-up\" back on once the pump matches this phone's session.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        if (st.detail.isNotBlank() && st.attempt == 0) Text(st.detail, style = MaterialTheme.typography.bodySmall)
        if (st.attempt > 0) {
            AutoReconnect.Stage.entries.forEach { s ->
                val state = when {
                    s in st.stagesDone -> PillState.Done
                    s == st.stage -> PillState.InProgress
                    else -> PillState.Pending
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text(s.title, style = MaterialTheme.typography.bodySmall)
                    StatusPill(state, if (state == PillState.Done) "done" else if (state == PillState.InProgress) "now" else "—")
                }
            }
            MetricRow("attempt", "${st.attempt} of ${st.maxAttempts}")
            if (st.detail.isNotBlank()) Text(st.detail, style = MaterialTheme.typography.bodySmall)
            st.nextAttemptAtMs?.takeIf { st.phase == AutoReconnect.Phase.BACKING_OFF }?.let {
                Text("Next try in ${maxOf(0L, (it - now) / 1000)} s", style = MaterialTheme.typography.bodySmall)
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = { vm.reconnectNow() },
                enabled = remembered != null && (!st.running || st.phase == AutoReconnect.Phase.BACKING_OFF),
            ) { Text(if (st.phase == AutoReconnect.Phase.BACKING_OFF) "Reconnect now" else "Reconnect") }
            OutlinedButton(onClick = { vm.cancelReconnect() }, enabled = st.running) { Text("Stop") }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("Reconnect at start-up", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            Switch(checked = enabled, onCheckedChange = { vm.setAutoReconnect(it) })
        }
        OutlinedButton(onClick = { askForget = true }, enabled = remembered != null) { Text("Forget this pump") }
    }

    if (askForget) {
        AlertDialog(
            onDismissRequest = { askForget = false },
            title = { Text("Forget this pump?") },
            text = {
                Text(
                    "The app stops reconnecting to this pump by itself. The stored key and the Bluetooth bond stay; " +
                        "connecting and arming on this page remembers the pump again.",
                )
            },
            confirmButton = { TextButton(onClick = { askForget = false; vm.forgetPump() }) { Text("Forget") } },
            dismissButton = { TextButton(onClick = { askForget = false }) { Text("Cancel") } },
        )
    }
}

private fun pillOf(phase: AutoReconnect.Phase): PillState = when {
    phase == AutoReconnect.Phase.READY -> PillState.Done
    phase == AutoReconnect.Phase.FAILED || phase == AutoReconnect.Phase.STOPPED_INVALID -> PillState.Failed
    phase.running -> PillState.InProgress
    else -> PillState.Info
}
