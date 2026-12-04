package io.github.infusionset.twiistoff.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import io.github.infusionset.twiistoff.MainViewModel
import kotlinx.coroutines.launch
import timber.log.Timber

/** The two ways to get a session out of the app: share-sheet file, or paste-able clipboard text. */
class ExportActions(val share: () -> Unit, val copyAll: () -> Unit)

@Composable
fun rememberExportActions(vm: MainViewModel): ExportActions {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    return remember(vm, ctx) {
        ExportActions(
            share = {
                scope.launch {
                    runCatching { ctx.startActivity(vm.buildShareIntent(ctx)) }
                        .onSuccess { Timber.tag("Export").i("share sheet opened") }
                        .onFailure {
                            Timber.tag("Export").e(it, "export failed")
                            Toast.makeText(ctx, "Export failed: ${it.message}", Toast.LENGTH_LONG).show()
                        }
                }
            },
            copyAll = {
                scope.launch {
                    val text = vm.buildClipboardText()
                    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("TwiistOff session", text))
                    Timber.tag("Export").i("copied ${text.length} chars to clipboard")
                    Toast.makeText(ctx, "Copied session (${text.length / 1024} KB)", Toast.LENGTH_SHORT).show()
                }
            },
        )
    }
}
