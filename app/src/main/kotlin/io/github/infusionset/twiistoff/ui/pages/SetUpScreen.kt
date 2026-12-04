package io.github.infusionset.twiistoff.ui.pages

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.infusionset.twiistoff.MainViewModel
import io.github.infusionset.twiistoff.protocol.ProtocolStatus
import io.github.infusionset.twiistoff.pump.PairingFlow
import io.github.infusionset.twiistoff.pump.PairingFlow.StepId
import io.github.infusionset.twiistoff.pump.PairingFlow.StepState
import io.github.infusionset.twiistoff.pump.RecoveryWizards
import io.github.infusionset.twiistoff.ui.components.BenchConfirmSheet
import io.github.infusionset.twiistoff.ui.components.MetricRow
import io.github.infusionset.twiistoff.ui.components.SectionCard
import io.github.infusionset.twiistoff.ui.components.StopButton
import io.github.infusionset.twiistoff.ui.nav.Routes
import kotlinx.coroutines.delay

/**
 * Cassette set-up wizard: every step of putting a cassette on, in order, on one page.
 *
 * Attach (self-test) → Fill (declare the volume) → Prime (DROPS - STOP) → Prime complete (only at priming
 * state 3) → Configure pump (all 20 settings) → Verify → Start basal (chosen rate) → optional cannula fill.
 *
 * The steps come from [PairingFlow] through the shared [io.github.infusionset.twiistoff.pump.SetupRunner], the same
 * stage machine and gates as the `/setup/...` REST routes. Each step reads the pump's own state, so the
 * page opens on the step the pump is actually at (after an app restart, a re-arm or a pairing).
 */
