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
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.github.infusionset.twiistoff.MainViewModel
import io.github.infusionset.twiistoff.ui.components.BenchConfirmSheet
import io.github.infusionset.twiistoff.ui.components.GatedActionButton
import io.github.infusionset.twiistoff.ui.components.MetricRow
import io.github.infusionset.twiistoff.ui.components.SectionCard
import io.github.infusionset.twiistoff.ui.components.StopButton
import io.github.infusionset.twiistoff.ui.safety.SafetyGate
import kotlin.math.roundToInt

/**
 * Adjust: temporary basal (set / cancel), suspend / resume basal, and the pump's closed loop on/off.
 * Delivery-start actions are gated by [SafetyGate]; the stop/cancel actions are always available.
 */
@Composable
fun AdjustScreen(vm: MainViewModel) {
    val status by vm.status.collectAsState()
    val s by vm.pumpState.collectAsState()
    val tempResult by vm.tempBasalResult.collectAsState()
    val result by vm.pumpResult.collectAsState()

    var rate by remember { mutableStateOf("0.50") }
    var percentMode by remember { mutableStateOf(false) }
    var loopWarning by remember { mutableStateOf(false) }
    var minutes by remember { mutableStateOf("60") }
    var confirmTemp by remember { mutableStateOf(false) }
    var confirmResume by remember { mutableStateOf(false) }

    val rateUph = rate.toDoubleOrNull()
    val mins = minutes.toIntOrNull()
    val tempProblem = when {
        rateUph == null -> "Enter a rate"
        percentMode && (rateUph != Math.floor(rateUph) || rateUph < 0 || rateUph > 200) -> "Percent must be a whole number 0-200 %"
        !percentMode && rateUph != 0.0 && (rateUph < 0.10 || rateUph > 22.0) -> "Rate must be 0 or 0.10–22.00 U/h"
        mins == null || mins < 30 || mins > 1440 -> "Duration must be 30–1440 minutes"
        else -> null
    }
    // Periodic tick so the stale-status gate re-evaluates even if the pump stops pushing status.
    var tick by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) { while (true) { kotlinx.coroutines.delay(2000); tick++ } }
    val gate = remember(status, s, tempProblem, tick) { SafetyGate.evaluate(status, s, tempProblem, io.github.infusionset.twiistoff.pump.PumpConditions.CommandClass.TEMP_BASAL) }
    val resumeGate = remember(status, s, tick) { SafetyGate.evaluate(status, s, null, io.github.infusionset.twiistoff.pump.PumpConditions.CommandClass.START_BASAL) }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Adjust", style = MaterialTheme.typography.headlineSmall)

        SectionCard(title = "Temporary basal") {
            MetricRow("Current basal", s.basalRateUe2?.let { "%.2f U/h".format(it / 100.0) })
            if (s.tempBasalActive) {
                MetricRow("Temp active", "%d min left".format(s.tempBasalDurationRemainingMin ?: 0))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                androidx.compose.material3.FilterChip(selected = !percentMode, onClick = { percentMode = false; rate = "0.50" }, label = { Text("U/h (0x8102)") })
                androidx.compose.material3.FilterChip(selected = percentMode, onClick = { percentMode = true; rate = "50" }, label = { Text("% of pattern (0x8101)") })
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = rate, onValueChange = { rate = it }, label = { Text(if (percentMode) "% (0-200)" else "U/h") },
                    singleLine = true, modifier = Modifier.weight(1f),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                )
                OutlinedTextField(
                    value = minutes, onValueChange = { minutes = it }, label = { Text("minutes") },
                    singleLine = true, modifier = Modifier.weight(1f),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                )
            }
            GatedActionButton(if (percentMode) "Start Temporary Basal (0x8101)" else "Start Temporary Basal (0x8102)", gate) { confirmTemp = true }
            StopButton("Cancel Temporary Basal (0x8104)") { vm.cancelTempBasal() }
            tempResult?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        }

        SectionCard(title = "Suspend / Resume basal") {
            Text(
                "Suspend sends stopBasal (0x8103). Resume verifies the therapy record (0x800F) then starts " +
                    "basal (0x8100) with the app's 42-byte record.",
                style = MaterialTheme.typography.bodySmall,
            )
            StopButton("Suspend Insulin Delivery (0x8103)") { vm.stopBasal() }
            GatedActionButton("Resume basal (verify + start)", resumeGate) { confirmResume = true }
        }

        SectionCard(title = "Closed loop") {
            MetricRow("Loop", s.closedLoopEnabled?.let { if (it) "ENABLED" else "off" })
            Text(
                "With the loop ENABLED the pump doses on its own, even with no CGM attached, and every manual " +
                    "delivery is blocked. Keep it off. The toggle writes the stored setting (0x8009).",
                style = MaterialTheme.typography.bodySmall,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { vm.applySettings(vm.pumpSettings.value.copy(closedLoop = false)) }) { Text("Loop OFF") }
                OutlinedButton(onClick = { loopWarning = true }) { Text("Loop ON…") }
            }
        }

        result?.let {
            SectionCard(title = "Last result") {
                Text(it, style = MaterialTheme.typography.bodySmall)
            }
        }
    }

    if (confirmTemp && rateUph != null && mins != null && tempProblem == null) {
        BenchConfirmSheet(
            action = if (percentMode) "Temp basal %d %% for %d min".format(rateUph.roundToInt(), mins) else "Temp basal %.2f U/h for %d min".format(rateUph, mins),
            onConfirm = {
                confirmTemp = false
                if (percentMode) vm.setTempBasalPercent(rateUph.roundToInt(), mins) else vm.setTempBasal((rateUph * 100).roundToInt(), mins)
            },
            onDismiss = { confirmTemp = false },
        )
    }

    if (loopWarning) {
        BenchConfirmSheet(
            action = "Turn the pump's closed loop ON (setClosedLoop 0x8009 = 01)",
            detail = "The pump will dose insulin by itself, even with NO CGM attached, and can set a high basal rate " +
                "from calculator BG and carbs alone. Every other delivery control stays blocked while it is on.",
            onConfirm = {
                loopWarning = false
                vm.applySettings(vm.pumpSettings.value.copy(closedLoop = true))
            },
            onDismiss = { loopWarning = false },
        )
    }

    if (confirmResume) {
        BenchConfirmSheet(
            action = "Resume basal (verify 0x800F + startBasal 0x8100)",
            onConfirm = {
                confirmResume = false
                // One serialised coroutine: verify (0x800F) then startBasal (0x8100) with the 42-byte record.
                vm.resumeBasal()
            },
            onDismiss = { confirmResume = false },
        )
    }
}
