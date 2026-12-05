package com.infusionset.twiistoff.ui.pages

import android.Manifest
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.infusionset.twiistoff.ble.ScannedDevice
import androidx.core.content.ContextCompat
import com.infusionset.twiistoff.MainViewModel
import com.infusionset.twiistoff.ble.LinkState
import com.infusionset.twiistoff.ble.MtuPolicy
import com.infusionset.twiistoff.pump.PairingFlow
import com.infusionset.twiistoff.ui.PasskeyDialog
import com.infusionset.twiistoff.ui.components.MetricRow
import com.infusionset.twiistoff.ui.components.PillState
import com.infusionset.twiistoff.ui.components.SectionCard
import com.infusionset.twiistoff.ui.components.StatusPill

/**
 * The Connect page: one vertical list of gated blocks, one per pairing step, that confirms the whole
 * pump-control path. Drives everything through [MainViewModel]'s SetupRunner wrappers
 * (`setupScan`/`setupConnect`/`setupBond`/`setupArm` + the readback), so a script over the REST bridge
 * and this page can never disagree about ordering.
 *
 * Spine: Scan → Connect → Bond/PIN → MTU 247 → Registration/blob readback → Arm (LTSS) → Ready.
 */
@Composable
fun ConnectScreen(vm: MainViewModel, onNavigate: (String) -> Unit = {}) {
    val status by vm.status.collectAsState()
    val bond by vm.bondState.collectAsState()
    val pump by vm.pumpState.collectAsState()
    val progress by vm.setupProgress.collectAsState()
    val devices by vm.devices.collectAsState()
    val scanning by vm.scanning.collectAsState()
    val passkey by vm.passkeyRequest.collectAsState()
    val result by vm.pumpResult.collectAsState()
    val replacement by vm.replacementResult.collectAsState()
    val showAll by vm.showAll.collectAsState()
    val lastResult by vm.lastResult.collectAsState()

    val connected = status.state == LinkState.CONNECTED
    val bonded = bond == BluetoothDevice.BOND_BONDED
    val bonding = bond == BluetoothDevice.BOND_BONDING
    val mtuOk = (status.mtu ?: 0) >= MtuPolicy.REQUIRED
    val armed = pump.armed
    val statusSeen = pump.pumpState != null

    var ltss by remember { mutableStateOf(vm.storedLtss()) }

    // BLE runtime permissions (previously handled by the old Scan screen; folded in here).
    val ctx = LocalContext.current
    var granted by remember { mutableStateOf(hasBlePermissions(ctx)) }
    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        granted = hasBlePermissions(ctx)
        vm.refreshPermissions()
    }
    LaunchedEffect(Unit) { if (!granted) permLauncher.launch(requiredBlePermissions()) }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Connect", style = MaterialTheme.typography.headlineSmall)
        Text(
            "Each block unlocks the next. Work top to bottom. For a first pairing the pump must be physically reset into " +
                "pairing mode (cassette off, battery out/in) before it will advertise.",
            style = MaterialTheme.typography.bodySmall,
        )

        // Notifications, battery optimisation, alarms: what Android needs to keep the app working in the background.
        PermissionsMissingCard(vm, onNavigate)

        // 0 — PREVIOUS SESSION: the automatic reconnect + re-arm of the remembered pump.
        ReconnectPanel(vm)

        // 1 — SCAN
        ConnectBlock(
            n = 1,
            title = "Scan",
            what = "Find the pump: serial-shaped name and/or company ID 0x026B. Its address rotates.",
            pill = if (connected) PillState.Done else if (scanning) PillState.InProgress else PillState.Pending,
            pillText = if (connected) "connected" else if (scanning) "scanning" else "idle",
        ) {
            if (!granted) {
                Text("Bluetooth permission is required to scan and connect.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                Button(onClick = { permLauncher.launch(requiredBlePermissions()) }) { Text("Grant Bluetooth permission") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { vm.setupScan() }, enabled = !connected && granted) { Text(if (scanning) "Scanning…" else "Start scan") }
                OutlinedButton(onClick = { vm.stopScan() }, enabled = scanning) { Text("Stop") }
            }
            if (!connected) {
                val candidates = devices.count { it.isPumpCandidate }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "${devices.size} device(s), $candidates likely pump${if (candidates == 1) "" else "s"}" +
                            if (scanning) " · scanning…" else "",
                        style = MaterialTheme.typography.labelLarge,
                        modifier = Modifier.weight(1f),
                    )
                    Text(if (showAll) "All" else "Pumps only", style = MaterialTheme.typography.bodySmall)
                    Switch(checked = showAll, onCheckedChange = { vm.setShowAll(it) })
                }
                if (devices.isEmpty()) {
                    Text(
                        if (scanning) {
                            "Scanning… the pump advertises a serial-shaped name (e.g. 00000000M) and company " +
                                "ID 0x026B. Reset it into pairing mode (cassette off, battery out/in) if it does not appear."
                        } else {
                            "No devices yet. Tap Start scan."
                        },
                        style = MaterialTheme.typography.bodySmall,
                    )
                } else {
                    devices.take(12).forEach { d -> CandidateRow(d) { vm.setupConnect(d.address) } }
                }
            }
        }

        // 2 — CONNECT
        ConnectBlock(
            n = 2,
            title = "Connect",
            what = "Open the BLE link and discover the GATT services.",
            pill = if (connected) PillState.Done else PillState.Pending,
            pillText = status.state.name.lowercase(),
        ) {
            MetricRow("device", status.name ?: status.address)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { vm.reconnect() }, enabled = status.address != null) { Text("Reconnect") }
                OutlinedButton(onClick = { vm.disconnect() }, enabled = connected) { Text("Disconnect") }
            }
        }

        // 3 — BOND / PIN
        ConnectBlock(
            n = 3,
            title = "Bond (label PIN)",
            what = "LE Secure Connections pairing with the 6-digit PIN printed on the pump label.",
            pill = when {
                bonded -> PillState.Done
                bonding -> PillState.InProgress
                else -> if (connected) PillState.Pending else PillState.Pending
            },
            pillText = when {
                bonded -> "bonded"
                bonding -> "bonding"
                else -> "not bonded"
            },
        ) {
            Button(onClick = { vm.startBond() }, enabled = connected && !bonded) {
                Text(if (bonding) "Bonding…" else "Start bond")
            }
            if (connected && !bonded) {
                Text(
                    "Enter the PIN in the dialog when it appears. The pump may refuse a second bond until an " +
                        "old phone/app bond is removed.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            OutlinedButton(onClick = { vm.forgetBond() }, enabled = status.address != null) { Text("Forget bond") }
        }

        // 4 — MTU 247 (folded in from the old Device screen)
        ConnectBlock(
            n = 4,
            title = "MTU 247",
            what = "The arm write is silently ignored below ATT MTU 247 — request it explicitly. On a bonded " +
                "reconnect Android usually negotiates 247 automatically, so this is often already satisfied.",
            pill = if (mtuOk) PillState.Done else PillState.Pending,
            pillText = status.mtu?.let { "MTU $it" } ?: "unknown",
        ) {
            Button(onClick = { vm.requestMtu(MtuPolicy.REQUIRED) }, enabled = connected) { Text("Request MTU 247") }
            if (mtuOk) {
                Text(
                    "MTU ${status.mtu} negotiated — the command channel is ready. Nothing to do here.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            // Surface the request outcome so the button is never a silent no-op.
            lastResult?.takeIf { it.contains("MTU", ignoreCase = true) }?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
            }
        }

        // 5 — REGISTRATION / blob readback (external, user decision)
        val regState = progress.registrationState
        ConnectBlock(
            n = 5,
            title = "Registration",
            what = "Reads the pump's stored replacement blob (read-only). A registered pump has a stored blob; a fresh pump must be registered by the official app + cloud.",
            pill = when {
                progress.registrationAcknowledged -> PillState.Done
                regState == PairingFlow.RegistrationState.FRESH -> PillState.Failed
                else -> PillState.Pending
            },
            pillText = when (regState) {
                PairingFlow.RegistrationState.REGISTERED -> "registered"
                PairingFlow.RegistrationState.FRESH -> "fresh pump"
                PairingFlow.RegistrationState.READ_FAILED -> "read failed"
                PairingFlow.RegistrationState.UNKNOWN -> "unknown"
            },
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { vm.setupProbeRegistration() }, enabled = connected && bonded) { Text("Detect") }
                OutlinedButton(onClick = { vm.readReplacement() }, enabled = connected && bonded) { Text("Read blob back") }
            }
            Button(onClick = { vm.setupAcknowledgeRegistration(true) }, enabled = connected && bonded && !progress.registrationAcknowledged) {
                Text("Skip — already registered")
            }
            replacement?.let { Text(it.take(400), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall) }
        }

        // 6 — ARM (LTSS)
        ConnectBlock(
            n = 6,
            title = "Arm (LTSS)",
            what = "Reads the session salt + start sequence, derives the keys, and waits for a sealed pumpStatus frame.",
            pill = if (armed) PillState.Done else PillState.Pending,
            pillText = if (armed) "armed (startSeq ${pump.startSeq ?: "?"})" else "not armed",
        ) {
            OutlinedTextField(
                value = ltss,
                onValueChange = { ltss = it },
                label = { Text("LTSS (hex, 16 or 32 bytes)") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
            )
            Text(
                "Paste a valid LTSS (or set it via the REST bridge). How to obtain an LTSS: TBD — it is " +
                    "established when the pump is registered with its official app; TwiistOff does not fetch it.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Button(
                onClick = { vm.setupArm(ltss.trim()) },
                enabled = connected && bonded && PairingFlow.ltssHexValid(ltss),
            ) { Text("Arm channel") }
            PairingFlow.ltssHexProblem(ltss)?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
        }

        // 7 — READY
        ConnectBlock(
            n = 7,
            title = "Ready",
            what = "The channel is armed and the pump is streaming sealed status.",
            pill = if (armed && statusSeen) PillState.Done else PillState.Pending,
            pillText = if (armed && statusSeen) "ready" else "waiting",
        ) {
            MetricRow("pumpState", pump.pumpState?.let { "0x%04X".format(it) })
            MetricRow("self-test", pump.selfTestPercent?.let { "$it%" })
        }

        result?.let {
            SectionCard(title = "Last result") {
                Text(it, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
            }
        }
    }

    passkey?.let { req ->
        PasskeyDialog(
            req = req,
            initialPin = vm.lastPin,
            onSubmit = { pin -> vm.submitPin(pin) },
            onCancel = { vm.cancelPin() },
        )
    }
}

/** Runtime permissions needed for scan + connect on this API level. */
private fun requiredBlePermissions(): Array<String> =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
    } else {
        arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
    }

