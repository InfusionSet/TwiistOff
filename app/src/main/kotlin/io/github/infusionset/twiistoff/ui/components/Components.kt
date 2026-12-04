package io.github.infusionset.twiistoff.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.infusionset.twiistoff.ui.safety.SafetyGate

/** Persistent, unmissable strip rendered on every screen. */
const val BENCH_ONLY_SHORT = "BENCH TEST HARDWARE ONLY — NEVER CONNECT TO A PERSON"

@Composable
fun BenchStrip(modifier: Modifier = Modifier) {
    Row(
        modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.errorContainer)
            .padding(horizontal = 8.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.Center,
    ) {
        Text(
            BENCH_ONLY_SHORT,
            color = MaterialTheme.colorScheme.onErrorContainer,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Bold,
        )
    }
}

/** Status pill states shared by Connect blocks and status cards. */
enum class PillState { Pending, InProgress, Done, Failed, Info }

@Composable
fun StatusPill(state: PillState, text: String, modifier: Modifier = Modifier) {
    val (bg, fg) = when (state) {
        PillState.Done -> Color(0xFF1B5E20) to Color.White
        PillState.InProgress -> Color(0xFFF9A825) to Color.Black
        PillState.Failed -> MaterialTheme.colorScheme.error to MaterialTheme.colorScheme.onError
        PillState.Pending -> MaterialTheme.colorScheme.surfaceVariant to MaterialTheme.colorScheme.onSurfaceVariant
        PillState.Info -> MaterialTheme.colorScheme.secondaryContainer to MaterialTheme.colorScheme.onSecondaryContainer
    }
    Surface(color = bg, shape = RoundedCornerShape(50), modifier = modifier) {
        Row(
            Modifier.padding(horizontal = 10.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(Modifier.size(8.dp).background(fg.copy(alpha = 0.9f), CircleShape))
            Text(text, color = fg, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
        }
    }
}

/** A titled card section — the base layout unit for the new pages. */
@Composable
fun SectionCard(
    title: String? = null,
    modifier: Modifier = Modifier,
    container: Color? = null,
    content: @Composable () -> Unit,
) {
    val card = if (container != null) {
        androidx.compose.material3.CardDefaults.cardColors(containerColor = container)
    } else {
        androidx.compose.material3.CardDefaults.cardColors()
    }
    Card(modifier.fillMaxWidth(), colors = card) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (title != null) {
                Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            }
            content()
        }
    }
}

/** A label/value row; [value] of null renders as "not reported" (never a fake number). */
@Composable
fun MetricRow(label: String, value: String?, emphasis: Boolean = false) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(
            value ?: "not reported",
            style = if (emphasis) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodyMedium,
            fontWeight = if (emphasis) FontWeight.Bold else FontWeight.Normal,
            color = if (value == null) MaterialTheme.colorScheme.outline else MaterialTheme.colorScheme.onSurface,
        )
    }
}

/**
 * A delivery-start button that reads [SafetyGate.SafetyStatus]. Enabled only when the gate is clear;
 * when blocked it is disabled AND renders the first blocker + its fix underneath, so the control never
 * silently dead-ends.
 */
@Composable
fun GatedActionButton(
    text: String,
    gate: SafetyGate.SafetyStatus,
    modifier: Modifier = Modifier,
    extraEnabled: Boolean = true,
    onClick: () -> Unit,
) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Button(onClick = onClick, enabled = gate.clear && extraEnabled, modifier = modifier.fillMaxWidth()) {
            Text(text)
        }
        if (!gate.clear) {
            val b = gate.blockers.first()
            Text(
                "Disabled — ${b.reason}. ${b.fix}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
    }
}

/** A prominent always-enabled STOP button (never gated). */
@Composable
fun StopButton(text: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
        modifier = modifier.fillMaxWidth(),
    ) { Text(text, fontWeight = FontWeight.Bold) }
}

/**
 * Reusable bench-only confirmation sheet: the operator confirms the pump is test equipment before a
 * delivery-affecting action. (Stops never use this — they are one tap, no confirm.)
 */
@Composable
fun BenchConfirmSheet(action: String, detail: String? = null, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Confirm bench-only command") },
        text = {
            Text(
                buildString {
                    append("About to send: ").append(action).append("\n\n")
                    detail?.let { append(it).append("\n\n") }
                    append(
                        "This may start or change delivery on the connected pump. Continue ONLY if this pump is " +
                            "test equipment and is NOT connected to any human being.",
                    )
                },
            )
        },
        confirmButton = { Button(onClick = onConfirm) { Text("Pump is on the bench. Send.") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** A single coloured banner (used by the cross-screen banner stack). */
@Composable
fun Banner(
    title: String,
    detail: String?,
    container: Color,
    content: Color,
    action: (@Composable () -> Unit)? = null,
) {
    Surface(color = container, shape = RoundedCornerShape(10.dp), modifier = Modifier.fillMaxWidth()) {
        Row(
            Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, color = content, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                detail?.let { Text(it, color = content, style = MaterialTheme.typography.bodySmall) }
            }
            action?.invoke()
        }
    }
}
