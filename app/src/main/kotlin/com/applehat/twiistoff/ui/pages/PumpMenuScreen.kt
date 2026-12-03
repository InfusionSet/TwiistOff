package com.applehat.twiistoff.ui.pages

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.unit.dp
import com.applehat.twiistoff.MainViewModel
import com.applehat.twiistoff.ui.components.BenchConfirmSheet
import com.applehat.twiistoff.ui.components.MetricRow
import com.applehat.twiistoff.ui.components.SectionCard
import com.applehat.twiistoff.ui.components.StopButton
import com.applehat.twiistoff.ui.nav.Routes

/**
 * Pump Menu: the pump's maintenance actions — suspend/resume, fill cannula, change cassette,
 * change battery, and forget the pump — plus cassette/battery info. Delivery-affecting actions confirm
 * first; stops are one tap.
 */
@Composable
fun PumpMenuScreen(vm: MainViewModel, onNavigate: (String) -> Unit) {
    val s by vm.pumpState.collectAsState()
    val result by vm.pumpResult.collectAsState()

    var confirm by remember { mutableStateOf<Pair<String, () -> Unit>?>(null) }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Pump Menu", style = MaterialTheme.typography.headlineSmall)

        SectionCard(title = "Cassette & battery") {
            MetricRow("Reservoir", s.cassetteVolumeUe2?.let { "%.2f U".format(it / 100.0) })
            MetricRow("Insulin remaining", s.insulinRemainingPercent?.let { "$it%" })
            MetricRow("Battery", s.batteryPercent?.let { "$it%" })
        }

        SectionCard(title = "Delivery") {
            StopButton("Suspend Insulin Delivery (0x8103)") { vm.stopBasal() }
            OutlinedButton(
                onClick = { confirm = "Resume basal (verify 0x800F + startBasal 0x8100)" to { vm.resumeBasal() } },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Resume basal") }
        }

        SectionCard(title = "Fill cannula") {
            Text("startCannulaFill (0x820A, 0.70 U). Stop with 0x8202.", style = MaterialTheme.typography.bodySmall)
            OutlinedButton(
                onClick = { confirm = "Fill Cannula 0.70 U (0x820A)" to { vm.setupCannulaFill() } },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Fill Cannula 0.70 U") }
            StopButton("STOP CANNULA FILL (0x8202)") { vm.stopCannulaFill() }
        }

        SectionCard(title = "Cassette Change / Battery Change") {
            OutlinedButton(
                onClick = { confirm = "Start cassette change (0x8804)" to { vm.pumpCommand(0x8804, "66450FB6"); onNavigate(Routes.SETUP) } },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Cassette Change → Set Up") }
            OutlinedButton(
                onClick = { confirm = "Battery change (0x8805)" to { vm.pumpCommand(0x8805, "") } },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Battery Change") }
        }

        SectionCard(title = "Forget pump", container = MaterialTheme.colorScheme.errorContainer) {
            Text(
                "Removes the bond from this phone and resets the local session. The pump keeps its own state; " +
                    "re-pairing needs the label PIN.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onErrorContainer,
            )
            OutlinedButton(
                onClick = { confirm = "Forget pump (remove bond + reset session)" to { vm.forgetBond(); vm.disconnectPump() } },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Forget this pump") }
        }

        result?.let {
            SectionCard(title = "Last result") { Text(it, style = MaterialTheme.typography.bodySmall) }
        }
    }

    confirm?.let { (action, run) ->
        BenchConfirmSheet(
            action = action,
            onConfirm = { confirm = null; run() },
            onDismiss = { confirm = null },
        )
    }
}
