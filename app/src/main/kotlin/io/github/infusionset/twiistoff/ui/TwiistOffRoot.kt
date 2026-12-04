package io.github.infusionset.twiistoff.ui

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.infusionset.twiistoff.MainViewModel
import io.github.infusionset.twiistoff.ui.nav.TwiistNavHost

const val BENCH_ONLY_LONG =
    "TwiistOff is experimental software for research, reverse-engineering, and interoperability " +
        "testing only. It is not a medical device and is not FDA-cleared or approved. It sends real " +
        "commands to real hardware.\n\n" +
        "Use it ONLY with pump hardware that is NOT connected to any human being or animal: no infusion " +
        "set or cannula attached to a body, nothing worn. Never use it to deliver insulin to a person, or " +
        "to diagnose, treat, cure, or manage any medical condition.\n\n" +
        "Protocol values in this app are unverified placeholders and may be wrong. All use is entirely " +
        "at your own risk; the authors disclaim all liability."

@Composable
fun TwiistOffRoot(vm: MainViewModel = viewModel()) {
    val dark = isSystemInDarkTheme()
    val ctx = LocalContext.current
    val scheme = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
            if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
        dark -> darkColorScheme()
        else -> lightColorScheme()
    }
    MaterialTheme(colorScheme = scheme) {
        Surface(Modifier.fillMaxSize()) {
            val accepted by vm.disclaimerAccepted.collectAsState()
            if (!accepted) {
                DisclaimerGate(onAccept = vm::acceptDisclaimer)
            } else {
                TwiistNavHost(vm, rememberExportActions(vm))
            }
        }
    }
}

@Composable
private fun DisclaimerGate(onAccept: () -> Unit) {
    Column(
        Modifier.fillMaxSize().statusBarsPadding().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text("TwiistOff", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
        Text("Bench-only control app for the Sequel Twiist pump", style = MaterialTheme.typography.titleMedium)
        Text(BENCH_ONLY_LONG, style = MaterialTheme.typography.bodyMedium)
        Button(onClick = onAccept, modifier = Modifier.fillMaxWidth()) {
            Text("I understand - this pump is test hardware only")
        }
    }
}

/**
 * Reusable confirmation: the operator states the pump is bench equipment before a delivery-affecting
 * action. Still used by the GATT explorer (DeviceScreen) in the Advanced surface; new pages use
 * [io.github.infusionset.twiistoff.ui.components.BenchConfirmSheet].
 */
@Composable
fun BenchConfirmDialog(action: String, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Confirm bench-only command") },
        text = {
            Text(
                "About to send: $action\n\nThis may start or change delivery on the connected pump. " +
                    "Continue ONLY if this pump is test equipment and is NOT connected to any human being.",
            )
        },
        confirmButton = { Button(onClick = onConfirm) { Text("Pump is on the bench. Send.") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
