package com.infusionset.twiistoff.ui.pages

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.infusionset.twiistoff.MainViewModel
import com.infusionset.twiistoff.ble.LinkState
import com.infusionset.twiistoff.ui.components.MetricRow
import com.infusionset.twiistoff.ui.components.SectionCard

/**
 * The resting screen once armed: live `pumpStatus` (reservoir, battery, basal, pump state, loop). The
 * alarm / bolus-progress / prime / self-test / temp-basal banners live in the global [BannerStack]
 * above this content, so they are reachable from here and every other screen.
 *
 * Every value comes from the pump's decoded status — a field the pump has not reported shows
 * "not reported", never a fabricated number.
 */
@Composable
fun MonitorScreen(vm: MainViewModel) {
    val status by vm.status.collectAsState()
    val s by vm.pumpState.collectAsState()
    val connected = status.state == LinkState.CONNECTED

    // Keep the live status moving: the pump pushes status on its own; this only waits for the next one.
    LaunchedEffect(s.armed) {
        while (s.armed) {
            vm.setupPoll()
            kotlinx.coroutines.delay(2500)
        }
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Monitor", style = MaterialTheme.typography.headlineSmall)

        if (!connected || !s.armed) {
            SectionCard(title = "Not live yet") {
                Text(
                    if (!connected) "No pump connected. Open Connect to scan, connect and bond."
                    else "Connected but not armed. Finish the Arm block on Connect to get live status.",
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            return@Column
        }

        SectionCard(title = "Delivery") {
            MetricRow("Basal rate", s.basalRateUe2?.let { "%.2f U/h".format(it / 100.0) }, emphasis = true)
            if (s.tempBasalActive) {
                MetricRow("Temp basal", "%.2f U/h · %d min left".format(
                    (s.basalRateUe2 ?: 0) / 100.0, s.tempBasalDurationRemainingMin ?: 0,
                ))
            }
            MetricRow("Last bolus", s.lastBolusVolumeUe2?.takeIf { it > 0 }?.let {
                "%.2f U".format(it / 100.0) +
                    (s.lastBolusCategory?.let { c -> " (" + com.infusionset.twiistoff.protocol.ProtocolStatus.bolusCategoryName(c) + ")" } ?: "")
            })
        }

        SectionCard(title = "Reservoir & power") {
            MetricRow("Reservoir", s.cassetteVolumeUe2?.let { "%.2f U".format(it / 100.0) }, emphasis = true)
            MetricRow("Insulin remaining", s.insulinRemainingPercent?.let { "$it%" })
            MetricRow("Battery", s.batteryPercent?.let { "$it%" })
        }

        SectionCard(title = "Pump state") {
            // Can deliver (0x0040 therapy-ready, no alarm, command path usable) vs is delivering (basal > 0).
            val readiness = com.infusionset.twiistoff.pump.PumpReadiness.evaluate(s)
            MetricRow("Can deliver", if (readiness.canDeliver) "yes" else "NO - " + readiness.blockers.joinToString("; "), emphasis = true)
            MetricRow(
                "Basal",
                when {
                    !readiness.isDelivering -> "Basal Idle"
                    s.tempBasalActive -> "Temporary Override"
                    else -> "Normal Basal"
                },
            )
            MetricRow("Command path", s.commandPath.label)
            s.lastReboot?.let { MetricRow("Last reboot", it) }
            MetricRow("Alarm reset", s.alarmResetSupported?.let { if (it) "available (byte 90 = 1)" else "not available" })
            MetricRow("State", s.pumpState?.let { decodePumpState(it) })
            MetricRow("Closed loop", s.closedLoopEnabled?.let { if (it) "ENABLED (pump can dose)" else "off" })
            MetricRow("Priming", s.primingStatus?.let {
                com.infusionset.twiistoff.protocol.ProtocolStatus.PRIMING_STATUS.getOrElse(it) { "status $it" }
            })
            MetricRow("Self-test", s.selfTestPercent?.let { "$it%" })
            MetricRow("Alarms", com.infusionset.twiistoff.protocol.ProtocolStatus.alarmText(s.alarmBits ?: 0, s.alarmCode))
            MetricRow("Alerts", com.infusionset.twiistoff.protocol.PumpMessages.run { labels(alerts(s.alertBits)) })
            MetricRow("Notices", com.infusionset.twiistoff.protocol.PumpMessages.run { labels(notices(s.noticeBits)) })
            MetricRow("Pump sounding", com.infusionset.twiistoff.pump.PumpConditions.audioText(s.notificationAudioBitField))
            MetricRow("Configuration", s.configurationState?.let { if (it == 0x1FFFL) "configured (0x1FFF)" else "0x%04X - NOT configured".format(it) })
            MetricRow("Pump loop status", s.loopStatus?.let { l -> listOfNotNull(l.ringColorName, l.grayReasonName, l.calculationStageName).joinToString(" · ") + if ((l.notificationAudioBits ?: 0) != 0) " · sounding " + com.infusionset.twiistoff.pump.PumpConditions.audioText(l.notificationAudioBits) else "" })
            MetricRow(
                "Firmware (RIS messages / events)",
                com.infusionset.twiistoff.pump.RisGate.pair(s.risMessagesVersion, s.risEventsVersion) +
                    (s.firmwareWarning?.let { " - $it" } ?: ""),
                emphasis = s.firmwareWarning != null,
            )
        }

        SectionCard(title = "Session") {
            MetricRow("Device", status.name ?: status.address)
            MetricRow("MTU", status.mtu?.let { "$it" })
            MetricRow("Status age", s.lastStatusAtMs?.let { "${(System.currentTimeMillis() - it) / 1000}s" })
            MetricRow("Last frame", s.lastStatus)
            OutlinedButton(onClick = { vm.setupPoll() }) { Text("Refresh now") }
        }
    }
}

/**
 * A readable label for the pumpState bit set (0x0200 bytes 0-1): raw hex plus the per-bit working
 * names (`ProtocolStatus.PUMP_STATE_BITS`, 2026-12-02). The raw value is not a readiness verdict;
 * readiness is `PumpReadiness` (can-deliver = bit 0x0040 + no alarm; is-delivering = basal > 0).
 */
private fun decodePumpState(raw: Int): String =
    com.infusionset.twiistoff.protocol.ProtocolStatus.describePumpState(raw)
