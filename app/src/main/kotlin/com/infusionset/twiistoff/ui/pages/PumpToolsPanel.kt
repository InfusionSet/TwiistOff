package com.infusionset.twiistoff.ui.pages

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.infusionset.twiistoff.MainViewModel
import com.infusionset.twiistoff.protocol.ProtocolStatus
import com.infusionset.twiistoff.pump.PumpConditions
import com.infusionset.twiistoff.pump.RisGate
import com.infusionset.twiistoff.ui.components.BenchConfirmSheet
import com.infusionset.twiistoff.ui.components.MetricRow
import com.infusionset.twiistoff.ui.components.SectionCard

/**
 * Advanced / Bench → Pump tools: the REST bridge's pump actions that have no everyday page, each one
 * through the same [com.infusionset.twiistoff.pump.SetupRunner] / [com.infusionset.twiistoff.pump.PumpLink] call
 * as its route. Session details (`GET /pump/state`), re-arm, alarm reset, silence, clear alerts and
 * notices, the change commands, a therapy command with an explicit therapy number, and the observation
 * log (`GET /pump/observed`, `POST /pump/observed/clear`).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PumpToolsPanel(vm: MainViewModel) {
    val s by vm.pumpState.collectAsState()
    val result by vm.pumpResult.collectAsState()
    val observed by vm.pumpLink.observer.snapshot.collectAsState()
    var confirm by remember { mutableStateOf<Pair<String, () -> Unit>?>(null) }
    var alertMask by remember { mutableStateOf("") }
    var noticeMask by remember { mutableStateOf("") }
    var opcode by remember { mutableStateOf("") }
    var value by remember { mutableStateOf("") }
    var number by remember { mutableStateOf("") }
    var calcUnits by remember { mutableStateOf("0.10") }
    var calcBg by remember { mutableStateOf("") }
    var calcCarbs by remember { mutableStateOf("") }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        SectionCard(title = "Session (GET /pump/state)") {
            MetricRow("Armed", s.armed.toString())
            MetricRow("Command path", s.commandPath.label)
            MetricRow("Last restart", s.lastReboot)
            MetricRow("Last therapy outcome", s.lastTherapyOutcome)
            MetricRow("Commands / responses", "${s.commands} / ${s.responses}")
            MetricRow("Therapy number", "0x%04X".format(vm.pumpLink.currentToken()))
            MetricRow("Last payload sent", s.lastPayloadSent)
            MetricRow(
                "Pump firmware (RIS messages / events)",
                RisGate.pair(s.risMessagesVersion, s.risEventsVersion) + (s.risOperatingMode?.let { if (it == 1) ", application" else ", bootloader" } ?: "") +
                    (s.firmwareWarning?.let { " - $it" } ?: ""),
            )
            MetricRow("Pump audio (byte 91)", PumpConditions.audioText(s.notificationAudioBitField))
            MetricRow("Alarm reset available (byte 90)", s.alarmResetSupported?.toString())
            MetricRow("resetCount", s.resetCount?.toString())
            MetricRow("Pump state", s.pumpState?.let { ProtocolStatus.describePumpState(it) })
            OutlinedButton(onClick = { vm.rearm() }) { Text("Re-arm with the stored key (same link)") }
        }

        SectionCard(title = "Alarms, alerts, notices") {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedButton(onClick = { confirm = "alarmReset 0x0D00 (the pump restarts)" to { vm.alarmReset() } }) { Text("Alarm reset") }
                OutlinedButton(onClick = { vm.silenceAlarms() }) { Text("Silence alarms (0x0700)") }
            }
            Text(
                "Silence sends the therapy number only; its effect is read from byte 91. Not yet sent on the bench.",
                style = MaterialTheme.typography.bodySmall,
            )
            OutlinedTextField(alertMask, { alertMask = it }, label = { Text("Alert mask (hex u16, e.g. 0001)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedButton(onClick = { alertMask.toIntOrNull(16)?.let { vm.clearAlert(it) } }) { Text("Clear alert (0x0400)") }
            OutlinedTextField(noticeMask, { noticeMask = it }, label = { Text("Notice mask (hex u16)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedButton(onClick = { noticeMask.toIntOrNull(16)?.let { vm.clearNotice(it) } }) { Text("Clear notice (0x0402)") }
        }

        SectionCard(title = "Change commands") {
            Text(
                "Used by the battery-change and cassette-change wizards; here on their own. Both are refused while basal runs.",
                style = MaterialTheme.typography.bodySmall,
            )
            val batteryRefusal = com.infusionset.twiistoff.pump.SetupRunner.batteryChangeRefusal(s.risMessagesVersion)
            batteryRefusal?.let { Text("Battery change not offered: $it.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { confirm = "batteryChange 0x8805" to { vm.batteryChange() } }, enabled = batteryRefusal == null) { Text("Battery change (0x8805)") }
                OutlinedButton(onClick = { confirm = "cassetteChange 0x8804" to { vm.cassetteChange() } }) { Text("Cassette change (0x8804)") }
            }
        }

        SectionCard(title = "Calculator bolus with BG / carbs (bench)", container = MaterialTheme.colorScheme.errorContainer) {
            Text(
                "0x8400 with a BG, or 0x8401 when carbs are given, sent once. The pump records the BG / meal and sets the " +
                    "History category (BG only 3, carbs only 2, both 4). These entries also feed the pump's own loop: " +
                    "keep the loop OFF. Use tiny amounts on saline.",
                style = MaterialTheme.typography.bodySmall,
            )
            OutlinedTextField(calcUnits, { calcUnits = it }, label = { Text("Amount (U)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(calcBg, { calcBg = it }, label = { Text("BG (mg/dL, optional)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(calcCarbs, { calcCarbs = it }, label = { Text("Carbs (g, optional)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            val cu = calcUnits.toDoubleOrNull()?.let { Math.round(it * 100).toInt() }
            val cbg = calcBg.toDoubleOrNull()?.let { Math.round(it * 100).toInt() } ?: 0
            val cc = calcCarbs.toIntOrNull() ?: 0
            OutlinedButton(
                onClick = {
                    if (cu != null) confirm = "Calculator bolus %.2f U, BG %d, carbs %d g".format(cu / 100.0, cbg / 100, cc) to { vm.calculatorBolus(cu, cbg, cc) }
                },
                enabled = cu != null && cu > 0,
            ) { Text("Send once") }
        }

        SectionCard(title = "Therapy command with an explicit therapy number") {
            Text(
                "Sends once: therapyNumber(2) || value. Leave the number empty to use the session's. Use a NACK's next " +
                    "therapy number for a deliberate retry. Nothing is ever resent automatically.",
                style = MaterialTheme.typography.bodySmall,
            )
            OutlinedTextField(opcode, { opcode = it }, label = { Text("Opcode (hex)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(value, { value = it }, label = { Text("Value (hex, after the therapy number)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(number, { number = it }, label = { Text("Therapy number (hex, optional)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            val op = opcode.removePrefix("0x").toIntOrNull(16)
            OutlinedButton(
                onClick = {
                    if (op != null) confirm = "therapy command 0x%04X value %s".format(op, value.ifBlank { "<empty>" }) to {
                        vm.therapyCommand(op, value, number.removePrefix("0x").toIntOrNull(16))
                    }
                },
                enabled = op != null,
            ) { Text("Send once") }
        }

        SectionCard(title = "Observation log (GET /pump/observed)") {
            observed.channels.forEach { (ch, st) ->
                Text("$ch  ${st.count}×  last ${st.lastLength} B", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
            }
            observed.opcodes.forEach { (op, st) ->
                Text("0x%04X %s  %d×".format(op, ProtocolStatus.opcodeName(op), st.count), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
            }
            observed.events.takeLast(15).forEach { e ->
                Text("${e.kind} ${e.channel} ${e.note ?: ""}", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
            }
            OutlinedButton(onClick = { vm.clearObserved() }) { Text("Clear the observation log") }
        }

        result?.let { SectionCard(title = "Last result") { Text(it, style = MaterialTheme.typography.bodySmall) } }
    }

    confirm?.let { (action, go) ->
        BenchConfirmSheet(action = action, onConfirm = { confirm = null; go() }, onDismiss = { confirm = null })
    }
}
