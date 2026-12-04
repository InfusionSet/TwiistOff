package io.github.infusionset.twiistoff.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.infusionset.twiistoff.MainViewModel
import io.github.infusionset.twiistoff.pump.CommandActivity
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The always-visible activity line under the bottom buttons: the pump command(s) running now ("startBasal
 * 0x8100: sent, waiting for the pump"), then the last result for a few seconds, then "No command running ·
 * last: …". Commands sent over REST show here too. Tap it for the recent commands.
 */
@Composable
fun ActivityLine(vm: MainViewModel) {
    val running by vm.activityRunning.collectAsState()
    val recent by vm.activityRecent.collectAsState()
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(1_000)
            now = System.currentTimeMillis()
        }
    }
    var showRecent by remember { mutableStateOf(false) }
    val last = recent.lastOrNull()
    val text = CommandActivity.lineFor(running, last, now)
    val fresh = last != null && now - (last.finishedAtMs ?: last.startedAtMs) < CommandActivity.LAST_SHOWN_MS
    val (bg, fg) = when {
        running.isNotEmpty() -> MaterialTheme.colorScheme.tertiaryContainer to MaterialTheme.colorScheme.onTertiaryContainer
        fresh && last.result.failure -> MaterialTheme.colorScheme.errorContainer to MaterialTheme.colorScheme.onErrorContainer
        else -> MaterialTheme.colorScheme.surfaceVariant to MaterialTheme.colorScheme.onSurfaceVariant
    }
    Row(
        Modifier
            .fillMaxWidth()
            .background(bg)
            .clickable { showRecent = true }
            .navigationBarsPadding()
            .padding(horizontal = 12.dp, vertical = 6.dp),
    ) {
        Text(
            text,
            color = fg,
            style = MaterialTheme.typography.labelMedium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
    if (showRecent) {
        RecentCommandsDialog(running, recent) { showRecent = false }
    }
}

@Composable
private fun RecentCommandsDialog(running: List<CommandActivity.Entry>, recent: List<CommandActivity.Entry>, onDismiss: () -> Unit) {
    val fmt = remember { SimpleDateFormat("HH:mm:ss", Locale.US) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Pump commands") },
        text = {
            Column(
                Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (running.isEmpty() && recent.isEmpty()) Text("No command sent yet.")
                running.forEach { Text("now  " + it.text, fontWeight = FontWeight.Bold) }
                recent.asReversed().forEach { e ->
                    Text(
                        fmt.format(Date(e.finishedAtMs ?: e.startedAtMs)) + "  " + e.text,
                        color = if (e.result.failure) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}

/**
 * Why the last command failed, as an alert in plain words: the pump's refusal (with its own message and
 * code, e.g. "Pump rejected the command. (5101)"), no answer ("it may or may not have run; not resent"), or an
 * app-side refusal (which condition and what to do next). Shown on every page.
 */
@Composable
fun FailureAlert(vm: MainViewModel) {
    val alert by vm.activityAlert.collectAsState()
    val a = alert ?: return
    val fmt = remember { SimpleDateFormat("HH:mm:ss", Locale.US) }
    AlertDialog(
        onDismissRequest = { vm.dismissAlert(a.id) },
        title = {
            Text(
                a.action?.let { CommandActivity.actionTitle(it) + ": " + a.title.replaceFirstChar { c -> c.lowercaseChar() } } ?: a.title,
            )
        },
        text = {
            Column(
                Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                a.pumpMessage?.let { Text(it, fontWeight = FontWeight.Bold) }
                Text(a.plain)
                if (a.technical.isNotBlank() && a.technical != a.plain) {
                    Text(
                        fmt.format(Date(a.atMs)) + "  " + a.technical,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        confirmButton = { TextButton(onClick = { vm.dismissAlert(a.id) }) { Text("OK") } },
    )
}
