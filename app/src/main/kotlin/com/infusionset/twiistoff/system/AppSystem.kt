package com.infusionset.twiistoff.system

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber

/**
 * The phone-side state the app needs besides the pump: permissions, the default data folder and its file
 * log, and the optional chosen folder. One instance in [com.infusionset.twiistoff.TwiistOffApp], shared by
 * the UI and the REST bridge so both report the same thing.
 */
class AppSystem(context: Context) {
    private val app = context.applicationContext

    val files = AppFiles(app)
    val folderCopy = FolderCopy(app)
    val fileLog = FileLogTree(files)

    fun permissions(): List<AppPermissions.Item> = PhoneChecks.items(app)

    fun testNotification(): String? = PhoneChecks.postTestNotification(app)

    /** Saves an export into the default folder, then refreshes the chosen folder's copy if one is set. */
    fun saveExport(name: String, text: String): java.io.File {
        val f = files.saveExport(name, text)
        Timber.tag("Files").i("export saved: ${DataFolder.EXPORTS}/${f.name}")
        if (folderCopy.treeUri != null) copyToChosenFolder()
        return f
    }

    fun copyToChosenFolder(): Result<Int> =
        folderCopy.copyAll(files).onFailure { Timber.tag("Files").w("copy to the chosen folder failed: ${it.message}") }

    // ---- JSON for the REST bridge (the Permissions page shows the same fields) ---------------------

    fun permissionsJson(): JSONObject {
        val items = permissions()
        return JSONObject()
            .put("missing", JSONArray(AppPermissions.missing(items).map { it.id.name }))
            .put("items", JSONArray(items.map { i ->
                JSONObject()
                    .put("id", i.id.name)
                    .put("title", i.id.title)
                    .put("granted", i.granted)
                    .put("applies", i.applies)
                    .put("fix", i.fix.name)
                    .put("state", i.state)
                    .put("why", i.id.why)
            }))
            .put("dataFolder", folderJson())
    }

    fun folderJson(): JSONObject = JSONObject()
        .put("path", files.root.absolutePath)
        .put("external", files.isExternal)
        .put("subfolders", JSONArray(DataFolder.SUBFOLDERS))
        .put("chosenFolder", folderCopy.displayPath() ?: JSONObject.NULL)
        .put("chosenFolderAccess", folderCopy.hasAccess())

    fun filesJson(): JSONObject {
        val out = JSONObject().put("dataFolder", folderJson())
        DataFolder.SUBFOLDERS.forEach { folder ->
            out.put(folder, JSONArray(files.list(folder).map {
                JSONObject().put("path", "$folder/${it.name}").put("bytes", it.bytes).put("modifiedMs", it.modifiedMs)
            }))
        }
        return out
    }
}
