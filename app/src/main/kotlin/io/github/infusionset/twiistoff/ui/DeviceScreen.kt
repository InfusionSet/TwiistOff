package io.github.infusionset.twiistoff.ui

import android.bluetooth.BluetoothDevice
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.infusionset.twiistoff.MainViewModel
import io.github.infusionset.twiistoff.ble.BondManager
import io.github.infusionset.twiistoff.ble.GattCharacteristicModel
import io.github.infusionset.twiistoff.ble.WellKnownUuids
import io.github.infusionset.twiistoff.ble.LinkState

@Composable
fun DeviceScreen(vm: MainViewModel, export: ExportActions) {
    val status by vm.status.collectAsState()
    val gatt by vm.gatt.collectAsState()
    val subscribed by vm.subscribed.collectAsState()
    val target by vm.writeTarget.collectAsState()
    val lastResult by vm.lastResult.collectAsState()
    val bond by vm.bondState.collectAsState()
    val inApp by vm.inAppPasskey.collectAsState()
    var confirmForget by remember { mutableStateOf(false) }
    var rawFor by remember { mutableStateOf<GattCharacteristicModel?>(null) }

    LazyColumn(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Connection", style = MaterialTheme.typography.titleMedium)
                    Text("state: ${status.state}")
                    Text("device: ${status.name ?: "-"}  ${status.address ?: ""}")
                    Text("MTU: ${status.mtu ?: "default"}")
                    status.lastError?.let { Text("last error: $it", color = MaterialTheme.colorScheme.error) }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = vm::disconnect,
                            enabled = status.state != LinkState.DISCONNECTED,
                        ) { Text("Disconnect") }
                        OutlinedButton(
                            onClick = { vm.requestMtu() },
                            enabled = status.state == LinkState.CONNECTED,
                        ) { Text("Request MTU 247") }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = vm::reconnect,
                            enabled = status.address != null && status.state != LinkState.CONNECTING,
                        ) { Text("Reconnect") }
                        OutlinedButton(onClick = export.copyAll) { Text("Copy all") }
                        Button(onClick = export.share) { Text("Export") }
                    }
                    lastResult?.let { Text("last result: $it", style = MaterialTheme.typography.bodySmall) }
                }
            }
        }
        item {
            val connected = status.state == LinkState.CONNECTED
            Card(
                Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
            ) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Bonding", style = MaterialTheme.typography.titleMedium)
                    Text("bond state: ${bond?.let(BondManager::stateName) ?: "-"}")
                    Text(
                        "The pump bonds with LE Secure Connections Passkey Entry. Android asks for the 6-digit " +
                            "PIN printed on the pump label; that normally happens the first time you subscribe to a " +
                            "protected characteristic (the pump answers with 'insufficient authentication'). " +
                            "A pump bonded to another phone or the official app may refuse a second bond until it is unpaired there.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = vm::startBond,
                            enabled = connected && bond != BluetoothDevice.BOND_BONDED && bond != BluetoothDevice.BOND_BONDING,
                        ) { Text("Bond now") }
                        OutlinedButton(
                            onClick = { confirmForget = true },
                            enabled = status.address != null && bond == BluetoothDevice.BOND_BONDED,
                        ) { Text("Forget bond") }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Ask for PIN inside TwiistOff", modifier = Modifier.weight(1f))
                        Switch(checked = inApp, onCheckedChange = vm::setInAppPasskey)
                    }
                    if (!inApp) {
                        Text(
                            "Off: Android's own pairing dialog will ask for the PIN instead.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        }
        item {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("GATT explorer", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                OutlinedButton(onClick = vm::subscribeAll, enabled = gatt.isNotEmpty()) { Text("Subscribe all") }
            }
        }
        if (gatt.isEmpty()) {
            item { Text("No services. Connect to a device from the Scan tab.") }
        }
        items(gatt, key = { it.uuid.toString() + it.characteristics.size }) { svc ->
            val known = WellKnownUuids.isHighlighted(svc.uuid)
            Column(
                Modifier.fillMaxWidth().then(
                    if (known) {
                        Modifier.background(MaterialTheme.colorScheme.tertiaryContainer, MaterialTheme.shapes.medium).padding(8.dp)
                    } else {
                        Modifier
                    },
                ),
            ) {
                Text(
                    (if (known) "★ " else "") + (svc.name ?: "Service"),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = if (known) FontWeight.Bold else FontWeight.Normal,
                )
                Text(svc.uuid.toString(), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                svc.characteristics.forEach { c ->
                    CharacteristicRow(
                        c = c,
                        subscribed = c.key in subscribed,
                        isTarget = c.key == target,
                        onRead = { vm.read(c.key) },
                        onToggleNotify = { if (c.key in subscribed) vm.unsubscribe(c.key) else vm.subscribe(c.key) },
                        onTarget = { vm.selectWriteTarget(c) },
                        onRaw = { rawFor = c },
                    )
                }
                HorizontalDivider(Modifier.padding(top = 8.dp))
            }
        }
    }

    rawFor?.let { c -> RawWriteDialog(c, vm) { rawFor = null } }
    if (confirmForget) {
        AlertDialog(
            onDismissRequest = { confirmForget = false },
            title = { Text("Forget this bond?") },
            text = { Text("Android will delete its pairing keys for this pump. You will need to enter the PIN again to re-bond.") },
            confirmButton = { Button(onClick = { vm.forgetBond(); confirmForget = false }) { Text("Forget bond") } },
            dismissButton = { TextButton(onClick = { confirmForget = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun CharacteristicRow(
    c: GattCharacteristicModel,
    subscribed: Boolean,
    isTarget: Boolean,
    onRead: () -> Unit,
    onToggleNotify: () -> Unit,
    onTarget: () -> Unit,
    onRaw: () -> Unit,
) {
    Column(Modifier.fillMaxWidth().padding(start = 12.dp, top = 6.dp)) {
        Text(
            (if (WellKnownUuids.isHighlighted(c.uuid)) "★ " else "") + (c.name ?: "Characteristic"),
            style = MaterialTheme.typography.labelLarge,
            fontWeight = if (WellKnownUuids.isHighlighted(c.uuid)) FontWeight.Bold else FontWeight.Normal,
        )
        Text(c.uuid.toString(), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
        Text(c.propertyLabels(), style = MaterialTheme.typography.bodySmall)
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (c.canRead) TextButton(onClick = onRead) { Text("Read") }
            if (c.canNotify || c.canIndicate) {
                TextButton(onClick = onToggleNotify) { Text(if (subscribed) "Unsubscribe" else "Subscribe") }
            }
            if (c.canWrite || c.canWriteNoResponse) {
                TextButton(onClick = onRaw) { Text("Raw write") }
                TextButton(onClick = onTarget) { Text(if (isTarget) "Console target ✓" else "Use as console target") }
            }
        }
    }
}

@Composable
private fun RawWriteDialog(c: GattCharacteristicModel, vm: MainViewModel, onDismiss: () -> Unit) {
    var hex by remember { mutableStateOf("") }
    var withResponse by remember { mutableStateOf(!c.canWriteNoResponse || c.canWrite) }
    var confirming by remember { mutableStateOf(false) }

    if (confirming) {
        BenchConfirmDialog(
            action = "raw write to ${c.uuid}: $hex",
            onConfirm = { vm.writeRaw(c.key, hex, withResponse); confirming = false; onDismiss() },
            onDismiss = { confirming = false },
        )
        return
    }
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Raw write") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(c.uuid.toString(), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(
                    value = hex, onValueChange = { hex = it },
                    label = { Text("Hex bytes, e.g. 01 02 FF") },
                    modifier = Modifier.fillMaxWidth(),
                )
                if (c.canWrite && c.canWriteNoResponse) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = withResponse, onCheckedChange = { withResponse = it })
                        Text("Write with response")
                    }
                }
            }
        },
        confirmButton = { Button(onClick = { confirming = true }, enabled = hex.isNotBlank()) { Text("Review") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
