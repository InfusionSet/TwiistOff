package io.github.infusionset.twiistoff.ui.pages

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.infusionset.twiistoff.MainViewModel
import io.github.infusionset.twiistoff.ui.DeviceScreen
import io.github.infusionset.twiistoff.ui.ExportActions
import io.github.infusionset.twiistoff.ui.LogScreen
import io.github.infusionset.twiistoff.ui.ProvisionScreen
import io.github.infusionset.twiistoff.ui.RawCommandPanel
import io.github.infusionset.twiistoff.ui.components.SectionCard

/** The Advanced / Bench surface — raw/unsafe power-user tools, reached only through the Menu gate. */
private enum class BenchTab(val label: String) {
    Tools("Pump tools"),
    Raw("Raw command"),
    Gatt("GATT explorer"),
    Blob("Provisioning blob"),
    Log("Session log"),
    Rest("REST bridge"),
}

@Composable
fun BenchScreen(vm: MainViewModel, export: ExportActions) {
    var tab by remember { mutableStateOf(BenchTab.Tools) }

    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            BenchTab.entries.forEach { t ->
                FilterChip(selected = tab == t, onClick = { tab = t }, label = { Text(t.label) })
            }
        }
        when (tab) {
            BenchTab.Tools -> PumpToolsPanel(vm)
            BenchTab.Raw -> RawCommandPanel(vm)
            BenchTab.Gatt -> DeviceScreen(vm, export)
            BenchTab.Blob -> ProvisionScreen(vm)
            BenchTab.Log -> LogScreen(export)
            BenchTab.Rest -> RestInfo()
        }
    }
}

@Composable
private fun RestInfo() {
    Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        SectionCard(title = "REST debug bridge") {
            Text(
                "In debug builds a loopback HTTP bridge drives the SAME SetupRunner / PumpLink as this UI. " +
                    "Forward it with:\n\n" +
                    "adb forward tcp:8090 tcp:8090\n\n" +
                    "then GET /status, POST /scan/start, GET /devices, POST /connect?address=…, " +
                    "POST /pump/arm, GET /pump/ready, and POST /pump/command / /pump/command-token. The " +
                    "bridge and this screen cannot disagree about ordering — both go through the same gate.",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}
