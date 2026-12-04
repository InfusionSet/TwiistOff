package io.github.infusionset.twiistoff.export

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.content.FileProvider
import io.github.infusionset.twiistoff.BuildConfig
import io.github.infusionset.twiistoff.ble.BondManager
import io.github.infusionset.twiistoff.ble.ConnectionStatus
import io.github.infusionset.twiistoff.ble.GattServiceModel
import io.github.infusionset.twiistoff.ble.PumpBleManager
import io.github.infusionset.twiistoff.ble.ScannedDevice
import io.github.infusionset.twiistoff.ble.WellKnownUuids
import io.github.infusionset.twiistoff.log.LogBuffer
import io.github.infusionset.twiistoff.protocol.toHex
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Builds ONE self-contained text report of a bench session (device metadata, bond info, GATT map,
 * full timestamped log with hex payloads) and hands it to the Android share sheet. The operator
 * never has to locate a file on the phone.
 */
object SessionExport {

    private const val MAX_COPY_CHARS = 400_000
    private const val KEEP_FILES = 5

    fun buildReport(ble: PumpBleManager): String {
        val st: ConnectionStatus = ble.status.value
        val gatt: List<GattServiceModel> = ble.gatt.value
        val subscribed = ble.subscribed.value
        val now = Date()
        val iso = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.US)
        val target = st.address?.let { addr -> ble.scanSnapshot().firstOrNull { it.address == addr } }

        return buildString {
            appendLine("TwiistOff session export")
            appendLine("========================")
            appendLine("generated      : ${iso.format(now)}")
            appendLine("app            : TwiistOff ${BuildConfig.VERSION_NAME} (debug=${BuildConfig.DEBUG})")
            appendLine("phone          : ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
            appendLine("notice         : BENCH TEST HARDWARE ONLY. Protocol values are unverified. Decoded fields may be wrong.")
            appendLine()

            appendLine("== Target device ==")
            appendLine("name           : ${st.name ?: "-"}")
            appendLine("address        : ${st.address ?: "-"}  (rotating private address; match on name, not MAC)")
            appendLine("link state     : ${st.state}")
            appendLine("MTU            : ${st.mtu ?: "default"}")
            appendLine("last error     : ${st.lastError ?: "-"}")
            appendLine("serial-shaped name : ${target?.isTwiistSerial ?: (st.name?.let { ScannedDevice.TWIIST_SERIAL_RE.matches(it) } ?: false)}")
            appendLine("mfg 0x026B data: ${target?.twiistMfgData?.toHex() ?: "-"}")
            val bondState = ble.bond.state.value
            appendLine("bond state     : ${bondState?.let(BondManager::stateName) ?: "-"}")
            appendLine("bond reason    : ${ble.bond.lastReason ?: "-"}")
            appendLine("address type   : ${st.address?.let { ble.bond.addressTypeOf(it) } ?: "n/a (needs Android 15+)"}")
            appendLine("in-app passkey : ${ble.bond.inAppPasskey}   (PIN is not recorded in this report)")
            appendLine("LTK            : not readable by apps; it stays inside Android's Bluetooth stack.")
            appendLine("                 For link-layer decryption, use Developer options > Bluetooth HCI snoop log.")
            appendLine()

            appendLine("== Bonded devices (as Android reports them) ==")
            ble.bond.bondedDevicesSummary().ifEmpty { listOf("(none)") }.forEach { appendLine(it) }
            appendLine()

            appendLine("== Scan snapshot (last scan) ==")
            val scan = ble.scanSnapshot()
            if (scan.isEmpty()) appendLine("(no scan results)")
            scan.filter { it.isPumpCandidate }.forEach { d ->
                appendLine(
                    "CANDIDATE ${d.name ?: "(unnamed)"}  ${d.address}  rssi=${d.rssi}  " +
                        "serialName=${d.isTwiistSerial}  mfg0x026B=${d.twiistMfgData?.toHex() ?: "-"}  " +
                        "services=${d.advertisedServices}",
                )
            }
            appendLine("(${scan.size} device(s) total, ${scan.count { it.isPumpCandidate }} candidate(s))")
            appendLine()

            appendLine("== GATT map ==")
            if (gatt.isEmpty()) appendLine("(not discovered / not connected)")
            gatt.forEach { svc ->
                val mark = if (WellKnownUuids.isHighlighted(svc.uuid)) " *" else ""
                appendLine("service ${svc.uuid}${svc.name?.let { "  [$it]" } ?: ""}$mark")
                svc.characteristics.forEach { c ->
                    val m = if (WellKnownUuids.isHighlighted(c.uuid)) " *" else ""
                    appendLine(
                        "  char ${c.uuid}  props=0x%02X [${c.propertyLabels()}]".format(c.properties) +
                            (c.name?.let { "  [$it]" } ?: "") + m +
                            if (c.key in subscribed) "  SUBSCRIBED" else "",
                    )
                    c.descriptorUuids.forEach { appendLine("    desc $it") }
                }
            }
            appendLine("(* = UUID seen in the pump capture / Nordic DFU; roles of e533* are unverified)")
            appendLine()

            appendLine("== Session log (${LogBuffer.entries.value.size} lines; payloads are hex) ==")
            appendLine(LogBuffer.asFullText())
        }
    }

    /** Report text for the clipboard, trimmed from the front if it would exceed what the clipboard can hold. */
    fun buildForClipboard(ble: PumpBleManager): String {
        val full = buildReport(ble)
        if (full.length <= MAX_COPY_CHARS) return full
        return "[TRUNCATED to last $MAX_COPY_CHARS chars for the clipboard; use Export for the full file]\n" +
            full.takeLast(MAX_COPY_CHARS)
    }

    /** Writes the report to cache and returns a ready-to-launch share-sheet chooser intent. */
    fun buildShareIntent(context: Context, ble: PumpBleManager): Intent {
        val dir = File(context.cacheDir, "exports").apply { mkdirs() }
        dir.listFiles()?.sortedByDescending { it.lastModified() }?.drop(KEEP_FILES - 1)?.forEach { it.delete() }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val serial = ble.status.value.name?.filter { it.isLetterOrDigit() }?.takeIf { it.isNotEmpty() }
        val file = File(dir, "twiistoff-session-${serial?.let { "$it-" } ?: ""}$stamp.txt")
        file.writeText(buildReport(ble), Charsets.UTF_8)

        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "TwiistOff session ${file.nameWithoutExtension}")
            putExtra(Intent.EXTRA_TEXT, "TwiistOff bench session export (${file.name}).")
            clipData = ClipData.newRawUri(file.name, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return Intent.createChooser(send, "Share TwiistOff session").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
}
