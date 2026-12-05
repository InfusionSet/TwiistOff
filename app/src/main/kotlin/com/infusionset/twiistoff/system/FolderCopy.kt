package com.infusionset.twiistoff.system

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import timber.log.Timber
import java.io.File

/**
 * An optional folder the user picks (Android's folder picker, the way AndroidAPS asks for its directory),
 * where the app copies its `logs/` and `exports/` so they can be seen in a file manager or synced. The
 * default data folder ([AppFiles]) stays the one the app writes to; this is a copy, refreshed after each
 * export and on demand. A file already there with the same name is replaced.
 */
class FolderCopy(context: Context) {
    private val app = context.applicationContext
    private val sp = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** The chosen folder's tree URI, or null. */
    var treeUri: Uri?
        get() = sp.getString(KEY_TREE, null)?.takeIf { it.isNotBlank() }?.let(Uri::parse)
        private set(v) { sp.edit().putString(KEY_TREE, v?.toString()).apply() }

    /** True when a folder is chosen and the app still holds read/write access to it. */
    fun hasAccess(): Boolean {
        val uri = treeUri ?: return false
        return app.contentResolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission && it.isWritePermission }
    }

    /** A readable name for the chosen folder (`Documents/TwiistOff` for internal storage), or null. */
    fun displayPath(): String? {
        val uri = treeUri ?: return null
        val id = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull() ?: return uri.toString()
        return treeIdToPath(id)
    }

    /** Keep the picker's answer: take lasting access and store it. */
    fun choose(uri: Uri) {
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        treeUri?.takeIf { it != uri }?.let { old -> runCatching { app.contentResolver.releasePersistableUriPermission(old, flags) } }
        app.contentResolver.takePersistableUriPermission(uri, flags)
        treeUri = uri
        Timber.tag(TAG).i("data copy folder chosen: ${displayPath()}")
    }

    fun clear() {
        treeUri?.let { old ->
            runCatching {
                app.contentResolver.releasePersistableUriPermission(
                    old, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
            }
        }
        treeUri = null
    }

    /** Copies every file of the default folder's `logs/` and `exports/` into the chosen folder. */
    fun copyAll(files: AppFiles): Result<Int> = runCatching {
        val tree = treeUri ?: error("no folder chosen")
        if (!hasAccess()) error("access to the chosen folder was lost: choose it again")
        val rootDoc = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        var copied = 0
        for (folder in DataFolder.SUBFOLDERS) {
            val src = File(files.root, folder).listFiles()?.filter { it.isFile }.orEmpty()
            if (src.isEmpty()) continue
            val dir = findOrCreate(tree, rootDoc, folder, DocumentsContract.Document.MIME_TYPE_DIR)
            for (f in src) {
                val doc = findOrCreate(tree, dir, f.name, mimeOf(f.name))
                app.contentResolver.openOutputStream(doc, "wt")?.use { out -> f.inputStream().use { it.copyTo(out) } }
                    ?: error("could not write ${f.name}")
                copied++
            }
        }
        Timber.tag(TAG).i("copied $copied file(s) to ${displayPath()}")
        copied
    }

    private fun findOrCreate(tree: Uri, parentDoc: Uri, name: String, mime: String): Uri {
        val parentId = DocumentsContract.getDocumentId(parentDoc)
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId)
        app.contentResolver.query(
            children,
            arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME),
            null, null, null,
        )?.use { c ->
            while (c.moveToNext()) {
                if (c.getString(1) == name) return DocumentsContract.buildDocumentUriUsingTree(tree, c.getString(0))
            }
        }
        return DocumentsContract.createDocument(app.contentResolver, parentDoc, mime, name)
            ?: error("could not create $name")
    }

    private fun mimeOf(name: String): String = when {
        name.endsWith(".json") -> "application/json"
        else -> "text/plain"
    }

    companion object {
        private const val PREFS = "twiistoff_files"
        private const val KEY_TREE = "copy_folder_tree_uri"
        private const val TAG = "Files"

        /** `primary:Documents/TwiistOff` → `Documents/TwiistOff`; another volume keeps its id as a prefix. */
        fun treeIdToPath(id: String): String {
            val volume = id.substringBefore(':', "")
            val path = id.substringAfter(':', id)
            return when {
                volume.equals("primary", ignoreCase = true) -> path.ifEmpty { "internal storage" }
                volume.isEmpty() -> path
                else -> "$volume: $path"
            }
        }
    }
}
