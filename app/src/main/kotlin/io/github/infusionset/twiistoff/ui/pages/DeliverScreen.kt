package io.github.infusionset.twiistoff.ui.pages

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.github.infusionset.twiistoff.MainViewModel
import io.github.infusionset.twiistoff.protocol.BolusPayload
import io.github.infusionset.twiistoff.ui.components.BenchConfirmSheet
import io.github.infusionset.twiistoff.ui.components.GatedActionButton
import io.github.infusionset.twiistoff.ui.components.MetricRow
import io.github.infusionset.twiistoff.ui.components.SectionCard
import io.github.infusionset.twiistoff.ui.components.StopButton
import io.github.infusionset.twiistoff.ui.safety.SafetyGate

/**
 * Deliver: a standard bolus (the verified 0x8400 path) and a prominent, always-available
 * Stop/Suspend. The deliver button is gated by [SafetyGate]; Stop and Suspend never are.
 */
@Composable
fun DeliverScreen(vm: MainViewModel) {
    val status by vm.status.collectAsState()
    val s by vm.pumpState.collectAsState()
    val result by vm.pumpResult.collectAsState()

    var units by remember { mutableStateOf("1.00") }
    var confirm by remember { mutableStateOf(false) }

    // Max bolus is a THERAPY SETTING (delivery-limits 0x800A / setMaxBolus 0x8006), not a constant.
    // Source it from what this app last wrote; read live so changing the setting reflects here.
    val maxBolusConfigured = vm.settings.maxBolusConfigured()
    val maxBolusUe2 = vm.settings.current().maxBolusUe2
    val maxBolusU = maxBolusUe2 / 100.0

    // The amount in 0.01 U steps, rounded half-up: what is checked, confirmed and sent is the same number.
    val amountUe2 = BolusPayload.unitsToUe2(units)
    val amount = amountUe2?.let { it / 100.0 }
    val amountProblem = when {
        amountUe2 == null -> "Enter a number of units"
        else -> BolusPayload.amountProblem(amountUe2, maxBolusUe2)
    }

    // Periodic tick so the stale-status gate re-evaluates even if the pump stops pushing status.
    var tick by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) { while (true) { kotlinx.coroutines.delay(2000); tick++ } }
    val gate = remember(status, s, amountProblem, tick) { SafetyGate.evaluate(status, s, amountProblem) }
    val bolusActive = SafetyGate.bolusActive(s)

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Deliver", style = MaterialTheme.typography.headlineSmall)

        // Always-available stops — one tap, no confirmation.
        SectionCard(title = "Stop / Suspend", container = MaterialTheme.colorScheme.surfaceContainerHighest) {
            Text("Always available. One tap, no confirmation.", style = MaterialTheme.typography.bodySmall)
            StopButton("STOP BOLUS (0x8200)") { vm.stopBolus() }
            StopButton("Suspend Insulin Delivery (0x8103)") { vm.stopBasal() }
        }

        if (bolusActive) {
            val delivered = (s.normalBolusDeliveredUe2 ?: 0)
            val requested = (s.normalBolusRequestedUe2 ?: 0)
            SectionCard(title = "Delivering") {
                MetricRow("Progress", "%.2f of %.2f U".format(delivered / 100.0, requested / 100.0), emphasis = true)
                LinearProgressIndicator(
                    progress = { if (requested > 0) delivered.toFloat() / requested else 0f },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        SectionCard(title = "Standard bolus") {
            if (maxBolusConfigured) {
                MetricRow("Max bolus", "%.2f U (what this app last wrote)".format(maxBolusU))
            } else {
                Text(
                    "Max bolus not set from this app — using a %.2f U safety cap. Set it in Set Up → therapy settings.".format(maxBolusU),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            OutlinedTextField(
                value = units,
                onValueChange = { units = it },
                label = { Text("Units") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                isError = amountProblem != null,
            )
            Text(
                "Sends performSimpleCorrectionBolusCalculator (0x8400); normalBolus_UE2 is the amount in " +
                    "0.01 U. Delivery progress is read from pumpStatus (offsets 52-57), not a local timer.",
                style = MaterialTheme.typography.bodySmall,
            )
            GatedActionButton("Deliver Bolus", gate, extraEnabled = !bolusActive) { confirm = true }
        }

        result?.let {
            SectionCard(title = "Last result") {
                Text(it, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
            }
        }
    }

    if (confirm && amount != null && amountUe2 != null) {
        BenchConfirmSheet(
            action = "Deliver %.2f U bolus (0x8400)".format(amount),
            detail = "The pump will deliver this amount. Bench / saline only.",
            onConfirm = {
                confirm = false
                vm.pumpCommand(0x8400, BolusPayload.buildUe2(amountUe2).joinToString("") { "%02X".format(it) })
            },
            onDismiss = { confirm = false },
        )
    }
}