@Composable
fun SetUpScreen(vm: MainViewModel, onNavigate: (String) -> Unit) {
    val s by vm.pumpState.collectAsState()
    val progress by vm.setupProgress.collectAsState()
    val result by vm.pumpResult.collectAsState()
    val settings by vm.pumpSettings.collectAsState()
    @Suppress("UNUSED_VARIABLE") val tick by vm.setupTick.collectAsState()

    LaunchedEffect(Unit) {
        while (true) {
            vm.setupPoll()
            delay(2_000)
        }
    }

    val input = vm.setupInput()
    val plan = PairingFlow.plan(input)
    val wizardSteps = listOf(
        StepId.SELF_CHECK, StepId.DECLARE_FILL, StepId.PRIME, StepId.STOP_PRIME,
        StepId.CONFIGURE, StepId.START_BASAL, StepId.CANNULA_FILL,
    )
    val current = wizardSteps.firstOrNull { id ->
        val st = plan.stateOf(id)
        !plan.stepOf(id).optional && (st == StepState.NEXT || st == StepState.BLOCKED)
    }

    var confirm by remember { mutableStateOf<Pair<String, () -> Unit>?>(null) }
    var fillText by remember { mutableStateOf("300") }
    var rateText by remember(settings) {
        mutableStateOf(settings.basal.distinct().singleOrNull()?.let { "%.2f".format(it / 100.0) } ?: "")
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Cassette set-up", style = MaterialTheme.typography.headlineSmall)

        // ---- Starting point -------------------------------------------------------------------
        SectionCard(title = "Where the pump is now") {
            MetricRow("Pump state", s.pumpState?.let { ProtocolStatus.describePumpState(it) })
            MetricRow("Configuration", s.configurationState?.let { if (it == 0x1FFFL) "configured (0x1FFF)" else "0x%04X (not configured)".format(it) })
            MetricRow("Reservoir", s.cassetteVolumeUe2?.let { "%.2f U".format(it / 100.0) })
            MetricRow("Basal", s.basalRateUe2?.let { "%.2f U/h".format(it / 100.0) })
            if (!s.armed) {
                Text("Not armed. Connect and arm first.", color = MaterialTheme.colorScheme.error)
                OutlinedButton(onClick = { onNavigate(Routes.CONNECT) }, modifier = Modifier.fillMaxWidth()) { Text("Open Connect") }
            }
            val primed = input.primeDoneBit
            if (s.armed && primed && !input.newCassette) {
                Text(
                    "This cassette is set up. To put on a NEW cassette: suspend delivery, start a cassette change, " +
                        "remove the old cassette and change the battery (the pump restarts), then attach the new one " +
                        "here. A pump with no cassette, or one just paired, starts at Attach below.",
                    style = MaterialTheme.typography.bodySmall,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if ((s.basalRateUe2 ?: 0) > 0) {
                        OutlinedButton(onClick = { vm.stopBasal() }) { Text("Suspend delivery") }
                    }
                    OutlinedButton(onClick = {
                        confirm = "Start a cassette change (cassetteChange 0x8804)" to {
                            vm.cassetteChange()
                            onNavigate(Routes.recovery(RecoveryWizards.Kind.CHANGE_MODE.name))
                        }
                    }) { Text("Change cassette…") }
                }
            } else if (s.armed && !input.newCassette && !primed) {
                OutlinedButton(onClick = { vm.beginNewCassette() }, modifier = Modifier.fillMaxWidth()) {
                    Text("Start a new-cassette set-up")
                }
            }
            if (input.newCassette) {
                Text("New-cassette set-up in progress: fill and prime are needed.", fontWeight = FontWeight.Medium)
            }
        }

        // ---- Steps -------------------------------------------------------------------------------
        wizardSteps.forEachIndexed { index, id ->
            val step = plan.stepOf(id)
            val isCurrent = id == current
            val container = when {
                isCurrent -> MaterialTheme.colorScheme.primaryContainer
                step.state == StepState.DONE -> MaterialTheme.colorScheme.surfaceContainerHigh
                else -> null
            }
            val mark = when (step.state) {
                StepState.DONE -> "✓"
                StepState.BLOCKED -> "!"
                StepState.NEXT -> "→"
                StepState.TODO -> "·"
            }
            SectionCard(title = "$mark ${index + 1}. ${step.title}", container = container) {
                Text(step.detail, style = MaterialTheme.typography.bodySmall)
                when (id) {
                    StepId.SELF_CHECK -> {
                        MetricRow("Self-test", s.selfTestPercent?.let { "$it%" })
                    }
                    StepId.DECLARE_FILL -> if (isCurrent || step.state == StepState.NEXT) {
                        OutlinedTextField(
                            value = fillText,
                            onValueChange = { fillText = it },
                            label = { Text("Fill volume") },
                            suffix = { Text("U") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        val ue2 = fillText.toDoubleOrNull()?.let { Math.round(it * 100).toInt() }
                        Text(
                            ue2?.let { "The pump will show %.2f U (10 U less than declared).".format((it - PairingFlow.FILL_DISPLAY_OFFSET_UE2).coerceAtLeast(0) / 100.0) }
                                ?: "Enter the volume you filled, in units.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Button(
                            onClick = { if (ue2 != null) confirm = "Declare fill %.2f U (resetPrime 0x8903 + 0x8003)".format(ue2 / 100.0) to { vm.setupFill(ue2) } },
                            enabled = ue2 != null && ue2 in 1..30000,
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text("Declare fill") }
                    }
                    StepId.PRIME -> {
                        val priming = PairingFlow.primingActiveForDisplay(s.primingStatus)
                        if (!priming && (isCurrent || vm.setupGate(PairingFlow.Action.PRIME).let { it.allowed && !it.alreadyDone })) {
                            Button(
                                onClick = { confirm = "Start prime (startCassettePrime 0x8900)" to { vm.setupPrime() } },
                                modifier = Modifier.fillMaxWidth(),
                            ) { Text(if (input.primingStopped) "Prime more" else "Start prime") }
                        }
                    }
                    StepId.STOP_PRIME -> {
                        val priming = PairingFlow.primingActiveForDisplay(s.primingStatus)
                        if (priming || isCurrent) {
                            Text(
                                "%.2f U".format((s.primeVolumeUe2 ?: 0) / 100.0),
                                fontSize = 40.sp,
                                fontWeight = FontWeight.Bold,
                            )
                            Text(
                                "primed · " + (s.primingStatus?.let { ProtocolStatus.PRIMING_STATUS.getOrElse(it) { "state $it" } } ?: "priming state not reported"),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        if (priming) {
                            Button(
                                onClick = { vm.setupStopPrime() },
                                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                                modifier = Modifier.fillMaxWidth().height(96.dp),
                            ) { Text("DROPS — STOP", fontSize = 28.sp, fontWeight = FontWeight.Bold) }
                        } else if (step.state != StepState.DONE && input.primeStartedOrDone) {
                            val gate = vm.setupGate(PairingFlow.Action.PRIME_COMPLETE)
                            Button(
                                onClick = { vm.setupPrimeComplete() },
                                enabled = gate.allowed && !gate.alreadyDone,
                                modifier = Modifier.fillMaxWidth(),
                            ) { Text("Drops formed: prime complete") }
                            if (!gate.allowed) Text(gate.reason, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                            OutlinedButton(
                                onClick = { confirm = "Prime more (startCassettePrime 0x8900)" to { vm.setupPrime() } },
                                modifier = Modifier.fillMaxWidth(),
                            ) { Text("No drops yet: prime more") }
                        }
                    }
                    StepId.CONFIGURE -> {
                        MetricRow("configurationState", s.configurationState?.let { "0x%04X".format(it) })
                        if (step.state != StepState.DONE || isCurrent) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(onClick = { vm.configurePump() }, enabled = s.armed) { Text("Configure pump") }
                                OutlinedButton(onClick = { onNavigate(Routes.SETTINGS) }) { Text("Review settings") }
                            }
                        }
                        ConfigureReport(progress.configureReport)
                    }
                    StepId.START_BASAL -> {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = { vm.verifySettings() }, enabled = s.armed) { Text("Verify") }
                            Text(
                                when (progress.lastVerifyMatch) {
                                    true -> "verify 01"
                                    false -> "verify 00 (settings differ)"
                                    null -> "not verified yet"
                                },
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        if (step.state != StepState.DONE) {
                            OutlinedTextField(
                                value = rateText,
                                onValueChange = { rateText = it },
                                label = { Text("Basal rate") },
                                suffix = { Text("U/h") },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                                modifier = Modifier.fillMaxWidth(),
                            )
                            val rate = rateText.toDoubleOrNull()?.let { Math.round(it * 100).toInt() }
                            val flatSame = rate != null && settings.basal.all { it == rate }
                            Text(
                                when {
                                    rate == null -> "Basal pattern: " + settings.describe(io.github.infusionset.twiistoff.pump.PumpSettings.Setting.BASAL_PATTERN)
                                    flatSame -> "Matches the stored basal pattern."
                                    else -> "Starting at %.2f U/h sets the basal pattern to %.2f U/h all day first (one settings write).".format(rate / 100.0, rate / 100.0)
                                },
                                style = MaterialTheme.typography.bodySmall,
                            )
                            Button(
                                onClick = {
                                    confirm = (if (rate == null) "Verify + start basal (stored pattern)" else "Verify + start basal at %.2f U/h".format(rate / 100.0)) to {
                                        vm.setupBasalAt(rate, setPattern = rate != null && !flatSame)
                                    }
                                },
                                enabled = step.state == StepState.NEXT,
                                modifier = Modifier.fillMaxWidth(),
                            ) { Text("Start basal") }
                        }
                    }
                    StepId.CANNULA_FILL -> if (plan.stateOf(StepId.START_BASAL) == StepState.DONE && step.state != StepState.DONE) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = { confirm = "Fill cannula 0.70 U (0x820A)" to { vm.setupCannulaFill() } }) { Text("Fill cannula 0.70 U") }
                            OutlinedButton(onClick = { vm.setupSkipCannulaFill() }) { Text("Skip") }
                        }
                        StopButton("STOP CANNULA FILL (0x8202)") { vm.setupStopCannulaFill() }
                    }
                    else -> Unit
                }
            }
        }

        if (plan.stateOf(StepId.START_BASAL) == StepState.DONE) {
            SectionCard(title = "Done", container = MaterialTheme.colorScheme.tertiaryContainer) {
                Text("Set-up complete: confirm the basal rate and reservoir in the next status (Monitor).")
            }
        }

        progress.lastResult?.let {
            SectionCard(title = "Last step") {
                Text("${progress.lastAction ?: ""} (${progress.lastSource ?: ""}): $it", style = MaterialTheme.typography.bodySmall)
            }
        }
        result?.let { SectionCard(title = "Last result") { Text(it, style = MaterialTheme.typography.bodySmall) } }
    }

    confirm?.let { (action, run) ->
        BenchConfirmSheet(action = action, onConfirm = { confirm = null; run() }, onDismiss = { confirm = null })
    }
}

/** Which settings writes the pump accepted (Configure, or a settings edit). */
@Composable
fun ConfigureReport(report: List<io.github.infusionset.twiistoff.pump.SettingWriteResult>) {
    if (report.isEmpty()) return
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            "${report.count { it.accepted }}/${report.size} writes accepted",
            style = MaterialTheme.typography.labelLarge,
        )
        report.forEach { r ->
            Text(
                (if (r.accepted) "✓ " else "✗ ") + r.setting.title + " (0x%04X): ".format(r.setting.opcode) + r.outcome,
                style = MaterialTheme.typography.bodySmall,
                color = if (r.accepted) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error,
            )
        }
    }
}
