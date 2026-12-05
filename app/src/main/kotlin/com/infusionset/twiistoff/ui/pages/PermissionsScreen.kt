package com.infusionset.twiistoff.ui.pages

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.infusionset.twiistoff.MainViewModel
import com.infusionset.twiistoff.system.AppPermissions
import com.infusionset.twiistoff.system.DataFolder
import com.infusionset.twiistoff.system.PhoneChecks
import com.infusionset.twiistoff.ui.components.PillState
import com.infusionset.twiistoff.ui.components.SectionCard
import com.infusionset.twiistoff.ui.components.StatusPill
import com.infusionset.twiistoff.ui.nav.Routes
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Permissions & files: each Android permission the app needs with a button that fixes it, the default data
 * folder (logs, exports) with its files, and the optional folder the files are copied to. `GET /permissions`
 * and `GET /files` report the same.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PermissionsScreen(vm: MainViewModel) {
    val ctx = LocalContext.current
    val items by vm.permissions.collectAsState()
    val files by vm.dataFiles.collectAsState()
    val message by vm.filesMessage.collectAsState()

    // Back from a system dialog or settings page: read everything again.
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        vm.refreshPermissions()
        vm.refreshDataFiles()
    }
    val runtime = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        vm.refreshPermissions()
    }
    val pickFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) vm.chooseCopyFolder(uri)
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Permissions & files", style = MaterialTheme.typography.headlineSmall)
        val missing = AppPermissions.missing(items)
        Text(
            if (missing.isEmpty()) "Everything the app needs is allowed." else "${missing.size} still missing. Tap each button to fix it.",
            style = MaterialTheme.typography.bodyMedium,
        )

        SectionCard(title = "Permissions") {
            items.forEach { item ->
                PermissionRow(
                    item,
                    onFix = {
                        when (item.fix) {
                            AppPermissions.Fix.RUNTIME_DIALOG -> runtime.launch(PhoneChecks.runtimePermissions(item.id))
                            AppPermissions.Fix.SYSTEM_DIALOG, AppPermissions.Fix.SETTINGS_PAGE ->
                                if (!PhoneChecks.openFix(ctx, item.id)) toast(ctx, "This phone has no page for that setting")
                            AppPermissions.Fix.NONE -> Unit
                        }
                    },
                    onAppSettings = { PhoneChecks.openAppSettings(ctx) },
                    onTestNotification = {
                        toast(ctx, vm.testNotification()?.let { "No notification: $it" } ?: "Test notification sent")
                    },
                )
            }
        }

        SectionCard(title = "Data folder") {
            Text(
                "The app keeps its log (one file a day, the last ${DataFolder.LOG_KEEP_DAYS} days) and every export here. " +
                    "No storage permission is needed. It is removed with the app. From a computer: adb pull the folder.",
                style = MaterialTheme.typography.bodySmall,
            )
            Text(vm.system.files.root.absolutePath, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
            DataFolder.SUBFOLDERS.forEach { folder ->
                val list = files[folder].orEmpty()
                Text("$folder/ (${list.size})", style = MaterialTheme.typography.titleSmall)
                if (list.isEmpty()) Text("(empty)", style = MaterialTheme.typography.bodySmall)
                list.take(FILES_SHOWN).forEach { f ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(f.name, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                            Text("${size(f.bytes)} · ${time(f.modifiedMs)}", style = MaterialTheme.typography.labelSmall)
                        }
                        TextButton(onClick = { share(ctx, File(File(vm.system.files.root, folder), f.name)) }) { Text("Share") }
                    }
                }
                if (list.size > FILES_SHOWN) Text("… and ${list.size - FILES_SHOWN} older", style = MaterialTheme.typography.bodySmall)
            }
        }

        SectionCard(title = "Copy to a folder you choose (optional)") {
            val chosen = vm.system.folderCopy.displayPath()
            Text(
                "Pick a folder (for example Documents/TwiistOff) and the app copies logs/ and exports/ there after each " +
                    "export and when you tap Copy now, so a file manager or a sync app can see them.",
                style = MaterialTheme.typography.bodySmall,
            )
            Text(
                when {
                    chosen == null -> "No folder chosen"
                    vm.system.folderCopy.hasAccess() -> "Folder: $chosen"
                    else -> "Folder: $chosen (access lost: choose it again)"
                },
                style = MaterialTheme.typography.bodyMedium,
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedButton(onClick = { pickFolder.launch(null) }) { Text(if (chosen == null) "Choose folder" else "Change folder") }
                if (chosen != null) {
                    OutlinedButton(onClick = { vm.copyToChosenFolder() }) { Text("Copy now") }
                    TextButton(onClick = { vm.clearCopyFolder() }) { Text("Stop copying") }
                }
            }
            message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PermissionRow(
    item: AppPermissions.Item,
    onFix: () -> Unit,
    onAppSettings: () -> Unit,
    onTestNotification: () -> Unit,
) {
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(item.id.title, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
            when {
                !item.applies -> StatusPill(PillState.Info, "not needed")
                item.granted -> StatusPill(PillState.Done, "allowed")
                else -> StatusPill(PillState.Failed, "missing")
            }
        }
        Text(item.id.why, style = MaterialTheme.typography.bodySmall)
        Text(item.state, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            when (item.fix) {
                AppPermissions.Fix.RUNTIME_DIALOG -> {
                    Button(onClick = onFix) { Text("Allow") }
                    // A permission refused twice no longer shows its dialog: it is changed on the app's page.
                    TextButton(onClick = onAppSettings) { Text("App settings") }
                }
                AppPermissions.Fix.SYSTEM_DIALOG -> Button(onClick = onFix) { Text("Allow") }
                AppPermissions.Fix.SETTINGS_PAGE -> Button(onClick = onFix) { Text("Open settings") }
                AppPermissions.Fix.NONE -> Unit
            }
            if (item.id == AppPermissions.Id.NOTIFICATIONS && item.granted) {
                OutlinedButton(onClick = onTestNotification) { Text("Send a test notification") }
            }
        }
    }
}

