package com.infusionset.twiistoff.ui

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
import com.infusionset.twiistoff.MainViewModel
import com.infusionset.twiistoff.pump.ReplacementData

/**
 * Dev -> Provision: read/write the replacement / provisioning blob on `e5332027`.
 *
 * The blob is a 608-610-byte record: a 538-byte `info` block plus a 70-72-byte DER ECDSA P-256
 * signature. It rotates on every cloud re-registration and carries its expiry at `info[12]`
 * (u64 big-endian Unix seconds = issue time + 180 days). The write splits it into 243-byte BLE
 * writes (write count derived from the actual length). The readback is NOT a GATT read: enabling
 * the notify CCCD makes the pump push the stored blob as packet-numbered chunks.
 *
 * HIGH RISK: this is provisioning credential data, not insulin. A wrong, stale or foreign blob can
 * de-provision the pump and force a re-pair / re-registration. It is bench-only and uses a
 * two-step confirm (Review, then an explicit "write" dialog showing size + SHA-256 + serial).
 */
@Composable
fun ProvisionScreen(vm: MainViewModel) {
    val status by vm.status.collectAsState()
    val pumpState by vm.pumpState.collectAsState()
    val gatt by vm.gatt.collectAsState()
    val result by vm.replacementResult.collectAsState()
    val busy by vm.devBusy.collectAsState()

    var blob by remember { mutableStateOf("") }
    var review by remember { mutableStateOf<ReplacementData.Preview?>(null) }
    var confirmWrite by remember { mutableStateOf(false) }
    var confirmHandshake by remember { mutableStateOf(false) }

    val serial = status.name ?: status.address
    val charPresent = gatt.flatMap { it.characteristics }
        .any { it.uuid.toString().lowercase().startsWith(ReplacementData.CHARACTERISTIC) }
    val canWrite = review?.valid == true && pumpState.armed && !busy

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Replacement / provisioning data", style = MaterialTheme.typography.titleMedium)
                Text(
                    "HIGH RISK - provisioning credential, not insulin. The pump stores a " +
                        "${ReplacementData.MIN_BYTES}-${ReplacementData.MAX_BYTES}-byte blob " +
                        "(${ReplacementData.INFO_BYTES}-byte info + 70-72-byte DER signature) on " +
                        "${ReplacementData.CHARACTERISTIC} and it rotates on every cloud re-registration. " +
                        "A wrong, stale or foreign blob can de-provision this unit and force a re-pair. " +
                        "Bench pump only, never a pump in use.",
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                )
                Text("pump serial: ${serial ?: "-"}", fontFamily = FontFamily.Monospace)
                Text("link: ${status.state}   MTU: ${status.mtu ?: "default"}", style = MaterialTheme.typography.bodySmall)
                Text(
                    "session: ${if (pumpState.armed) "armed (startSeq ${pumpState.startSeq})" else "NOT armed - write needs arm; readback works bonded"}   " +
                        "${ReplacementData.CHARACTERISTIC}: ${if (charPresent) "discovered" else "NOT discovered"}",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }

        Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("1. Paste the blob", style = MaterialTheme.typography.titleSmall)
                OutlinedTextField(
                    value = blob,
                    onValueChange = { blob = it; review = null },
                    label = { Text("replacement blob hex (${ReplacementData.MIN_BYTES}-${ReplacementData.MAX_BYTES} bytes = ${ReplacementData.MIN_BYTES * 2}-${ReplacementData.MAX_BYTES * 2} chars)") },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 3,
                    maxLines = 6,
                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { review = ReplacementData.preview(blob) }, enabled = blob.isNotBlank()) { Text("Review") }
                    OutlinedButton(onClick = { blob = ""; review = null }) { Text("Clear") }
                }
            }
        }

        review?.let { r ->
            Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("2. Review", style = MaterialTheme.typography.titleSmall)
                    Text("size: ${r.size} bytes (valid ${ReplacementData.MIN_BYTES}-${ReplacementData.MAX_BYTES} = 538 info + 70-72 DER)")
                    Text("sha256: ${r.sha256.ifEmpty { "-" }}", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                    if (r.valid) {
                        Text(
                            "chunks: ${r.chunkSizes.joinToString(" + ")}   signature: ${r.signatureBytes} B   DER: ${r.derSignatureOk}",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Text(
                            "expires: ${r.expirationUtc ?: "unknown"} (info[12], issue time + ${ReplacementData.VALIDITY_DAYS} days)",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                        if (!r.derSignatureOk) {
                            Text(
                                "WARNING: the appended signature does not look like a DER SEQUENCE - is the hex " +
                                    "truncated or concatenated with something else?",
                                color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        Text(
                            "3. The write below changes provisioning data and cannot be undone from the phone. " +
                                "Only continue for a bench pump whose provisioning you own. Use Read back + " +
                                "verify afterwards to compare the stored blob.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Button(onClick = { confirmWrite = true }, enabled = canWrite) {
                            Text(if (pumpState.armed) "Write ${r.chunkSizes.size} chunks to pump..." else "Arm and MTU 247 required")
                        }
                    } else {
                        Text(r.error ?: "invalid blob", color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        }

        Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Registration handshake (pairing mode)", style = MaterialTheme.typography.titleSmall)
                Text(
                    "Runs the pump's registration sequence in one controlled call on the " +
                        "unarmed, fully bonded pairing-mode connection: read SRI → read the stored blob → " +
                        "write → read back, with no fixed delays (the pump's sequence is state-driven). One " +
                        "notify subscription is held for the whole sequence and the pump's own FF|status " +
                        "notifications decide the verdict, so a record push during the write cannot be " +
                        "mistaken for the ack. Needs MTU 247 and a settled bond.",
                    style = MaterialTheme.typography.bodySmall,
                )
                OutlinedButton(
                    onClick = { confirmHandshake = true },
                    enabled = review?.valid == true && !pumpState.armed && !busy,
                ) {
                    Text(
                        when {
                            pumpState.armed -> "Disconnect and re-enter pairing mode first"
                            review?.valid != true -> "Review a blob first"
                            else -> "Run read → write → read back"
                        },
                    )
                }
            }
        }

        Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Verify / readback", style = MaterialTheme.typography.titleSmall)
                Text(
                    "A plain GATT read of ${ReplacementData.CHARACTERISTIC} is refused, so readback uses " +
                        "notifications instead: enabling that characteristic's notify CCCD makes the pump " +
                        "PUSH the stored blob as [packet number | data] chunks, ending with packet 255 and a " +
                        "1-byte status. This reassembles them (read-only) and compares the result with the " +
                        "reviewed blob and with the blob written this session, showing stored length, SHA-256 " +
                        "and the expiry field.",
                    style = MaterialTheme.typography.bodySmall,
                )
                OutlinedButton(onClick = { vm.readReplacement(review?.sha256) }, enabled = !busy) {
                    Text(if (review?.valid == true) "Read back + verify against reviewed blob" else "Read back stored blob")
                }
            }
        }

        if (result != null) {
            Text("Result", style = MaterialTheme.typography.titleSmall)
            Text(
                result!!,
                fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(8.dp),
            )
        }
    }

    if (confirmWrite && review != null) {
        val r = review!!
        AlertDialog(
            onDismissRequest = { confirmWrite = false },
            title = { Text("Write replacement data to this pump?") },
            text = {
                Text(
                    "Pump: ${serial ?: "unknown"}\nblob: ${r.size} bytes\nsha256: ${r.sha256}\n" +
                        "expires: ${r.expirationUtc ?: "unknown"}\n" +
                        "characteristic: ${ReplacementData.CHARACTERISTIC}\n" +
                        "chunks: ${r.chunkSizes.joinToString(" + ")}\n\n" +
                        "This writes provisioning credential data. A wrong, stale or foreign blob can " +
                        "de-provision the unit. Continue ONLY if this pump is bench/test hardware, not in use, " +
                        "and the blob is the one issued for THIS unit.",
                )
            },
            confirmButton = {
                Button(onClick = {
                    confirmWrite = false
                    vm.writeReplacement(blob)
                }) { Text("Write replacement data") }
            },
            dismissButton = { TextButton(onClick = { confirmWrite = false }) { Text("Cancel") } },
        )
    }

    if (confirmHandshake && review != null) {
        val r = review!!
        AlertDialog(
            onDismissRequest = { confirmHandshake = false },
            title = { Text("Run the registration handshake on this pump?") },
            text = {
                Text(
                    "Pump: ${serial ?: "unknown"}\nblob: ${r.size} bytes\nsha256: ${r.sha256}\n" +
                        "expires: ${r.expirationUtc ?: "unknown"}\n\n" +
                        "Read SRI → read stored blob → write → read back, all in one call on the " +
                        "unarmed pairing-mode connection. This writes provisioning credential data and cannot " +
                        "be undone from the phone. Bench pump only, never a pump in use.",
                )
            },
            confirmButton = {
                Button(onClick = {
                    confirmHandshake = false
                    vm.registrationHandshake(blob)
                }) { Text("Run handshake") }
            },
            dismissButton = { TextButton(onClick = { confirmHandshake = false }) { Text("Cancel") } },
        )
    }
}
