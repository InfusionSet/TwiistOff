package com.infusionset.twiistoff.system

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The app's default data folder and its rules.
 *
 * The folder is the app's own external files directory,
 * `/storage/emulated/0/Android/data/<app id>/files/` on a normal phone: no storage permission, readable
 * over adb (`adb pull /sdcard/Android/data/<app id>/files/`), and removed with the app. It holds:
 * - `logs/`: the app log, one file a day (`twiistoff-YYYY-MM-DD.log`), kept for [LOG_KEEP_DAYS] days and
 *   at most [LOG_MAX_BYTES] in all;
 * - `exports/`: session reports and settings exports, the newest [EXPORT_KEEP_FILES] kept.
 *
 * The pure rules (file names, pruning, which paths may be served) live here so they are unit tested; the
 * file I/O is in [AppFiles].
 */
object DataFolder {
    const val LOGS = "logs"
    const val EXPORTS = "exports"
    val SUBFOLDERS = listOf(LOGS, EXPORTS)

    const val LOG_KEEP_DAYS = 14
    const val LOG_MAX_BYTES = 200L * 1024 * 1024
    const val EXPORT_KEEP_FILES = 50

    private val LOG_NAME = Regex("""twiistoff-\d{4}-\d{2}-\d{2}\.log""")

    fun logFileName(timeMs: Long): String =
        "twiistoff-" + SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(timeMs)) + ".log"

    fun isLogFile(name: String): Boolean = LOG_NAME.matches(name)

    /** A file in the folder: its name, size and last change. */
    data class Entry(val name: String, val bytes: Long, val modifiedMs: Long)

    /**
     * The log files to delete: everything past the newest [keepDays] files, then the oldest until the rest
     * fit in [maxBytes]. The newest file (today's, being written) is never deleted. Names sort by date.
     */
    fun logsToPrune(files: List<Entry>, keepDays: Int = LOG_KEEP_DAYS, maxBytes: Long = LOG_MAX_BYTES): List<String> {
        val logs = files.filter { isLogFile(it.name) }.sortedByDescending { it.name }
        val kept = logs.take(keepDays.coerceAtLeast(1)).toMutableList()
        val drop = logs.drop(keepDays.coerceAtLeast(1)).map { it.name }.toMutableList()
        while (kept.size > 1 && kept.sumOf { it.bytes } > maxBytes) {
            drop += kept.removeAt(kept.lastIndex).name
        }
        return drop
    }

    /** The exports to delete so that at most [keep] remain, oldest first. */
    fun exportsToPrune(files: List<Entry>, keep: Int = EXPORT_KEEP_FILES): List<String> =
        files.sortedByDescending { it.modifiedMs }.drop(keep.coerceAtLeast(0)).map { it.name }

    /**
     * A relative path the REST bridge may serve, normalised (`logs/x.log`), or null. Only a plain file name
     * directly inside one of [SUBFOLDERS]: no `..`, no absolute path, no deeper folder.
     */
    fun safeRelativePath(path: String?): String? {
        val p = path?.trim()?.trimStart('/')?.replace('\\', '/') ?: return null
        val parts = p.split('/')
        if (parts.size != 2) return null
        val (folder, name) = parts
        if (folder !in SUBFOLDERS) return null
        if (name.isEmpty() || name == "." || name == ".." || name.startsWith(".")) return null
        if (name.any { it.isISOControl() || it == ':' }) return null
        return "$folder/$name"
    }

    /** A file name made safe for the folder: letters, digits, `.`, `-` and `_`. */
    fun sanitiseName(name: String): String =
        name.map { if (it.isLetterOrDigit() || it in ".-_") it else '_' }.joinToString("").trimStart('.').ifEmpty { "file" }

    /** Where [File] puts the folder, for display. */
    fun describe(root: File): String = root.absolutePath
}