/**
 * The card the Connect page shows while a permission is missing, and the first-run prompt's list. Nothing
 * when all are allowed.
 */
@Composable
fun PermissionsMissingCard(vm: MainViewModel, onNavigate: (String) -> Unit) {
    val items by vm.permissions.collectAsState()
    val missing = AppPermissions.missing(items)
    if (missing.isEmpty()) return
    SectionCard(title = "Permissions missing", container = MaterialTheme.colorScheme.errorContainer) {
        Text(
            missing.joinToString(", ") { it.id.title } +
                ". Without them Android can pause the app in the background or keep its alarms from reaching you.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onErrorContainer,
        )
        Button(onClick = { onNavigate(Routes.PERMISSIONS) }) { Text("Fix permissions") }
    }
}

/** The one-time prompt at the first start (after the disclaimer) while any permission is missing. */
@Composable
fun FirstRunPermissionsPrompt(vm: MainViewModel, onNavigate: (String) -> Unit) {
    val shown by vm.permissionsPromptShown.collectAsState()
    val items by vm.permissions.collectAsState()
    val missing = AppPermissions.missing(items)
    if (shown || missing.isEmpty()) return
    AlertDialog(
        onDismissRequest = { vm.markPermissionsPromptShown() },
        title = { Text("Allow what a pump app needs") },
        text = {
            Text(
                "TwiistOff runs best with these allowed:\n\n" +
                    missing.joinToString("\n") { "• ${it.id.title}: ${it.id.why}" } +
                    "\n\nYou can change them any time in Menu › Permissions & files.",
            )
        },
        confirmButton = {
            Button(onClick = { vm.markPermissionsPromptShown(); onNavigate(Routes.PERMISSIONS) }) { Text("Set up now") }
        },
        dismissButton = { TextButton(onClick = { vm.markPermissionsPromptShown() }) { Text("Later") } },
    )
}

private const val FILES_SHOWN = 10

private fun toast(ctx: Context, text: String) = Toast.makeText(ctx, text, Toast.LENGTH_SHORT).show()

private fun size(bytes: Long): String = when {
    bytes >= 1024 * 1024 -> "%.1f MB".format(Locale.US, bytes / 1048576.0)
    bytes >= 1024 -> "%.1f KB".format(Locale.US, bytes / 1024.0)
    else -> "$bytes B"
}

private fun time(ms: Long): String = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(ms))

/** Hands one file of the data folder to the share sheet. */
private fun share(ctx: Context, file: File) {
    runCatching {
        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", file)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = if (file.name.endsWith(".json")) "application/json" else "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "TwiistOff ${file.name}")
            clipData = ClipData.newRawUri(file.name, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        ctx.startActivity(Intent.createChooser(send, "Share ${file.name}").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
    }.onFailure { toast(ctx, "Share failed: ${it.message}") }
}
