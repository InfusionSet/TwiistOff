package com.infusionset.twiistoff.ui.pages

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.infusionset.twiistoff.MainViewModel
import com.infusionset.twiistoff.ui.ExportActions
import com.infusionset.twiistoff.ui.components.BenchConfirmSheet
import com.infusionset.twiistoff.ui.components.SectionCard
import com.infusionset.twiistoff.ui.nav.Routes

/**
 * The Menu hub: links to Set Up, the Pump Menu, History, and the Advanced/Bench surface. Advanced is
 * behind an explicit gate (a confirmation) — it is the raw/unsafe power-user surface, not a user tab.
 */
@Composable
fun MenuScreen(vm: MainViewModel, export: ExportActions, onNavigate: (String) -> Unit) {
    var gateAdvanced by remember { mutableStateOf(false) }
    val autoReconnect by vm.autoReconnectEnabled.collectAsState()

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Menu", style = MaterialTheme.typography.headlineSmall)

        SectionCard(title = "Therapy & device") {
            MenuItem("Cassette set-up", "Attach, fill, prime, configure, verify, start basal") { onNavigate(Routes.SETUP) }
            MenuItem("Set-up & recovery wizards", "Configure, alarm recovery, battery change, restart, new phone, change mode") { onNavigate(Routes.RECOVERY) }
            MenuItem("Therapy settings", "All 20 pushed settings, patterns, rewrite, export / import") { onNavigate(Routes.SETTINGS) }
            MenuItem("Pump Menu", "Suspend/resume, fill cannula, change cassette/battery, forget pump") { onNavigate(Routes.PUMP_MENU) }
            MenuItem("History", "Walk the pump's therapy log") { onNavigate(Routes.HISTORY) }
        }

        SectionCard(title = "Phone") {
            MenuItem("Permissions & files", "Notifications, battery, alarms; the data folder with logs and exports") { onNavigate(Routes.PERMISSIONS) }
        }

        SectionCard(title = "Session") {
            // Same setting as Connect > Previous session and POST /setup/auto-reconnect: bench tests that need
            // the link to stay down (walk-away) turn it off here.
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("Reconnect at start-up", style = MaterialTheme.typography.titleSmall)
                    Text("Re-arm the remembered pump by itself when the app starts", style = MaterialTheme.typography.bodySmall)
                }
                Switch(checked = autoReconnect, onCheckedChange = { vm.setAutoReconnect(it) })
            }
            OutlinedButton(onClick = export.share, modifier = Modifier.fillMaxWidth()) { Text("Export session") }
            OutlinedButton(onClick = export.copyAll, modifier = Modifier.fillMaxWidth()) { Text("Copy session to clipboard") }
        }

        SectionCard(title = "Advanced / Bench", container = MaterialTheme.colorScheme.errorContainer) {
            Text(
                "The raw/unsafe surface: raw opcode panel, GATT explorer, provisioning blob write/readback, " +
                    "session log, REST bridge. Power-user tools — easy to misuse on real hardware.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onErrorContainer,
            )
            Button(onClick = { gateAdvanced = true }, modifier = Modifier.fillMaxWidth()) { Text("Open Advanced / Bench") }
        }
    }

    if (gateAdvanced) {
        BenchConfirmSheet(
            action = "Open the Advanced / Bench surface",
            detail = "These tools send raw commands and can de-provision or mis-deliver on a real pump. " +
                "Continue only on bench test hardware.",
            onConfirm = { gateAdvanced = false; onNavigate(Routes.ADVANCED) },
            onDismiss = { gateAdvanced = false },
        )
    }
}

@Composable
private fun MenuItem(title: String, subtitle: String, onClick: () -> Unit) {
    OutlinedButton(onClick = onClick, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(subtitle, style = MaterialTheme.typography.bodySmall)
        }
    }
}
