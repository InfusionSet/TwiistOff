package com.infusionset.twiistoff.system

import android.content.Context
import android.util.Log
import timber.log.Timber
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * The app's default data folder on this phone (see [DataFolder] for the layout and rules).
 *
 * Falls back to the internal files directory when Android has no external files directory (no shared
 * storage mounted); the REST bridge and the Permissions page show which one is in use.
 */
class AppFiles(context: Context) {
    private val app = context.applicationContext

    val root: File = (app.getExternalFilesDir(null) ?: File(app.filesDir, "data")).apply { mkdirs() }
    val logs: File = File(root, DataFolder.LOGS).apply { mkdirs() }
    val exports: File = File(root, DataFolder.EXPORTS).apply { mkdirs() }

    /** True when the folder is the external one (reachable over adb), false on the internal fallback. */
    val isExternal: Boolean get() = app.getExternalFilesDir(null) != null

    fun list(folder: String): List<DataFolder.Entry> {
        val dir = File(root, folder)
        return dir.listFiles()?.filter { it.isFile }
            ?.map { DataFolder.Entry(it.name, it.length(), it.lastModified()) }
            ?.sortedByDescending { it.modifiedMs }
            .orEmpty()
    }

    /** The file at a relative path such as `logs/twiistoff-2026-12-04.log`, or null if not allowed or missing. */
    fun resolve(relativePath: String?): File? {
        val safe = DataFolder.safeRelativePath(relativePath) ?: return null
        return File(root, safe).takeIf { it.isFile }
    }

    /** Writes an export (session report, settings) into `exports/` and prunes the oldest. */
    fun saveExport(name: String, text: String): File {
        exports.mkdirs()
        val file = File(exports, DataFolder.sanitiseName(name))
        file.writeText(text, Charsets.UTF_8)
        DataFolder.exportsToPrune(list(DataFolder.EXPORTS)).forEach { File(exports, it).delete() }
        return file
    }

    fun pruneLogs() {
        DataFolder.logsToPrune(list(DataFolder.LOGS)).forEach { File(logs, it).delete() }
    }

    companion object {
        fun stamp(timeMs: Long = System.currentTimeMillis()): String =
            SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(timeMs))
    }
}

/**
 * Timber tree that appends every log line to today's file in `logs/`, on one background thread so logging
 * never blocks the caller. A new day starts a new file and prunes the old ones.
 */
class FileLogTree(private val files: AppFiles) : Timber.Tree() {
    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "twiistoff-filelog").apply { isDaemon = true } }
    private var currentName: String? = null
    private var writer: BufferedWriter? = null
    private val time = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.US)

    override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
        val now = System.currentTimeMillis()
        val full = if (t != null) "$message\n${Log.getStackTraceString(t)}" else message
        executor.execute { write(now, priority, tag, full) }
    }

    private fun write(timeMs: Long, priority: Int, tag: String?, message: String) {
        runCatching {
            val name = DataFolder.logFileName(timeMs)
            if (name != currentName || writer == null) {
                runCatching { writer?.close() }
                files.logs.mkdirs()
                writer = BufferedWriter(OutputStreamWriter(FileOutputStream(File(files.logs, name), true), Charsets.UTF_8))
                currentName = name
                files.pruneLogs()
            }
            val w = writer ?: return
            w.write(time.format(Date(timeMs)))
            w.write(" ")
            w.write(level(priority))
            w.write("/")
            w.write(tag ?: "-")
            w.write(": ")
            w.write(message)
            w.newLine()
            w.flush()
        }.onFailure {
            // Never log from here (it would loop); drop the writer and try again on the next line.
            runCatching { writer?.close() }
            writer = null
        }
    }

    /** Flushes and closes the file (tests and shutdown). */
    fun close() {
        executor.execute { runCatching { writer?.close() }; writer = null }
    }

    private fun level(priority: Int): String = when (priority) {
        Log.VERBOSE -> "V"; Log.DEBUG -> "D"; Log.INFO -> "I"; Log.WARN -> "W"; Log.ERROR -> "E"; else -> "?"
    }
}
