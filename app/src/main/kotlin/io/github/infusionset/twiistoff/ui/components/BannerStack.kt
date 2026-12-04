package io.github.infusionset.twiistoff.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.infusionset.twiistoff.MainViewModel
import io.github.infusionset.twiistoff.protocol.ProtocolStatus
import io.github.infusionset.twiistoff.protocol.PumpMessages
import io.github.infusionset.twiistoff.protocol.SetTimePayload
import io.github.infusionset.twiistoff.ui.safety.SafetyGate
import io.github.infusionset.twiistoff.pump.AutoReconnect
import io.github.infusionset.twiistoff.pump.PumpConditions
import io.github.infusionset.twiistoff.pump.RecoveryWizards
import io.github.infusionset.twiistoff.ui.nav.Routes

/**
 * The cross-screen banner stack. Rendered above every page's content, so a running delivery's STOP
 * button is reachable from any screen — the "Stop is sacred" rule. All stops are one tap, no confirm,
 * and go through the therapy-token path (so a delivery the pump started on its own button, or another
 * controller started, can still be stopped here).
 *
 * The pump is the source of truth: every banner is driven by the decoded `pumpStatus`
 * ([io.github.infusionset.twiistoff.pump.PumpLink.State]), never an optimistic local timer.
 */
@Composable
fun BannerStack(vm: MainViewModel, onNavigate: (String) -> Unit = {}) {
    val state by vm.pumpState.collectAsState()
    val conditions by vm.conditions.collectAsState()

    val reconnect by vm.reconnectState.collectAsState()
    val autoOffReason by vm.autoReconnectOffReason.collectAsState()

    val banners = mutableListOf<@Composable () -> Unit>()

    // The start-up reconnect turned itself off because the pump no longer matched this phone's session
    // (pairing mode, lost bond, key refused). Says why, and offers to turn it back on.
    if (autoOffReason.isNotBlank()) {
        banners.add {
            Banner(
                title = "Automatic reconnect turned itself off",
                detail = "${autoOffReason.replaceFirstChar { it.uppercase() }}.\n" +
                    "A fresh pairing can go ahead without the app reconnecting over it. Turn it back on once the pump " +
                    "matches this phone's session again.",
                container = MaterialTheme.colorScheme.tertiaryContainer,
                content = MaterialTheme.colorScheme.onTertiaryContainer,
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Button(onClick = { vm.setAutoReconnect(true) }) { Text("Turn back on") }
                    Button(
                        onClick = { vm.setAutoReconnect(false) },
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.secondary),
                    ) { Text("Keep off") }
                }
            }
        }
    }

    // The automatic reconnect (start-up, Reconnect button, REST): each stage while it runs, and a clear
    // failure with a Reconnect button. While it shows, it stands in for "Not connected" / "Not armed".
    val linkUp = !conditions.has(PumpConditions.Condition.NOT_CONNECTED) && !conditions.has(PumpConditions.Condition.NOT_ARMED)
    val reconnectBanner = reconnect.running || (reconnect.phase == AutoReconnect.Phase.FAILED && !linkUp)
    if (reconnectBanner) {
        val failed = reconnect.phase == AutoReconnect.Phase.FAILED
        banners.add {
            Banner(
                title = if (failed) "Reconnect failed" else "Reconnecting to the pump: " + reconnect.phase.label.lowercase(),
                detail = listOfNotNull(
                    reconnect.detail.takeIf { it.isNotBlank() },
                    reconnect.attempt.takeIf { it > 0 && !failed }?.let { "Try $it of ${reconnect.maxAttempts}" },
                ).joinToString("\n").ifBlank { null },
                container = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.secondaryContainer,
                content = if (failed) MaterialTheme.colorScheme.onError else MaterialTheme.colorScheme.onSecondaryContainer,
            ) {
                if (failed || reconnect.phase == AutoReconnect.Phase.BACKING_OFF) {
                    Button(onClick = { vm.reconnectNow() }) { Text("Reconnect") }
                } else {
                    Button(onClick = { onNavigate(Routes.CONNECT) }) { Text("Details") }
                }
            }
        }
    }

    // Readiness: every blocking or warning condition from the shared table, with its fix. A condition
    // with a recovery wizard links to it; the stop banners below stay one tap.
    conditions.active
        .filter { it.severity != PumpConditions.Severity.INFO || it.condition == PumpConditions.Condition.NOTICE }
        .filter { it.condition !in SHOWN_ELSEWHERE }
        .filter { !reconnectBanner || it.condition !in LINK_CONDITIONS }
        .forEach { a ->
            val serious = a.severity == PumpConditions.Severity.BLOCKING
            banners.add {
                Banner(
                    title = a.text,
                    detail = a.action + if (a.condition == PumpConditions.Condition.ALARM) "\n" + PumpMessages.ALARM_MESSAGE else "",
                    container = if (serious) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.secondaryContainer,
                    content = if (serious) MaterialTheme.colorScheme.onError else MaterialTheme.colorScheme.onSecondaryContainer,
                ) { ConditionAction(vm, a, onNavigate) }
            }
        }

    // Running bolus — STOP BOLUS (0x8200).
    if (SafetyGate.bolusActive(state)) {
        val delivered = (state.normalBolusDeliveredUe2 ?: 0) / 100.0
        val requested = (state.normalBolusRequestedUe2 ?: 0) / 100.0
        banners.add {
            Banner(
                title = "Bolus delivering",
                detail = "%.2f of %.2f U".format(delivered, requested),
                container = MaterialTheme.colorScheme.tertiaryContainer,
                content = MaterialTheme.colorScheme.onTertiaryContainer,
            ) { StopInlineButton("STOP BOLUS") { vm.stopBolus() } }
        }
    }

    // Running cassette prime — Stop Prime (0x8901, token-prefixed therapy stop).
    if (SafetyGate.primeActive(state)) {
        val vol = state.primeVolumeUe2?.let { "%.2f U delivered".format(it / 100.0) }
        banners.add {
            Banner(
                title = "Priming Cassette",
                detail = vol,
                container = MaterialTheme.colorScheme.tertiaryContainer,
                content = MaterialTheme.colorScheme.onTertiaryContainer,
            ) { StopInlineButton("Stop Prime") { vm.setupStopPrime() } }
        }
    }

    // Running temp basal — STOP TEMP (0x8104).
    if (SafetyGate.tempBasalActive(state)) {
        val rate = state.basalRateUe2?.let { "%.2f U/h".format(it / 100.0) }
        val mins = state.tempBasalDurationRemainingMin
        banners.add {
            Banner(
                title = "Temporary Basal",
                detail = listOfNotNull(rate, mins?.let { "$it min left" }).joinToString(" · ").ifBlank { null },
                container = MaterialTheme.colorScheme.secondaryContainer,
                content = MaterialTheme.colorScheme.onSecondaryContainer,
            ) { StopInlineButton("STOP TEMP") { vm.cancelTempBasal() } }
        }
    }

    // Clock skew — offer a one-tap sync (setTime 0x800B).
    val pumpSecs = state.pumpTimeUtcSeconds
    if (pumpSecs != null) {
        val hostSecs = SetTimePayload.hostMillisToPumpSeconds(System.currentTimeMillis())
        val skew = kotlin.math.abs(hostSecs - pumpSecs)
        if (skew > 120) {
            banners.add {
                Banner(
                    title = "Pump clock is off by ${skew}s",
                    detail = "History timestamps use the pump clock.",
                    container = MaterialTheme.colorScheme.surfaceVariant,
                    content = MaterialTheme.colorScheme.onSurfaceVariant,
                ) {
                    Button(onClick = { vm.syncPumpClock() }) { Text("Sync clock") }
                }
            }
        }
    }

    if (banners.isNotEmpty()) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            banners.forEach { it() }
        }
    }
}

