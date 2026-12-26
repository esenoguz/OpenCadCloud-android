package com.opencadcloud.bench

import android.content.Context
import android.util.AtomicFile
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject

/** Resume only the original removal. A listing may have dropped a deleted
 * subtree or moved it underneath a different subscription since the crash. */
internal fun pendingFolderRemoval(
    current: List<CloudFolder>, folder: String, remaining: Set<String>, priorParents: JSONObject?,
): Set<String> {
    if (priorParents == null) return uncoveredFolders(current, folder, remaining)
    val byId = current.associateByTo(mutableMapOf()) { it.id }
    for (id in priorParents.keys()) {
        byId.getOrPut(id) { CloudFolder(id, priorParents.getString(id), "") }
    }
    return uncoveredFolders(byId.values.toList(), folder, remaining)
        .filterTo(mutableSetOf()) { it == folder || priorParents.has(it) }
}

/** Persistent account-scoped subscriptions; never hold the index lock during network work. */
internal class FolderSync(
    private val context: Context,
    private val drawingSync: DrawingSync? = null,
) {
    private val root = File(context.filesDir, "drawing-sync").apply { mkdirs() }
    private val index = AtomicFile(File(root, "folders.json"))

    private fun rows() =
        if (index.baseFile.exists() || File(index.baseFile.path + ".bak").exists())
            JSONArray(index.openRead().bufferedReader().use { it.readText() })
        else JSONArray()

    private fun write(rows: JSONArray) {
        index.commitContents { it.write(rows.toString().toByteArray()) }
        revision.update { it + 1L }
    }

    fun selected(account: String, project: String): Set<String> =
        synchronized(lock) {
            val rows = rows()
            (0 until rows.length())
                .map(rows::getJSONObject)
                .filter { it.getString("account") == account && it.getString("project") == project }
                .map { it.getString("folder") }
                .toSet()
        }

    fun state(account: String, project: String): Map<String, String> =
        synchronized(lock) {
            val rows = rows()
            (0 until rows.length())
                .map(rows::getJSONObject)
                .filter { it.getString("account") == account && it.getString("project") == project }
                .associate {
                    it.getString("folder") to
                        if (it.optString("error").isNotEmpty()) "error"
                        else it.optString("state", "sync")
                }
        }

    private fun subscription(account: String, project: String, folder: String): JSONObject? =
        synchronized(lock) {
            val rows = rows()
            (0 until rows.length()).asSequence().map(rows::getJSONObject).firstOrNull {
                it.getString("account") == account && it.getString("project") == project &&
                    it.getString("folder") == folder
            }
        }

    private fun generation(account: String, project: String, folder: String): String? =
        subscription(account, project, folder)?.optString("generation", "")

    fun recordResult(account: String, project: String, folder: String, error: String = "",
                     selection: String? = null) =
        synchronized(lock) {
            val rows = rows()
            for (i in 0 until rows.length()) {
                val row = rows.getJSONObject(i)
                if (
                    row.getString("account") == account &&
                        row.getString("project") == project &&
                        row.getString("folder") == folder &&
                        (selection == null || row.optString("generation", "") == selection)
                )
                    row.put("error", error)
                        .put("state", if (error.isEmpty()) "offline" else "error")
            }
            write(rows)
        }

    fun set(account: String, project: String, folder: String, selected: Boolean) =
        synchronized(lock) {
            val rows = rows()
            for (i in rows.length() - 1 downTo 0) {
                val row = rows.getJSONObject(i)
                if (
                    row.getString("account") == account &&
                        row.getString("project") == project &&
                        row.getString("folder") == folder
                )
                    rows.remove(i)
            }
            if (selected)
                rows.put(
                    JSONObject()
                        .put("account", account)
                        .put("project", project)
                        .put("folder", folder)
                        .put("generation", java.util.UUID.randomUUID().toString())
                )
            write(rows)
        }

    fun apply(
        client: GatewayClient,
        project: String,
        folder: String,
        selected: Boolean,
        selection: String? = null,
        cancelled: () -> Boolean = { false },
    ) {
        val sync = drawingSync ?: DrawingSync(context)
        val pin = subscription(client.accountId, project, folder)
        val expected = selection ?: pin?.optString("generation", "")
        fun checkSelection() {
            if (expected == null || generation(client.accountId, project, folder) != expected || cancelled())
                throw java.io.InterruptedIOException("Klasör eşitlemesi durduruldu.")
        }
        fun checkAccount() {
            check(sync.ownsSession(client.accountId)) { "Oturum değişti." }
        }
        checkAccount()
        checkSelection()
        val all = client.folders(project)
        checkAccount()
        checkSelection()
        rememberCloudFolders(
            context.getSharedPreferences("cloud-navigation", Context.MODE_PRIVATE), client, project, all,
        )
        if (!selected) {
            val priorParents = pin?.optJSONObject("removalParents")
            remove(sync, client.accountId, project, folder, all, priorParents, ::checkSelection)
            return
        }
        check(all.any { it.id == folder }) { "Klasör artık mevcut değil." }
        val children = all.groupBy { it.parent }
        val pending = java.util.ArrayDeque<String>().apply { add(folder) }
        val visited = mutableSetOf<String>()
        while (pending.isNotEmpty()) {
            if (cancelled()) throw java.io.InterruptedIOException("Klasör eşitlemesi durduruldu.")
            val id = pending.removeFirst()
            if (!visited.add(id)) continue
            children[id].orEmpty().forEach { pending.add(it.id) }
            checkAccount()
            for (drawing in client.drawings(project, id)) {
                if (cancelled())
                    throw java.io.InterruptedIOException("Klasör eşitlemesi durduruldu.")
                checkAccount()
                if (sync.cached(project, drawing.id, client.accountId) != null) continue
                val target = File.createTempFile("folder-", ".dwg", context.cacheDir)
                try {
                    client.download(project, drawing, target) {}
                    sync.bind(client, project, drawing, target, id,
                        folderOnly = true, checkSelection = ::checkSelection)
                } finally {
                    target.delete()
                    CadTextGlyphs.sidecar(target).delete()
                }
            }
        }
    }

    private fun remove(
        sync: DrawingSync, account: String, project: String, folder: String,
        all: List<CloudFolder>, priorParents: JSONObject?, checkSelection: () -> Unit,
    ) {
        val pins = selected(account, project)
        val uncovered = pendingFolderRemoval(all, folder, pins - folder, priorParents)
        sync.detachFolder(account, project, uncovered) { writeLinks ->
            // Both indices share the metadata lock. Keep the old selection until the
            // whole batch passes validation, then invalidate all in-flight downloads.
            checkSelection()
            check(pins == selected(account, project)) { "Dosya değişti; yeniden deneyin." }
            val rows = rows()
            val index = (0 until rows.length()).first {
                val row = rows.getJSONObject(it)
                row.getString("account") == account && row.getString("project") == project &&
                    row.getString("folder") == folder
            }
            val row = rows.getJSONObject(index)
            if (!row.optBoolean("removing")) {
                val parents = JSONObject()
                for (item in all) if (item.id in uncovered) parents.put(item.id, item.parent)
                row.put("removalParents", parents)
                row.put("removing", true).put("generation", java.util.UUID.randomUUID().toString())
                write(rows)
            }
            // A process death between the two atomic files leaves a durable, idempotent
            // removal request. The next worker resumes it instead of downloading again.
            writeLinks()
            rows.remove(index)
            write(rows)
        }
    }

    fun synchronize(client: GatewayClient, cancelled: () -> Boolean): Boolean {
        val pins = synchronized(lock) { rows() }
        var retry = false
        for (i in 0 until pins.length()) {
            val row = pins.getJSONObject(i)
            if (row.getString("account") != client.accountId) continue
            if (cancelled()) return true
            val project = row.getString("project")
            val folder = row.getString("folder")
            val selection = row.optString("generation", "")
            val removing = row.optBoolean("removing")
            try {
                apply(client, project, folder, !removing, selection, cancelled)
                if (!removing) recordResult(client.accountId, project, folder, selection = selection)
            } catch (e: Exception) {
                if (generation(client.accountId, project, folder) != selection) continue
                recordResult(
                    client.accountId,
                    project,
                    folder,
                    e.message ?: "Klasör eşitlenemedi.",
                    selection,
                )
                android.util.Log.w(
                    "OpenCadCloudSync",
                    "Folder sync failed: ${e.javaClass.simpleName}",
                )
                retry = true
                if (e is GatewayFailure && e.status == 401) break
            }
        }
        return retry
    }

    companion object {
        private val lock = cloudIndexLock
        private val revision = MutableStateFlow(0L)
        val changes = revision.asStateFlow()
    }
}
