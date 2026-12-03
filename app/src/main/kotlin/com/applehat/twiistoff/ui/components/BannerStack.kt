package com.applehat.twiistoff.ui.components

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
import com.applehat.twiistoff.MainViewModel
import com.applehat.twiistoff.protocol.ProtocolStatus
import com.applehat.twiistoff.protocol.PumpMessages
import com.applehat.twiistoff.protocol.SetTimePayload
import com.applehat.twiistoff.ui.safety.SafetyGate

/**
 * The cross-screen banner stack. Rendered above every page's content, so a running delivery's STOP
 * button is reachable from any screen — the "Stop is sacred" rule. All stops are one tap, no confirm,
 * and go through the therapy-token path (so a delivery the pump started on its own button, or another
 * controller started, can still be stopped here).
 *
 * The pump is the source of truth: every banner is driven by the decoded `pumpStatus`
 * ([com.applehat.twiistoff.pump.PumpLink.State]), never an optimistic local timer.
 */
@Composable
fun BannerStack(vm: MainViewModel) {
    val state by vm.pumpState.collectAsState()

    val banners = mutableListOf<@Composable () -> Unit>()

    // Alarm — the most serious; acknowledging happens on the pump, so this is an alert, not a stop.
    val alarm = state.alarmBits ?: 0
    if (alarm != 0) {
        banners.add {
            Banner(
                title = "Pump Alarm",
                detail = ProtocolStatus.alarmText(alarm, state.alarmCode) + "\n\n" + PumpMessages.ALARM_MESSAGE,
                container = MaterialTheme.colorScheme.error,
                content = MaterialTheme.colorScheme.onError,
            )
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
            ) { StopInlineButton("Stop Prime") { vm.pumpCommand(0x8901, "") } }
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

    // Startup self-test — informational (the pump drives it; wait for 100%).
    val selfTest = state.selfTestPercent
    if (selfTest != null && selfTest in 1..99) {
        banners.add {
            Banner(
                title = "Pump self-check: $selfTest%",
                detail = "Startup self-test running — delivery is held until it reaches 100%.",
                container = MaterialTheme.colorScheme.secondaryContainer,
                content = MaterialTheme.colorScheme.onSecondaryContainer,
            )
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