private fun hasBlePermissions(ctx: Context): Boolean =
    requiredBlePermissions().all { ContextCompat.checkSelfPermission(ctx, it) == PackageManager.PERMISSION_GRANTED }

@Composable
private fun ConnectBlock(
    n: Int,
    title: String,
    what: String,
    pill: PillState,
    pillText: String,
    content: @Composable () -> Unit,
) {
    SectionCard {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("$n. $title", style = MaterialTheme.typography.titleMedium)
            StatusPill(pill, pillText)
        }
        Text(what, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        content()
    }
}

/**
 * One scan result. A likely pump stands out: a coloured card, a bold name, and a badge for EACH reason
 * it matched (serial-shaped name / manufacturer 0x026B / loose name hint) so the operator can see *why*
 * it was flagged. Everything else renders plainly. This restores the old Scan screen's highlight.
 */
@Composable
private fun CandidateRow(d: ScannedDevice, onConnect: () -> Unit) {
    val hit = d.isPumpCandidate
    Card(
        Modifier.fillMaxWidth(),
        colors = if (hit) {
            CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)
        } else {
            CardDefaults.cardColors()
        },
    ) {
        Row(
            Modifier.fillMaxWidth().padding(12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    d.name ?: "(unnamed)",
                    style = if (hit) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodyMedium,
                    fontWeight = if (hit) FontWeight.Bold else FontWeight.Normal,
                )
                Text(
                    "${d.address}  ·  ${d.rssi} dBm",
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                )
                if (hit) {
                    Row(Modifier.padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (d.isTwiistSerial) WhyBadge("serial-like name")
                        if (d.hasTwiistMfg) WhyBadge("mfg 0x026B")
                        if (!d.isTwiistSerial && !d.hasTwiistMfg) WhyBadge("name hint only")
                    }
                }
            }
            Button(onClick = onConnect) { Text("Connect") }
        }
    }
}

@Composable
private fun WhyBadge(text: String) {
    Surface(
        color = MaterialTheme.colorScheme.tertiaryContainer,
        shape = androidx.compose.foundation.shape.RoundedCornerShape(50),
    ) {
        Text(
            text,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onTertiaryContainer,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
        )
    }
}
