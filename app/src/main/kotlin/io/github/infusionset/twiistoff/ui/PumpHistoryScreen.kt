package io.github.infusionset.twiistoff.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.infusionset.twiistoff.TwiistOffApp
import io.github.infusionset.twiistoff.protocol.ProtocolStatus
import io.github.infusionset.twiistoff.protocol.PumpMessages
import io.github.infusionset.twiistoff.pump.PumpHistoryStore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Pump history captured from `pumpStatus` broadcasts (see PumpHistoryStore).
 * Every row is decoded to plain English so alarms/alerts are obvious at a glance.
 */
@Composable
fun PumpHistoryScreen() {
    val context = LocalContext.current
    val store = remember { (context.applicationContext as TwiistOffApp).pumpHistory }
    var samples by remember { mutableStateOf(store.recent(300)) }
    val fmt = remember { SimpleDateFormat("HH:mm:ss", Locale.US) }

    Column(Modifier.fillMaxSize().padding(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { samples = store.recent(300) }) { Text("Refresh") }
            Text("${store.count()} samples stored", style = MaterialTheme.typography.bodySmall)
        }
        LazyColumn(Modifier.fillMaxSize()) {
            items(samples) { s ->
                // Rows hold the u16 PumpState bit set (bytes 0-1); rows stored by older builds hold only
                // its high byte (0 or 4 = bit 0x0400) and are shown raw.
                val state = "state " + ProtocolStatus.describePumpState(s.pumpState)
                val alarm = if (s.alarmBits != 0) {
                    " *** ALARM: ${ProtocolStatus.alarmText(s.alarmBits, s.alarmCode)} ***"
                } else ""
                val alerts = if (s.alertBits != 0) {
                    " alerts=" + PumpMessages.labels(PumpMessages.alerts(s.alertBits))
                } else ""
                val notices = if (s.noticeBits != 0) {
                    " notices=" + PumpMessages.labels(PumpMessages.notices(s.noticeBits))
                } else ""
                Text(
                    "${fmt.format(Date(s.timeMs))} $state" +
                        " batt=${s.battery}% selfTest=${s.selfTest}%" +
                        " priming=${ProtocolStatus.PRIMING_STATUS.getOrElse(s.priming) { s.priming.toString() }}" +
                        " ev=${s.therapyEvent}$alarm$alerts$notices",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp,
                    color = if (s.alarmBits != 0) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                )
            }
        }
    }
}