@Composable
private fun StopInlineButton(text: String, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        colors = ButtonDefaults.buttonColors(
            containerColor = MaterialTheme.colorScheme.error,
            contentColor = MaterialTheme.colorScheme.onError,
        ),
    ) { Text(text) }
}

/** Conditions whose banner is the dedicated stop banner below (bolus, prime, temp basal). */
private val SHOWN_ELSEWHERE = setOf(
    PumpConditions.Condition.BOLUS_RUNNING,
    PumpConditions.Condition.PRIMING,
    PumpConditions.Condition.TEMP_BASAL_RUNNING,
)

/** Link conditions the reconnect banner stands in for while it shows. */
private val LINK_CONDITIONS = setOf(
    PumpConditions.Condition.NOT_CONNECTED,
    PumpConditions.Condition.NOT_ARMED,
    PumpConditions.Condition.NO_STATUS,
)

/** The one-tap fix for a condition banner: open its wizard, turn the loop off, resume, or clear. */
@Composable
private fun ConditionAction(vm: MainViewModel, a: PumpConditions.Active, onNavigate: (String) -> Unit) {
    when (a.condition) {
        PumpConditions.Condition.CLOSED_LOOP_ON -> StopInlineButton("LOOP OFF") {
            vm.applySettings(vm.pumpSettings.value.copy(closedLoop = false))
        }
        PumpConditions.Condition.BASAL_STOPPED -> Button(onClick = { onNavigate(Routes.PUMP_MENU) }) { Text("Resume…") }
        PumpConditions.Condition.ALERT -> Button(onClick = { vm.clearAlert((vm.pumpState.value.alertBits ?: 0) and PumpConditions.REATTACH_ALERT_MASK.inv() and 0xFFFF) }) { Text("Clear") }
        PumpConditions.Condition.NOTICE -> Button(onClick = { vm.clearNotice(vm.pumpState.value.noticeBits ?: 0) }) { Text("Clear") }
        PumpConditions.Condition.NO_CASSETTE, PumpConditions.Condition.NOT_PRIMED,
        PumpConditions.Condition.REATTACH_CASSETTE,
        -> Button(onClick = { onNavigate(Routes.SETUP) }) { Text("Set up") }
        PumpConditions.Condition.NOT_CONNECTED, PumpConditions.Condition.NOT_ARMED ->
            Button(onClick = { onNavigate(Routes.CONNECT) }) { Text("Connect") }
        else -> {
            val kind = when (a.recovery) {
                PumpConditions.Recovery.ALARM -> RecoveryWizards.Kind.ALARM
                PumpConditions.Recovery.CHANGE_MODE -> RecoveryWizards.Kind.CHANGE_MODE
                PumpConditions.Recovery.REARM -> RecoveryWizards.Kind.REARM
                PumpConditions.Recovery.NEW_PHONE -> RecoveryWizards.Kind.NEW_PHONE
                PumpConditions.Recovery.CONFIGURE -> RecoveryWizards.Kind.CONFIGURE
                else -> null
            }
            if (kind != null) {
                Button(onClick = { vm.beginRecovery(kind); onNavigate(Routes.recovery(kind.name)) }) { Text("Fix…") }
            }
        }
    }
}
