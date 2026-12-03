package com.applehat.twiistoff.ui.pages

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.applehat.twiistoff.MainViewModel
import com.applehat.twiistoff.ui.ExportActions
import com.applehat.twiistoff.ui.components.BenchConfirmSheet
import com.applehat.twiistoff.ui.components.SectionCard
import com.applehat.twiistoff.ui.nav.Routes

/**
 * The Menu hub: links to Set Up, the Pump Menu, History, and the Advanced/Bench surface. Advanced is
 * behind an explicit gate (a confirmation) — it is the raw/unsafe power-user surface, not a user tab.
 */
@Composable
fun MenuScreen(vm: MainViewModel, export: ExportActions, onNavigate: (String) -> Unit) {
    var gateAdvanced by remember { mutableStateOf(false) }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Menu", style = MaterialTheme.typography.headlineSmall)

        SectionCard(title = "Therapy & device") {
            MenuItem("Set Up", "Cassette / prime / fill, therapy settings, basal range editor") { onNavigate(Routes.SETUP) }
            MenuItem("Pump Menu", "Suspend/resume, fill cannula, change cassette/battery, forget pump") { onNavigate(Routes.PUMP_MENU) }
            MenuItem("History", "Walk the pump's therapy log") { onNavigate(Routes.HISTORY) }
        }

        SectionCard(title = "Session") {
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
