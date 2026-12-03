package com.applehat.twiistoff.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.applehat.twiistoff.MainViewModel
import com.applehat.twiistoff.protocol.RawCommand
import com.applehat.twiistoff.protocol.RawWireBytes

/**
 * Dev -> Raw: two developer capabilities that only existed as `tools/scratch` scripts before.
 *
 *  1. **Raw command**: any opcode + payload through the sealed channel, with an explicit
 *     Simple/Therapy/Auto prefix policy, a `pump/ready` precondition and a confirmation for
 *     delivery-range opcodes. Backed by the same paths as `/pump/command` and
 *     `/pump/command-token`.
 *  2. **Transport experiment**: write PRE-SEALED wire bytes verbatim to `e5332018` (counter replay /
 *     forge experiments from [replay_bench.ps1] and the forge_* scripts), decoded for the log when
 *     the current session keys can open it.
 */
@Composable
fun RawCommandPanel(vm: MainViewModel) {
    val status by vm.status.collectAsState()
    val pumpState by vm.pumpState.collectAsState()
    val result by vm.rawResult.collectAsState()
    val readiness by vm.rawReadiness.collectAsState()
    val busy by vm.devBusy.collectAsState()

    var opcodeText by remember { mutableStateOf("0310") }
    var payloadText by remember { mutableStateOf("") }
    var mode by remember { mutableStateOf(RawCommand.PrefixMode.AUTO) }
    var confirmSend by remember { mutableStateOf(false) }
    var wireText by remember { mutableStateOf("") }
    var confirmWire by remember { mutableStateOf(false) }

    val opcode = opcodeText.trim().removePrefix("0x").removePrefix("0X").toIntOrNull(16)
    val effective = opcode?.let { RawCommand.effectiveMode(it, mode) }
    val delivery = opcode?.let { RawCommand.isDeliveryRange(it) } == true
    val armed = pumpState.armed

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Raw command", style = MaterialTheme.typography.titleMedium)
                Text(
                    "Sends opcode + payload through the sealed command channel. Simple commands carry " +
                        "fields only; Therapy commands are prefixed with the running therapy number. " +
                        "Auto picks the family from the opcode (0x0310/0x0502/0x800F/0x8305/0x830F/0x8701 " +
                        "and everything below 0x8000 are Simple; the rest is Therapy).",
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    "session: ${if (armed) "armed" else "NOT armed - arm on the Pump tab"}   " +
                        "token: ${"0x%04X".format(pumpState.statusToken ?: 0)}   " +
                        "mtu: ${status.mtu ?: "-"}",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }

        OutlinedTextField(
            value = opcodeText,
            onValueChange = { opcodeText = it },
            label = { Text("opcode hex (e.g. 0310, 800F, 800B)") },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            isError = opcode == null,
            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
        )
        OutlinedTextField(
            value = payloadText,
            onValueChange = { payloadText = it },
            label = { Text("payload hex, fields only (prefix added by the mode)") },
            modifier = Modifier.fillMaxWidth(),
            minLines = 2,
            maxLines = 4,
            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            RawCommand.PrefixMode.entries.forEach { m ->
                FilterChip(
                    selected = mode == m,
                    onClick = { mode = m },
                    label = { Text(m.label) },
                )
            }
        }
        Text(
            "effective family: ${effective?.wire ?: "?"}   " +
                "opcode: ${opcode?.let { RawCommand.describe(it) } ?: "invalid"}   " +
                (if (delivery) "DELIVERY RANGE - extra confirm required" else "read/settings range"),
            style = MaterialTheme.typography.bodySmall,
            color = if (delivery) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { vm.refreshReadiness() }, enabled = armed) { Text("Check pump/ready") }
            Button(
                onClick = {
                    if (delivery) {
                        vm.refreshReadiness()
                        confirmSend = true
                    } else {
                        vm.runRawCommand(opcode!!, payloadText, mode.wire)
                    }
                },
                enabled = opcode != null && armed && !busy,
            ) { Text(if (delivery) "Send (confirm)..." else "Send") }
        }
        Text(
            "pump/ready: ${readiness ?: "not checked"}",
            style = MaterialTheme.typography.bodySmall,
            color = if (readiness?.startsWith("NOT READY") == true) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
        )

        result?.let {
            Text("Result", style = MaterialTheme.typography.titleSmall)
            Text(
                it,
                fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.fillMaxWidth().padding(8.dp),
            )
        }

        Card(
            Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
        ) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Transport experiment - pre-sealed wire bytes", style = MaterialTheme.typography.titleMedium)
                Text(
                    "Writes already-sealed bytes (LE64(packet) || AES-CCM(frame)) VERBATIM to " +
                        "${RawWireBytes.COMMAND_CHARACTERISTIC}. Nothing is re-sealed, so this reproduces " +
                        "replay_bench / forge counter experiments from the phone. The bytes are decoded with " +
                        "the current session keys when possible, only to report the opcode. Max " +
                        "${RawWireBytes.MAX_BYTES} bytes. Requires an armed session.",
                    style = MaterialTheme.typography.bodySmall,
                )
                OutlinedTextField(
                    value = wireText,
                    onValueChange = { wireText = it },
                    label = { Text("sealed wire bytes (hex)") },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 3,
                    maxLines = 6,
                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                )
                val wireBytes = RawWireBytes.parse(wireText)
                Text(
                    "bytes: ${wireBytes?.size ?: "-"}${RawWireBytes.rejectReason(wireBytes)?.let { " - " + it } ?: ""}",
                    style = MaterialTheme.typography.bodySmall,
                    color = if (RawWireBytes.rejectReason(wireBytes) != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                )
                Button(
                    onClick = { confirmWire = true },
                    enabled = wireBytes != null && RawWireBytes.rejectReason(wireBytes) == null && armed && !busy,
                ) { Text("Send wire bytes (confirm)...") }
                Text(
                    "The packet counter is NOT advanced by a replayed/future counter, so the live chain is " +
                        "not moved by an experiment. Reset the session (Reconnect + Arm) to get back to normal traffic.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }

    if (confirmSend && opcode != null) {
        AlertDialog(
            onDismissRequest = { confirmSend = false },
            title = { Text("Send delivery-range command?") },
            text = {
                Text(
                    (RawCommand.deliveryWarning(opcode) ?: "") + "\n\n" +
                        "opcode: ${RawCommand.describe(opcode)}\n" +
                        "family: ${effective?.wire}\n" +
                        "payload: ${if (payloadText.isBlank()) "<empty>" else payloadText}\n\n" +
                        "pump/ready: ${readiness ?: "not checked"}\n\n" +
                        "Bench pump only - never a pump connected to a person.",
                )
            },
            confirmButton = {
                Button(onClick = {
                    confirmSend = false
                    vm.runRawCommand(opcode, payloadText, mode.wire)
                }) { Text("Pump is on the bench. Send.") }
            },
            dismissButton = { TextButton(onClick = { confirmSend = false }) { Text("Cancel") } },
        )
    }

    if (confirmWire) {
        AlertDialog(
            onDismissRequest = { confirmWire = false },
            title = { Text("Write pre-sealed bytes?") },
            text = {
                val bytes = RawWireBytes.parse(wireText)
                Text(
                    "Writes ${bytes?.size ?: "?"} bytes VERBATIM to ${RawWireBytes.COMMAND_CHARACTERISTIC}. " +
                        "These are not generated by the app: they carry whatever opcode they were sealed " +
                        "with, so this can command the pump.\n\n" +
                        "Bench pump only - never a pump connected to a person.",
                )
            },
            confirmButton = {
                Button(onClick = {
                    confirmWire = false
                    vm.runRawWire(wireText)
                }) { Text("Pump is on the bench. Write.") }
            },
            dismissButton = { TextButton(onClick = { confirmWire = false }) { Text("Cancel") } },
        )
    }
}
