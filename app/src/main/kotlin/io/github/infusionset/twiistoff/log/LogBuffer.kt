package io.github.infusionset.twiistoff.log

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import timber.log.Timber
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class LogEntry(val timeMs: Long, val priority: Int, val tag: String?, val message: String) {
    /** Full ISO-8601 local timestamp with offset, for exports (the on-screen format drops the date). */
    fun formatFull(): String {
        val t = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.US).format(Date(timeMs))
        return "$t ${levelChar()}/${tag ?: "-"}: $message"
    }

    private fun levelChar(): String = when (priority) {
        Log.VERBOSE -> "V"; Log.DEBUG -> "D"; Log.INFO -> "I"; Log.WARN -> "W"; Log.ERROR -> "E"; else -> "?"
    }

    fun format(): String {
        val t = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date(timeMs))
        val p = when (priority) {
            Log.VERBOSE -> "V"; Log.DEBUG -> "D"; Log.INFO -> "I"; Log.WARN -> "W"; Log.ERROR -> "E"; else -> "?"
        }
        return "$t $p/${tag ?: "-"}: $message"
    }
}

/** Bounded in-memory log that the Log screen observes. Fed by [BufferTree]. */
object LogBuffer {
    private const val MAX = 5000
    private val _entries = MutableStateFlow<List<LogEntry>>(emptyList())
    val entries: StateFlow<List<LogEntry>> = _entries.asStateFlow()

    fun add(entry: LogEntry) = _entries.update { (it + entry).takeLast(MAX) }
    fun clear() = _entries.update { emptyList() }
    fun asText(): String = _entries.value.joinToString("\n") { it.format() }
    fun asFullText(): String = _entries.value.joinToString("\n") { it.formatFull() }
}

/** Timber tree that mirrors everything into [LogBuffer]. */
class BufferTree : Timber.Tree() {
    override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
        val full = if (t != null) "$message\n${Log.getStackTraceString(t)}" else message
        LogBuffer.add(LogEntry(System.currentTimeMillis(), priority, tag, full))
    }
}
