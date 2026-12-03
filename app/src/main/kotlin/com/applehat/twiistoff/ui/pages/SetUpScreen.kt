package com.applehat.twiistoff.ui.pages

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
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.applehat.twiistoff.MainViewModel
import com.applehat.twiistoff.pump.SettingsStore
import com.applehat.twiistoff.ui.components.MetricRow
import com.applehat.twiistoff.ui.components.SectionCard
import com.applehat.twiistoff.ui.components.StopButton
import com.applehat.twiistoff.ui.nav.Routes

/**
 * Set Up: new-cartridge flow (declare fill → prime → stop → complete → verify + start basal) driven by
 * the shared SetupRunner, the therapy-settings verify, and the 48-slot basal range editor (0x8019).
 *
 * The flow mirrors the pump's own cassette wizard. Stop Prime is always available here (and in the
 * global banner stack). [onNavigate] opens the pattern editors on the back stack.
 */
@Composable
fun SetUpScreen(vm: MainViewModel, onNavigate: (String) -> Unit) {
    val s by vm.pumpState.collectAsState()
    val progress by vm.setupProgress.collectAsState()
    val result by vm.pumpResult.collectAsState()
    val settingsCheck by vm.settingsCheck.collectAsState()

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Set Up", style = MaterialTheme.typography.headlineSmall)

        SectionCard(title = "New cassette — prime & fill") {
            Text(
                "Attach the new cassette, then run the steps in order. The pump is armed and self-checked " +
                    "on the Connect page first.",
                style = MaterialTheme.typography.bodySmall,
            )
            MetricRow("Reservoir", s.cassetteVolumeUe2?.let { "%.2f U".format(it / 100.0) })
            MetricRow("Priming", s.primingStatus?.let {
                com.applehat.twiistoff.protocol.ProtocolStatus.PRIMING_STATUS.getOrElse(it) { "status $it" }
            })
            MetricRow("Prime volume", s.primeVolumeUe2?.let { "%.2f U".format(it / 100.0) })

            StopButton("Stop Prime (0x8901)") { vm.pumpCommand(0x8901, "") }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { vm.setupFill() }) { Text("Declare fill 300 U") }
                OutlinedButton(onClick = { vm.setupPrime() }) { Text("Start Prime") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { vm.setupStopPrime() }) { Text("Stop Prime") }
                OutlinedButton(onClick = { vm.setupPrimeComplete() }) { Text("Prime complete") }
            }
            Button(onClick = { vm.setupBasal() }, modifier = Modifier.fillMaxWidth()) { Text("Start Basal (verify first)") }
            progress.lastResult?.let {
                Text("${progress.lastAction ?: ""} (${progress.lastSource ?: ""}): $it", style = MaterialTheme.typography.bodySmall)
            }
        }

        SectionCard(title = "Therapy settings") {
            Text(
                "Most settings can't be read back. Verify (0x800F) asks the pump whether its stored record " +
                    "matches the app's; it shows a match/mismatch, never a pretend read.",
                style = MaterialTheme.typography.bodySmall,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { vm.confirmSettings() }) { Text("Check pump vs app") }
                OutlinedButton(onClick = { vm.readSettingsFromLog() }) { Text("Read from log") }
            }
            settingsCheck?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            OutlinedButton(onClick = { onNavigate(Routes.SETTINGS) }, modifier = Modifier.fillMaxWidth()) {
                Text("Open therapy settings editor")
            }
        }

        SectionCard(title = "Patterns (48 half-hour slots)") {
            Text("Edit the pump's per-time-of-day patterns. Basal uses setBasalPattern (0x8019).", style = MaterialTheme.typography.bodySmall)
            SettingsStore.PatternKind.entries.forEach { kind ->
                OutlinedButton(onClick = { onNavigate(Routes.pattern(kind.name)) }, modifier = Modifier.fillMaxWidth()) {
                    Text("${kind.label}  ·  ${kind.unit}")
                }
            }
        }

        result?.let {
            SectionCard(title = "Last result") { Text(it, style = MaterialTheme.typography.bodySmall) }
        }
    }
}
