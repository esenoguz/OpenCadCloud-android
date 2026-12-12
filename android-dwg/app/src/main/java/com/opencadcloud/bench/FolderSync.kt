package com.opencadcloud.bench

import android.content.Context
import android.util.AtomicFile
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/** Persistent account-scoped subscriptions; never hold the index lock during network work. */
internal class FolderSync(private val context: Context) {
    private val root = File(context.filesDir, "drawing-sync").apply { mkdirs() }
    private val index = AtomicFile(File(root, "folders.json"))

    private fun rows() =
        if (index.baseFile.exists())
            JSONArray(index.openRead().bufferedReader().use { it.readText() })
        else JSONArray()

    private fun write(rows: JSONArray) {
        val out = index.startWrite()
        try {
            out.write(rows.toString().toByteArray())
            index.finishWrite(out)
        } catch (e: Exception) {
            index.failWrite(out)
            throw e
        }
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

    fun recordResult(account: String, project: String, folder: String, error: String = "") =
        synchronized(lock) {
            val rows = rows()
            for (i in 0 until rows.length()) {
                val row = rows.getJSONObject(i)
                if (
                    row.getString("account") == account &&
                        row.getString("project") == project &&
                        row.getString("folder") == folder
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
                )
            write(rows)
        }

    fun apply(
        client: GatewayClient,
        project: String,
        folder: String,
        selected: Boolean,
        cancelled: () -> Boolean = { false },
    ) {
        fun checkAccount() {
            val saved = CloudSessionStore(context).load()?.let(::JSONObject)?.optString("account")
            check(saved == client.accountId) { "Oturum değişti." }
        }
        checkAccount()
        val all = client.folders(project)
        check(all.any { it.id == folder }) { "Klasör artık mevcut değil." }
        val children = all.groupBy { it.parent }
        val pending = java.util.ArrayDeque<String>().apply { add(folder) }
        val visited = mutableSetOf<String>()
        val sync = DrawingSync(context)
        while (pending.isNotEmpty()) {
            if (cancelled()) throw java.io.InterruptedIOException("Klasör eşitlemesi durduruldu.")
            val id = pending.removeFirst()
            if (!visited.add(id)) continue
            children[id].orEmpty().forEach { pending.add(it.id) }
            for (drawing in client.drawings(project, id)) {
                if (cancelled())
                    throw java.io.InterruptedIOException("Klasör eşitlemesi durduruldu.")
                checkAccount()
                val cached = sync.cached(project, drawing.id)
                if (!selected) {
                    if (cached != null) sync.stopOffline(project, drawing.id)
                    continue
                }
                if (cached != null) continue
                val target = File.createTempFile("folder-", ".dwg", context.cacheDir)
                try {
                    client.download(project, drawing, target) {}
                    sync.bind(client, project, drawing, target, id)
                } finally {
                    target.delete()
                    CadTextGlyphs.sidecar(target).delete()
                }
            }
        }
    }

    fun synchronize(client: GatewayClient, cancelled: () -> Boolean): Boolean {
        val pins = synchronized(lock) { rows() }
        var retry = false
        for (i in 0 until pins.length()) {
            val row = pins.getJSONObject(i)
            if (row.getString("account") != client.accountId) continue
            if (cancelled()) return true
            try {
                apply(client, row.getString("project"), row.getString("folder"), true, cancelled)
                recordResult(client.accountId, row.getString("project"), row.getString("folder"))
            } catch (e: Exception) {
                recordResult(
                    client.accountId,
                    row.getString("project"),
                    row.getString("folder"),
                    e.message ?: "Klasör eşitlenemedi.",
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
        private val lock = Any()
    }
}
