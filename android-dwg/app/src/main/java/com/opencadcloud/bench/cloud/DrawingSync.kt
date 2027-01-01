package com.opencadcloud.bench

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.net.Uri
import android.util.AtomicFile
import com.opencadcloud.bench.session.OpenDrawing
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject

internal data class SyncFlowEntry(
    val id: String,
    val name: String,
    val state: String,
    val error: String,
    val updated: Long,
    val bytes: Long,
    val percent: Int,
    val version: SyncVersion? = null,
) {
    val synced get() = state == "synced" && error.isEmpty()
}

internal data class SyncConflictEntry(
    val id: String, val name: String, val operation: String,
    val project: String, val folder: String, val linkedFile: String?,
)

/** Durable account-bound links. Network work never holds the metadata lock. */
internal class DrawingSync(
    private val context: Context,
    private val scheduleWork: (Context) -> Unit = { schedule(it) },
    private val networkAllowed: () -> Boolean = { SyncNetworkPolicy.allows(context) },
    private val publish: (Uri, File, String, String) -> Unit = MarkupCommit(context)::replace,
) {
    private val root = File(context.filesDir, "drawing-sync").apply { mkdirs() }
    private val index = AtomicFile(File(root, "links.json"))
    private val recovery = CloudRecovery(root)

    private fun read(): JSONArray =
        if (index.baseFile.exists() || File(index.baseFile.path + ".bak").exists())
            JSONArray(index.openRead().bufferedReader().use { it.readText() })
        else JSONArray()

    private fun write(rows: JSONArray) {
        index.commitContents { it.write(rows.toString().toByteArray()) }
        revision.update { it + 1L }
    }

    private fun change(id: String, action: (JSONObject) -> Unit) =
        synchronized(lock) {
            val rows = read()
            for (i in 0 until rows.length()) if (rows.getJSONObject(i).getString("id") == id)
                action(rows.getJSONObject(i))
            write(rows)
        }

    // Lock order is always document first, index second. Copying or verifying a DWG must
    // not block unrelated queue updates, account checks or reads of the transfer list.
    private inline fun <T> updateLink(uri: String, action: () -> T): T =
        synchronized(documentLock(uri)) { synchronized(lock, action) }

    private fun account(): String? = CloudSessionStore(context).currentAccount()

    fun ownsSession(owner: String): Boolean = account() == owner

    // Revoking a pin should not destroy the owner's recent drawing or transfer it to the next login.
    private val detachedOwners get() =
        context.getSharedPreferences("detached-cloud-originals", Context.MODE_PRIVATE)

    /** Take one snapshot per background operation. Never retain across an account change. */
    fun accessibleOrigins(): (Uri) -> Boolean {
        val directory = root.canonicalFile
        val user = runCatching { account() }.getOrNull()
        val recoveryRoot = user?.let { recovery.accountRoot(it).canonicalFile }
        val owned = runCatching {
            if (user == null) return@runCatching emptySet<File>()
            val rows = synchronized(lock) { read() }
            val origins = (0 until rows.length()).asSequence().map(rows::getJSONObject)
                .filter { it.optString("account") == user }.map { it.getString("uri") }
            val detached = detachedOwners.all.filterValues { it == user }.keys
            (origins + detached).map(Uri::parse)
                .filter { it.scheme == "file" }
                .mapNotNull { it.path?.let(::File)?.canonicalFile }
                .filter { it.parentFile == directory }
                .toSet()
        }.getOrDefault(emptySet())
        return { uri ->
            uri.scheme != "file" || runCatching {
                allowsOriginal(directory, File(requireNotNull(uri.path)), owned, recoveryRoot)
            }.getOrDefault(false)
        }
    }

    fun canAccessOriginal(uri: Uri): Boolean = accessibleOrigins()(uri)

    fun isRecovery(file: File) = recovery.contains(file)

    fun recoveryFiles(): List<File> {
        if (!recovery.exists()) return emptyList()
        val owner = runCatching { account() }.getOrNull() ?: return emptyList()
        return recovery.files(owner)
    }

    /** Resolve the source owner before saving. A session switch must never turn a
     * cloud original into a device-wide copy, even if the sync link was retired. */
    fun recoveryStore(target: Uri): LocalDrawings {
        val source = target.takeIf { it.scheme == "file" }?.let { File(requireNotNull(it.path)).canonicalFile }
        if (source == null || !source.toPath().startsWith(root.canonicalFile.toPath())) {
            return LocalDrawings(File(context.filesDir, "drawings"))
        }
        val owner = account() ?: error("Bu çizimin hesabına yeniden giriş yapın.")
        if (recovery.contains(source)) return recovery.priorStore(owner, source)
        // The durable link key preserves Android's original path spelling.
        val uri = target.toString()
        val project = synchronized(lock) {
            val rows = read()
            val link = (0 until rows.length()).asSequence().map(rows::getJSONObject).firstOrNull {
                it.optString("account") == owner && it.optString("uri") == uri
            }
            if (link != null) link.getString("project")
            else {
                check(detachedOwners.getString(uri, null) == owner) { "Oturum değişti." }
                // Older detached originals lack a project ID. Isolate each by its own URI.
                detachedOwners.getString("project:$uri", null) ?: uri
            }
        }
        return recovery.store(owner, project)
    }

    private fun flowStamp(row: JSONObject) =
        listOf(
                row.optString("state"),
                row.optString("operation"),
                row.optString("baseVersion"),
                row.optString("updated"),
                row.optString("error"),
            )
            .joinToString("|")

    fun clearFinishedFlow() =
        synchronized(lock) {
            val user = account() ?: return@synchronized emptyList<SyncFlowEntry>()
            val rows = read()
            val remaining = JSONArray()
            var changed = false
            for (i in 0 until rows.length()) {
                val row = rows.getJSONObject(i)
                if (row.getString("account") != user) continue
                val state = row.optString("state")
                if (
                    (state == "synced" || state == "cancelled") &&
                        row.optString("error").isEmpty() &&
                        row.getString("id") !in transferring
                ) {
                    val stamp = flowStamp(row)
                    if (row.optString("hiddenFlow") != stamp) {
                        row.put("hiddenFlow", stamp)
                        changed = true
                    }
                } else remaining.put(row)
            }
            // Presentation metadata only: keep links, snapshots and remote state intact.
            if (changed) write(rows)
            flowSnapshot(user) { remaining }
        }

    private val flowCache = SyncFlowCache()

    fun flow(): List<SyncFlowEntry> = synchronized(lock) {
        flowSnapshot(account()) { read() }
    }

    // Under the index lock, reuse the remaining rows from clearFinishedFlow.
    private fun flowSnapshot(user: String?, load: () -> JSONArray) =
        flowCache.snapshot(indexRevision, user, transferring.toSet(), progress.toMap()) {
            val rows = load()
            (0 until rows.length()).asSequence()
                .map(rows::getJSONObject)
                .filter {
                    it.getString("account") == user &&
                        (!it.has("hiddenFlow") || it.optString("hiddenFlow") != flowStamp(it))
                }
                .map {
                    val bytes = it.optLong("bytes", -1L)
                    SyncFlowRecord(
                        it.getString("id"),
                        it.getString("name"),
                        it.optString("state"),
                        it.optString("error"),
                        it.optLong("updated"),
                        if (bytes >= 0) bytes else Uri.parse(it.getString("uri")).path
                            ?.let { path -> File(path).length() } ?: 0,
                        it.optString("operation"),
                        it.optString("baseVersion").takeIf(String::isNotBlank)?.let { id ->
                            SyncVersion(id, it.optInt("versionNumber").takeIf { n -> n > 0 },
                                it.optLong("uploadedAt").takeIf { time ->
                                    time > 0 && it.optString("uploadedVersion") == id
                                })
                        },
                    )
                }
                .sortedByDescending { it.updated }
                .toList()
        }

    // Backfill old links and upload receipts without transferring any drawing content.
    fun refreshFlowVersions(client: GatewayClient, missing: Map<String, String>) {
        val owner = client.accountId
        fun selected(rows: JSONArray) = (0 until rows.length()).map(rows::getJSONObject).filter {
            it.optString("account") == owner && it.optString("state") == "synced" &&
                it.optString("fileId").isNotBlank() &&
                missing[it.optString("id")] == it.optString("baseVersion")
        }
        fun key(row: JSONObject) = row.getString("fileId") to row.getString("baseVersion")
        fun location(row: JSONObject) = row.getString("project") to row.optString("folder", "root")
        val groups = synchronized(lock) {
            if (account() != owner) return
            selected(read()).groupBy(::location)
        }
        for ((where, links) in groups) {
            if (client.accountId != owner || account() != owner) return
            val result = runCatching {
                client.syncVersions(where.first, where.second, links.map(::key).toSet())
            }.getOrNull() ?: continue
            synchronized(lock) {
                if (account() != owner) return
                val rows = read()
                var changed = false
                for (row in selected(rows)) {
                    if (location(row) != where) continue
                    val version = result[key(row)] ?: continue
                    row.put("uploadedAt", version.created).put("uploadedVersion", version.id)
                    version.number?.let { row.put("versionNumber", it) }
                    changed = true
                }
                if (changed) write(rows)
            }
        }
    }

    fun retry(id: String): String {
        var operation = ""
        synchronized(lock) {
            change(id) { row ->
                check(row.getString("account") == account()) { "Oturum değişti." }
                check(row.optString("state") != "conflict") { "Önce sürüm çakışmasını çözün." }
                check(id !in transferring) { "Yükleme zaten sürüyor." }
                check(row.optString("state") in setOf("pending", "error", "cancelled"))
                operation = row.getString("operation")
                if (row.optString("state") == "cancelled") row.put("state", "pending")
                row.put("error", "")
                    .put("updated", System.currentTimeMillis())
                    .put("manualRequested", System.currentTimeMillis())
                // Keep operation, hash and snapshot: server receipt makes retries idempotent.
            }
        }
        check(operation.isNotBlank()) { "Yükleme kaydı bulunamadı." }
        scheduleWork(context)
        return operation
    }

    // A tap authorizes only this immutable snapshot, never a subsequent edit or folder sync.
    fun uploadNow(id: String) {
        val operation = retry(id)
        if (!SyncNetworkPolicy.allows(context, manual = true)) return
        syncLock.lock()
        try {
            if (operationCancelled(id, operation)) return
            val client = GatewayClient(CLOUD_ORIGIN)
            val session = CloudSessionStore(context).loadFor(client) ?: return
            client.restoreSession(session)
            synchronizeLocked(client, { false }, manualOperation = operation)
        } finally {
            syncLock.unlock()
        }
    }

    fun cancel(id: String) =
        synchronized(lock) {
            change(id) { row ->
                check(row.getString("account") == account()) { "Oturum değişti." }
                check(row.optString("state") in setOf("pending", "error", "conflict")) {
                    "Bu işlem artık beklemiyor."
                }
                row.put("state", "cancelled")
                    .put("error", "")
                    .put("updated", System.currentTimeMillis())
            }
        }

    private fun operationCancelled(id: String, operation: String): Boolean =
        synchronized(lock) {
            val rows = read()
            val row =
                (0 until rows.length()).asSequence().map(rows::getJSONObject).firstOrNull {
                    it.getString("id") == id
                }
            row == null ||
                row.optString("state") == "cancelled" ||
                row.optString("operation") != operation ||
                row.optString("account") != account()
        }

    fun details(uri: Uri): List<Pair<String, String>> =
        synchronized(lock) {
            val user = account()
            val rows = read()
            val row =
                (0 until rows.length()).asSequence().map(rows::getJSONObject).firstOrNull {
                    it.getString("account") == user && it.getString("uri") == uri.toString()
                }
                    ?: return@synchronized listOf(
                        "Depolama" to ui("Cihaz"),
                        "Bulut bağlantısı" to ui("Bağlı değil"),
                    )
            listOf(
                "Depolama" to ui("Bulut ve cihaz"),
                "Bulut alanı" to
                    (if (row.getString("project") == "personal") ui("Kişisel Alan")
                    else row.getString("project")),
                "Bulut sürümü" to
                    (row.optInt("versionNumber").takeIf { it > 0 }?.let { "V$it" } ?: ui("Bilgi yok")),
                "Klasör" to row.optString("folder", "root"),
                "Bulut sürüm kimliği" to row.optString("baseVersion", ui("Henüz yüklenmedi")),
                "Senkronizasyon" to
                    when (row.optString("state")) {
                        "synced" -> ui("Güncel")
                        "pending" -> ui("Yükleme bekliyor")
                        "conflict" -> ui("Sürüm çakışması")
                        else -> ui("Bekliyor")
                    },
            )
        }

    fun linkRevision() = indexRevision

    // A missing entry is local-only. An empty digest is linked but not confirmed current.
    fun recentLinks(files: List<LocalDrawing>): Map<File, String> {
        val user = account() ?: return emptyMap()
        val rows = synchronized(lock) { read() }
        val byUri = (0 until rows.length()).asSequence().map(rows::getJSONObject)
            .filter { it.optString("account") == user }
            .associateBy { it.optString("uri") }
        val origins = context.getSharedPreferences("drawing-origins", Context.MODE_PRIVATE)
        return buildMap {
            for (entry in files) {
                val uri = Uri.fromFile(entry.file).toString()
                val row = byUri[origins.getString(uri, uri) ?: uri] ?: continue
                val confirmed = row.optString("state") == "synced" && row.optString("error").isEmpty() &&
                    row.optString("fileId").isNotEmpty() && row.optString("baseVersion").isNotEmpty()
                put(entry.file, if (confirmed) row.optString("syncedHash") else "")
            }
        }
    }

    fun linked(uri: Uri): Boolean =
        synchronized(lock) {
            val user = account()
            val rows = read()
            (0 until rows.length()).asSequence().map(rows::getJSONObject).any {
                it.getString("account") == user && it.getString("uri") == uri.toString()
            }
        }

    private fun copy(uri: Uri, target: File) {
        val copied = requireNotNull(context.contentResolver.openAssetFileDescriptor(uri, "r")).use { source ->
            val expected = source.length.takeIf { it >= 0 }
            source.createInputStream().use { input ->
                target.outputStream().use { out ->
                    val bytes = copyDrawing(input, out, expected, target)
                    out.fd.sync()
                    bytes
                }
            }
        }
        require(copied > 0 && target.length() == copied) { "DWG kopyalanamadı." }
    }

    internal fun photoLinks(owner: String): Map<String, Pair<String, String>> = synchronized(lock) {
        if (owner.isBlank() || owner != account()) return@synchronized emptyMap()
        val rows = read()
        buildMap {
            for (i in 0 until rows.length()) {
                val row = rows.getJSONObject(i)
                if (row.optString("account") == owner && row.hasConfirmedFile()) {
                    put(row.getString("uri"), row.getString("project") to row.getString("fileId"))
                }
            }
        }
    }

    fun markupLink(uri: String, owner: String): Pair<String, String>? = synchronized(lock) {
        if (owner.isBlank() || account() != owner) return@synchronized null
        val rows = read()
        (0 until rows.length()).asSequence().map(rows::getJSONObject)
            .firstOrNull { it.optString("uri") == uri && it.optString("account") == owner &&
                it.hasConfirmedFile() }
            ?.let { it.getString("project") to it.getString("fileId") }
    }

    fun recordBinding(uri: Uri, revision: String? = null, includePending: Boolean = false): Map<String, String> =
        synchronized(lock) {
            val user = account() ?: return@synchronized emptyMap()
            val rows = read()
            val owned = (0 until rows.length()).asSequence().map(rows::getJSONObject)
                .filter { it.getString("account") == user }
            val source = owned.firstOrNull { it.getString("uri") == uri.toString() }
                ?: revision?.takeIf { it.isNotBlank() }?.let { hash ->
                    owned.filter { it.optString("syncedHash") == hash && it.optString("baseVersion").isNotBlank() }
                        .singleOrNull()
                }
            source?.let {
                    val confirmed = it.hasConfirmedFile()
                    mapOf(
                        "_project" to it.getString("project"),
                        "_version" to if (confirmed) it.optString("baseVersion") else "",
                        "_fileVersion" to (it.optInt("versionNumber").takeIf { n -> confirmed && n > 0 }
                            ?.let { n -> "V$n" } ?: ""),
                        "_syncedHash" to it.optString("syncedHash"),
                        "_owner" to user.orEmpty(),
                    )
                        .let { link ->
                            if (includePending && it.optString("state") == "pending")
                                link + ("_queuedHash" to it.optString("hash"))
                            else link
                        }
                } ?: emptyMap()
        }

    fun destination(uri: Uri): CloudDestination? =
        synchronized(lock) {
            val user = account()
            val rows = read()
            (0 until rows.length()).asSequence()
                .map(rows::getJSONObject)
                .firstOrNull {
                    it.getString("account") == user && it.getString("uri") == uri.toString()
                }
                ?.let { CloudDestination(it.getString("project"), it.optString("folder", "root"), user) }
        }

    // Only clean up files created by this attempt. The previous snapshot may still be in flight.
    private inline fun stageCopy(target: File, persist: () -> Unit) {
        // The orphan collector must skip an unpublished snapshot, but only for this process.
        // After a crash an unreferenced snapshot is collectible on the very next sync.
        synchronized(lock) {
            if (!target.createNewFile()) throw java.io.IOException("Yeni kopya oluşturulamadı.")
            staging.add(target.path)
        }
        var committed = false
        try {
            persist()
            committed = true
        } finally {
            synchronized(lock) { staging.remove(target.path) }
            if (!committed) {
                target.delete()
                CadTextGlyphs.sidecar(target).delete()
            }
        }
    }

    // Keep this token in memory only. A save may finish after a sign-out,
    // a link replacement, or another upload to the same local URI.
    internal class SaveLink(
        private val session: String,
        private val generation: Long,
        row: JSONObject,
    ) {
        private val keys = listOf("account", "uri", "id", "operation", "project", "folder",
            "fileId", "baseVersion", "state", "hash", "syncedHash", "pendingDownload")
        private val identity = keys.map { row.optString(it) }

        fun requireCurrent(token: String?, entry: JSONObject?) {
            check(token == session && CloudSessionStore.changes.value == generation) { "Oturum değişti." }
            check(entry != null && keys.map { entry.optString(it) } == identity) {
                "Dosya değişmiş. Yeniden açın."
            }
        }
    }

    fun captureSaveLink(uri: Uri, session: String?, generation: Long): SaveLink? {
        if (session == null) return null
        val sessions = CloudSessionStore(context)
        check(sessions.sessionRevision() == session && CloudSessionStore.changes.value == generation) {
            "Oturum değişti."
        }
        val owner = account() ?: return null
        val snapshot = synchronized(lock) {
            val rows = read()
            (0 until rows.length()).asSequence().map(rows::getJSONObject).firstOrNull {
                it.getString("account") == owner && it.getString("uri") == uri.toString()
            }
        } ?: return null
        val row = checkNotNull(recoverDownload(snapshot)) { "Dosya değişmiş. Yeniden açın." }
        return SaveLink(session, generation, row).also { it.requireCurrent(sessions.sessionRevision(), row) }
    }

    fun enqueue(
        uri: Uri,
        name: String,
        source: File? = null,
        destination: CloudDestination? = null,
        linkedOnly: Boolean = false,
        expected: DisplayedShare? = null,
        savedLink: SaveLink? = null,
    ) {
        val sessions = CloudSessionStore(context)
        val token = sessions.sessionRevision()
        if (savedLink != null) require(linkedOnly && expected != null && expected.binding.uri == uri.toString())
        check(expected == null || expected.current()) { "Oturum değişti." }
        val user = account() ?: if (linkedOnly && savedLink == null) return else error("Buluta yüklemek için giriş yapın.")
        check(destination?.owner == null || destination.owner == user) { "Oturum değişti." }
        destination?.newName?.let { newName ->
            require(destination.approved == null && validNewDrawingName(newName, name)) {
                "Farklı bir DWG dosya adı girin."
            }
        }
        destination?.approved?.folder?.let { folder ->
            check(folder == destination.folder) { "Dosya değişti; yeniden deneyin." }
        }
        check(canAccessOriginal(uri)) { "Oturum değişti." }
        fun find(rows: JSONArray) = (0 until rows.length()).asSequence().map(rows::getJSONObject)
            .firstOrNull { it.getString("account") == user && it.getString("uri") == uri.toString() }
        val previous = synchronized(lock) { find(read()) }
        savedLink?.requireCurrent(token, previous)
        if (previous == null && linkedOnly) return
        if (destination != null && previous != null) {
            check(destination.newName == null && destination.approved == null &&
                destination.project == previous.getString("project") &&
                destination.folder == previous.optString("folder", "root")
            ) { "Dosya değişti; yeniden deneyin." }
        }
        val operation = java.util.UUID.randomUUID().toString().replace("-", "")
        val snapshot = File(root, "$operation.dwg")
        stageCopy(snapshot) {
            copy(source?.let(Uri::fromFile) ?: uri, snapshot)
            val hash = CadTextGlyphs.sha256(snapshot)
            updateLink(uri.toString()) {
                expected?.verify(hash)
                check(user == account()) { "Oturum değişti." }
                val rows = read()
                val current = find(rows)
                savedLink?.requireCurrent(token, current)
                check(current?.optString("id") == previous?.optString("id") &&
                    current?.optString("operation") == previous?.optString("operation") &&
                    current?.optString("baseVersion") == previous?.optString("baseVersion")
                ) { "Dosya değişti; yeniden deneyin." }
                val row = current ?: JSONObject()
                    .put("id", java.util.UUID.randomUUID().toString())
                    .put("account", user)
                    .put("uri", uri.toString())
                    .put("name", destination?.newName ?: name)
                    .put("project", destination?.project ?: "personal")
                    .put("folder", destination?.folder ?: "root")
                    .also { rows.put(it) }
                if (destination?.approved != null) {
                    check(current == null && destination.approved.name.equals(name, true)) {
                        "Dosya değişti; yeniden deneyin."
                    }
                    row.approveRevision(destination.approved)
                }
                if (
                    (row.optString("state") == "pending" && row.optString("hash") == hash) ||
                        (row.optString("state") == "synced" && row.optString("syncedHash") == hash) ||
                        (row.optString("state") == "pull" && row.optString("hash") == hash)
                ) {
                    return
                }
                if (row.optJSONObject("pendingDownload")?.optString("syncedHash") == hash) return
                val conflict = row.optString("state") in setOf("conflict", "pull") || row.has("pendingDownload")
                row.remove("pendingDownload")
                row.put("snapshot", snapshot.path)
                    .put("operation", operation)
                    .put("hash", hash)
                    .put("bytes", snapshot.length())
                    .put("state", if (conflict) "conflict" else "pending")
                    .put("error", "")
                    .put("updated", System.currentTimeMillis())
                // Only the small queue index is committed under the session lock.
                sessions.publishIfCurrent(token) {
                    expected?.verify(hash)
                    write(rows)
                }
            }
        }
        scheduleWork(context)
    }

    /** A cloud original lives in durable storage, never the disposable render cache. */
    fun bind(
        client: GatewayClient,
        project: String,
        drawing: CloudDrawing,
        source: File,
        folder: String = "root",
        folderOnly: Boolean = false,
        checkSelection: () -> Unit = {},
    ): Uri {
        val owner = client.accountId
        check(account() == owner) { "Oturum değişti." }
        fun existing(rows: JSONArray): JSONObject? {
            val row = (0 until rows.length()).asSequence().map(rows::getJSONObject).firstOrNull {
                it.getString("account") == owner && it.hasConfirmedFile() && it.optString("fileId") == drawing.id &&
                    it.getString("project") == project
            }
            if (!folderOnly && row != null && row.optBoolean("folderOnly")) {
                // An explicit file selection outlives any enclosing folder subscription.
                row.remove("folderOnly")
                write(rows)
            }
            return row
        }
        val prior = synchronized(lock) {
            checkSelection()
            existing(read())
        }
        if (prior != null) {
            val uri = Uri.parse(prior.getString("uri"))
            if ((prior.optString("state") == "pull" || (prior.optString("state") == "synced" &&
                prior.getString("baseVersion") != drawing.version)) && activeUri != uri.toString()
            ) {
                // Recheck the actual head: a delayed folder listing may precede a newer local pull.
                pull(client, prior)
            }
            return uri
        }
        val id = java.util.UUID.randomUUID().toString()
        val target = File(root, "$id.dwg")
        val original = Uri.fromFile(target)
        stageCopy(target) {
            copy(Uri.fromFile(source), target)
            CadTextGlyphs.copySidecar(source, target)
            val row = JSONObject()
                .put("id", id)
                .put("account", owner)
                .put("uri", original.toString())
                .put("project", project)
                .put("folder", folder)
                .put("fileId", drawing.id)
                .put("state", "synced")
            if (folderOnly) row.put("folderOnly", true)
            row.recordCloudVersion(drawing, CadTextGlyphs.sha256(target))
            synchronized(lock) {
                check(account() == owner) { "Oturum değişti." }
                checkSelection()
                val rows = read()
                existing(rows)?.let { return Uri.parse(it.getString("uri")) }
                write(rows.put(row))
            }
        }
        scheduleWork(context)
        return original
    }

    fun files(owner: String, project: String, folder: String): List<CloudDrawing> {
        if (account() != owner) return emptyList()
        return offlineDrawings(synchronized(lock) { read() }, owner, project, folder) { value ->
            Uri.parse(value).takeIf { it.scheme == "file" }?.path?.let(::File)
                ?.takeIf(File::isFile)?.length()
        }
    }

    private fun prepareDetach(row: JSONObject, owners: android.content.SharedPreferences.Editor) {
        check(row.optString("state") == "synced" && row.optString("error").isEmpty()) {
            "Bekleyen değişiklikler eşitlenmeden çevrimdışı kopya kaldırılamaz."
        }
        val uri = row.getString("uri")
        check(activeUri != uri) { "Önce açık çizimi kapatın." }
        val original = Uri.parse(uri)
        // Keep originals referenced by recents, including the owner and project of any later recovery.
        if (original.scheme == "file" && original.path?.let(::File)?.parentFile == root) {
            owners.putString(uri, row.getString("account")).putString("project:$uri", row.getString("project"))
        }
    }

    /** Preflight the entire set before publishing one replacement link index. Direct
     * selections, uploads and older links with unknown provenance are left intact. */
    fun detachFolder(
        owner: String, project: String, folders: Set<String>,
        commit: (writeLinks: () -> Unit) -> Unit,
    ) {
        fun affected(row: JSONObject) = row.optString("account") == owner &&
            row.optString("project") == project && row.optString("folder") in folders &&
            row.optBoolean("folderOnly") && row.hasConfirmedFile()
        val stripes = synchronized(lock) {
            val rows = read()
            (0 until rows.length()).asSequence().map(rows::getJSONObject)
                .filter(::affected).map { documentStripe(it.getString("uri")) }.toSortedSet()
        }
        // A pull may already be replacing an original. Wait outside the index lock.
        // Ascending stripe order prevents two overlapping removals from deadlocking.
        withDocumentLocks(stripes.iterator()) {
            synchronized(lock) {
                check(account() == owner) { "Oturum değişti." }
                val rows = read()
                val retained = JSONArray()
                val owners = detachedOwners.edit()
                for (i in 0 until rows.length()) {
                    val row = rows.getJSONObject(i)
                    if (affected(row)) {
                        check(documentStripe(row.getString("uri")) in stripes) {
                            "Dosya değişti; yeniden deneyin."
                        }
                        prepareDetach(row, owners)
                    } else retained.put(row)
                }
                commit {
                    if (retained.length() != rows.length()) {
                        check(owners.commit())
                        write(retained)
                    }
                }
            }
        }
    }

    fun stopOffline(project: String, file: String, owner: String? = null) {
        val user = account()
        check(owner == null || user == owner) { "Oturum değişti." }
        if (user == null) return
        val uri = synchronized(lock) {
            val rows = read()
            (0 until rows.length()).asSequence().map(rows::getJSONObject).firstOrNull {
                it.optString("account") == user && it.optString("project") == project &&
                    it.hasConfirmedFile() && it.optString("fileId") == file
            }?.getString("uri")
        } ?: return
        updateLink(uri) {
            check(account() == user) { "Oturum değişti." }
            val rows = read()
            for (i in rows.length() - 1 downTo 0) {
                val row = rows.getJSONObject(i)
                if (
                    row.getString("account") == user &&
                        row.getString("project") == project &&
                        row.hasConfirmedFile() && row.optString("fileId") == file && row.getString("uri") == uri
                ) {
                    val owners = detachedOwners.edit()
                    prepareDetach(row, owners)
                    check(owners.commit())
                    rows.remove(i)
                }
            }
            write(rows)
        }
    }

    fun cached(project: String, file: String, owner: String? = null): Uri? =
        synchronized(lock) {
            val user = account()
            if (owner != null && user != owner) return@synchronized null
            val rows = read()
            (0 until rows.length()).asSequence()
                .map(rows::getJSONObject)
                .firstOrNull {
                    it.getString("account") == user &&
                        it.getString("project") == project &&
                        it.hasConfirmedFile() && it.optString("fileId") == file
                }
                ?.getString("uri")
                ?.let(Uri::parse)
                ?.takeIf { it.scheme == "file" && File(it.path!!).isFile }
        }

    fun fileStates(project: String): Map<String, String> =
        synchronized(lock) {
            val user = account()
            val rows = read()
            (0 until rows.length())
                .map(rows::getJSONObject)
                .filter {
                    it.getString("account") == user &&
                        it.getString("project") == project &&
                        it.hasConfirmedFile()
                }
                .associate {
                    it.getString("fileId") to
                        when {
                            it.optString("error").isNotEmpty() -> "error"
                            it.optString("state") == "synced" -> "offline"
                            else -> "sync"
                        }
                }
        }

    fun folderStates(project: String, folders: List<CloudFolder>): Map<String, String> =
        synchronized(lock) {
            val user = account()
            val rows = read()
            val parents = folders.associate { it.id to it.parent }
            val result = mutableMapOf<String, String>()
            for (i in 0 until rows.length()) {
                val row = rows.getJSONObject(i)
                if (row.getString("account") != user || row.getString("project") != project)
                    continue
                val status =
                    if (row.optString("error").isNotEmpty()) "error"
                    else if (row.optString("state") == "synced") "offline" else "sync"
                var folder = row.optString("folder", "root")
                val visited = mutableSetOf<String>()
                while (folder.isNotEmpty() && visited.add(folder)) {
                    val previous = result[folder]
                    if (
                        previous == null ||
                            status == "error" ||
                            (status == "sync" && previous != "error")
                    )
                        result[folder] = status
                    folder = parents[folder] ?: ""
                }
            }
            result
        }

    fun status(): String =
        synchronized(lock) {
            val user = account() ?: return@synchronized ""
            val rows = read()
            val items =
                (0 until rows.length()).map(rows::getJSONObject).filter {
                    it.getString("account") == user
                }
            val failed = items.firstOrNull { it.optString("error").isNotEmpty() }
            if (failed != null) "${failed.getString("name")} · ${uiMessage(failed.optString("error"))}"
            else {
                val pending = items.count { it.optString("state") == "pending" }
                if (pending > 0) ui("Yükleme bekliyor") + " · $pending" else ""
            }
        }

    fun conflicts(): List<SyncConflictEntry> =
        synchronized(lock) {
            val user = account()
            val rows = read()
            (0 until rows.length())
                .map(rows::getJSONObject)
                .filter { it.getString("account") == user && it.optString("state") == "conflict" }
                .map {
                    SyncConflictEntry(
                        it.getString("id"), it.getString("name"), it.getString("operation"),
                        it.getString("project"), it.optString("folder", "root"),
                        it.optString("fileId").takeIf { id ->
                            id.isNotBlank() && it.optString("syncedHash").isNotEmpty()
                        },
                    )
                }
        }

    fun resolve(
        client: GatewayClient, conflict: SyncConflictEntry, keepLocal: Boolean,
        head: CloudDrawing?, newName: String = "",
        stageBackup: (File, String, File) -> LocalDrawing = ::stagePhoneCopy,
    ) {
        val id = conflict.id
        val sessions = CloudSessionStore(context)
        val session = sessions.sessionRevision()
        val row =
            synchronized(lock) {
                val rows = read()
                (0 until rows.length()).asSequence().map(rows::getJSONObject).first { it.getString("id") == id }
            }
        check(row.getString("account") == client.accountId && account() == client.accountId) {
            "Oturum değişti."
        }
        check(row.getString("operation") == conflict.operation && row.optString("state") == "conflict") {
            "Dosya değişti; yeniden deneyin."
        }
        if (conflict.linkedFile != null) {
            require(head?.id == conflict.linkedFile)
        } else {
            require(keepLocal)
            if (head == null) require(validNewDrawingName(newName, conflict.name)) {
                "Farklı bir DWG dosya adı girin."
            } else {
                require(head.name.equals(conflict.name, true))
                require(head.folder == null || head.folder == conflict.folder)
            }
        }
        fun checkChoice(current: JSONObject) {
            check(
                current.optString("account") == client.accountId && account() == client.accountId &&
                    current.optString("operation") == row.optString("operation") &&
                    current.optString("state") == "conflict"
            ) {
                "Dosya değişti; yeniden deneyin."
            }
        }
        if (keepLocal) {
            change(id) { current ->
                checkChoice(current)
                if (head != null) current.approveRevision(head)
                else {
                    current.put("name", newName)
                    for (key in listOf("fileId", "baseVersion", "versionNumber", "approvedRevision"))
                        current.remove(key)
                }
                current
                    .put("operation", java.util.UUID.randomUUID().toString().replace("-", ""))
                    .put("state", "pending")
                    .put("error", "")
            }
        } else {
            // The user's phone copy must not be visible until both the exact conflict and
            // the authorizing session are revalidated. Stage it on the same private volume.
            val stagingDir = java.nio.file.Files.createTempDirectory(root.toPath(), "conflict-").toFile()
            try {
                val name = row.getString("name").substringBeforeLast('.') + " - " + ui("Telefon") + ".dwg"
                val staged = stageBackup(stagingDir, recoveryDrawingName(name), File(row.getString("snapshot")))
                val hash = row.getString("hash")
                check(staged.file.parentFile?.name == hash && staged.file.length() == staged.bytes &&
                    CadTextGlyphs.sha256(staged.file) == hash) {
                    "Yükleme kopyası doğrulanamadı; orijinal DWG korunuyor."
                }
                val folder = File(context.filesDir, "drawings/$hash")
                check(folder.isDirectory || folder.mkdirs())
                change(id) { current ->
                    checkChoice(current)
                    sessions.publishIfCurrent(session) {
                        val destination = File(folder, staged.name)
                        check(!CadTextGlyphs.sidecar(destination).exists()) { "Dosya değişmiş. Yeniden açın." }
                        // Both paths live under filesDir. Android can deny hard links even
                        // on this volume. Rename the verified copy without REPLACE_EXISTING.
                        java.nio.file.Files.move(staged.file.toPath(), destination.toPath())
                    }
                    // Retain the last confirmed cloud digest until the download commits.
                    current.put("state", "pull").put("error", "")
                }
            } finally {
                stagingDir.deleteRecursively()
            }
        }
        scheduleWork(context)
    }

    fun synchronize(client: GatewayClient, cancelled: () -> Boolean): Boolean {
        if (!syncLock.tryLock()) return true
        try {
            return synchronizeLocked(client, cancelled)
        } finally {
            syncLock.unlock()
        }
    }

    fun shareLink(
        uri: Uri, name: String, source: File, expected: DisplayedShare,
        client: GatewayClient = GatewayClient(CLOUD_ORIGIN),
    ): String {
        check(expected.current()) { "Oturum değişti." }
        val session =
            CloudSessionStore(context).loadFor(client)
                ?: error("Link paylaşmak için önce buluta giriş yapın.")
        client.restoreSession(session)
        check(networkAllowed()) {
            "Link paylaşmak için internet bağlantısı ve eşitleme izni gerekiyor."
        }
        syncLock.lock()
        try {
            check(account() == client.accountId) { "Oturum değişti. Yeniden giriş yapın." }
            synchronized(lock) {
                val rows = read()
                check(
                    (0 until rows.length()).asSequence().map(rows::getJSONObject).none {
                        it.getString("account") == client.accountId &&
                            it.getString("uri") == uri.toString() &&
                            (it.optString("state") == "conflict" || it.has("pendingDownload"))
                    }
                ) {
                    "Link paylaşmadan önce sürüm çakışmasını çözün."
                }
            }
            enqueue(uri, name, source, expected = expected)
            synchronizeLocked(client, { !expected.current() }, uri.toString(), expectedShare = expected)
            val row =
                synchronized(lock) {
                    val rows = read()
                    (0 until rows.length()).asSequence().map(rows::getJSONObject).firstOrNull {
                        it.getString("account") == client.accountId &&
                            it.getString("uri") == uri.toString()
                    }
                } ?: error("Dosyanın bulut bağlantısı bulunamadı.")
            check(row.optString("state") == "synced" && !row.has("pendingDownload") &&
                row.optString("error").isEmpty()) {
                row.optString("error").ifEmpty {
                    "Dosya yüklenemedi. Bulut alanınızı ve bağlantınızı kontrol edin."
                }
            }
            check(account() == client.accountId) { "Oturum değişti." }
            expected.verify(row.optString("syncedHash"))
            return client.shareLink(row.getString("project"), row.getString("fileId"))
        } finally {
            syncLock.unlock()
        }
    }

    // Invoked by the open worker after the previous viewer has been released.
    fun refreshForOpen(uri: Uri, currentRequest: () -> Boolean) {
        awaitPublication(uri)
        if (!currentRequest()) return
        val client = GatewayClient(CLOUD_ORIGIN)
        val session = CloudSessionStore(context).loadFor(client) ?: return
        val user = JSONObject(session).optString("account")
        val row = synchronized(lock) {
            val rows = read()
            (0 until rows.length()).asSequence().map(rows::getJSONObject).firstOrNull {
                it.optString("uri") == uri.toString() && it.optString("account") == user &&
                    OpenDrawing.shouldRefresh(
                        uri.toString(), activeUri, it.optString("state"), it.optString("fileId")
                    )
            }
        } ?: return
        if (!currentRequest()) return
        OpenDrawing.refreshIfOnline(SyncNetworkPolicy.allows(context, manual = true)) {
            client.restoreSession(session, offline = true)
            pull(client, row, currentRequest)
        }
    }

    // A process may stop after replacing the DWG but before the index commit.
    // Reconcile only this exact link while excluding another publication to its URI.
    private fun recoverDownload(snapshot: JSONObject): JSONObject? {
        val receipt = snapshot.optJSONObject("pendingDownload") ?: return snapshot
        val uri = Uri.parse(snapshot.getString("uri"))
        return synchronized(documentLock(uri.toString())) {
            val temp = if (uri.scheme == "file") null else File.createTempFile("verify-", ".dwg", root)
            val actual = try {
                val file = temp?.also { copy(uri, it) } ?: File(requireNotNull(uri.path))
                CadTextGlyphs.sha256(file)
            } finally {
                temp?.delete()
            }
            synchronized(lock) {
                val rows = read()
                val current = (0 until rows.length()).asSequence().map(rows::getJSONObject)
                    .singleOrNull { it.optString("id") == snapshot.getString("id") } ?: return null
                if (account() != current.optString("account") ||
                    listOf("account", "uri", "project", "fileId", "operation", "state", "baseVersion",
                        "syncedHash", "hash", "pendingDownload").any { current.optString(it) != snapshot.optString(it) }
                ) return null
                if (actual == receipt.getString("syncedHash")) {
                    val drawing = CloudDrawing(current.getString("fileId"), receipt.getString("baseVersion"),
                        receipt.getString("name"), receipt.getLong("bytes"),
                        receipt.optInt("versionNumber").takeIf { it > 0 },
                        receipt.optLong("uploadedAt").takeIf { it > 0 },
                        receipt.optString("folder").takeIf { it.isNotEmpty() })
                    current.recordCloudVersion(drawing, actual)
                    current.put("state", "synced").put("updated", System.currentTimeMillis())
                } else if (actual != receipt.getString("before")) {
                    // An independent local edit needs the conflict path, never an automatic upload.
                    return current
                }
                current.remove("pendingDownload")
                write(rows)
                current
            }
        }
    }

    private fun pull(
        client: GatewayClient,
        snapshot: JSONObject,
        currentRequest: (() -> Boolean)? = null,
    ) {
        if (account() != client.accountId || snapshot.optString("account") != client.accountId) return
        val row = recoverDownload(snapshot) ?: return
        val opening = currentRequest != null
        val uri = Uri.parse(row.getString("uri"))
        val id = row.getString("id")
        val project = row.getString("project")
        val base = row.getString("baseVersion")
        val awaitingCloud = row.optString("state") == "pull"
        val digest = row.getString(if (awaitingCloud) "hash" else "syncedHash")
        val head = client.syncHead(project, row.getString("fileId"))
        fun valid(current: JSONObject) = current.optString("state") == row.optString("state") &&
            current.optString("operation") == row.optString("operation") &&
            current.optString("baseVersion") == base &&
            current.optString(if (awaitingCloud) "hash" else "syncedHash") == digest &&
            current.optString("uri") == uri.toString() && current.optString("fileId") == head.id &&
            current.optString("account") == client.accountId && account() == client.accountId
        if (!opening && activeUri == uri.toString()) {
            if (head.version != base) change(id) {
                if (valid(it)) it.put("error", "Bulutta yeni sürüm var; çizim kapatılınca indirilecek.")
            } else if (row.optString("state") == "synced" && !row.has("pendingDownload") &&
                row.optString("error").isNotEmpty()) {
                // A successful retry for this exact head supersedes a failed network check.
                // Keep the open drawing and any newer operation or recovery receipt intact.
                change(id) {
                    if (valid(it) && it.optString("project") == project && !it.has("pendingDownload") &&
                        it.optString("error") == row.optString("error")) it.put("error", "")
                }
            }
            return
        }
        if (currentRequest != null) {
            val action = OpenDrawing.afterHead(
                uri.toString(), activeUri, currentRequest(), base, head.version,
                hasError = row.optString("error").isNotEmpty(),
            )
            if (action == OpenDrawing.Action.KEEP_LOCAL &&
                (!awaitingCloud || !currentRequest() || activeUri != uri.toString())) return
        }
        val temp = if (uri.scheme == "file") null else File.createTempFile("local-", ".dwg", root)
        try {
            val local = temp?.also { copy(uri, it) } ?: File(requireNotNull(uri.path))
            if (CadTextGlyphs.sha256(local) != digest) {
                if (!opening || awaitingCloud) enqueue(uri, row.getString("name"), local, linkedOnly = true,
                    destination = CloudDestination(project, row.optString("folder", "root"), client.accountId))
                return
            }
            if (!awaitingCloud && head.version == base) {
                val moved = head.folder != null && head.folder != row.optString("folder")
                if (moved || head.name != row.optString("name") || row.optString("error").isNotEmpty())
                    change(id) { if (valid(it)) it.recordCloudVersion(head, digest) }
                return
            }
            val incoming = File.createTempFile("remote-", ".dwg", root)
            try {
                val changed = client.downloadIfChanged(project, head, incoming, digest) {} != null
                val hash = if (changed) CadTextGlyphs.sha256(incoming) else digest
                val version = client.versionDetails(project, head)
                synchronized(documentLock(uri.toString())) {
                    val current = synchronized(lock) {
                        val rows = read()
                        (0 until rows.length()).asSequence().map(rows::getJSONObject)
                            .firstOrNull { it.optString("id") == id } ?: return
                    }
                    if (!valid(current) || opening != (activeUri == uri.toString())) return
                    if (currentRequest?.invoke() == false) return
                    if (hash != digest) {
                        val receipt = JSONObject().put("before", digest)
                        receipt.recordCloudVersion(version, hash)
                        change(id) { link ->
                            check(valid(link)) { "Dosya değişmiş. Yeniden açın." }
                            link.put("pendingDownload", receipt)
                        }
                        publish(uri, incoming, digest, hash)
                    }
                    // Other documents may have changed during publication. Merge only
                    // this owner's row, even if a new session started during the copy.
                    change(id) { committed ->
                        check(committed.getString("account") == client.accountId &&
                            listOf("uri", "project", "fileId", "operation", "state", "baseVersion", "syncedHash", "hash")
                                .all { committed.optString(it) == row.optString(it) })
                        committed.remove("pendingDownload")
                        committed.recordCloudVersion(version, hash)
                        committed.put("state", "synced")
                        committed.put("updated", System.currentTimeMillis())
                    }
                    if (hash != digest && uri.scheme == "file") {
                        try {
                            CadTextGlyphs.copySidecar(incoming, File(requireNotNull(uri.path)))
                        } catch (_: Exception) {
                            // Glyph metadata is optional and digest-bound. Its failure must
                            // never turn a committed download into an upload of stale bytes.
                            android.util.Log.w("OpenCadCloudSync", "Could not refresh drawing font metadata")
                        }
                    }
                }
            } finally {
                incoming.delete()
                CadTextGlyphs.sidecar(incoming).delete()
            }
        } finally {
            temp?.delete()
        }
    }

    private fun synchronizeLocked(
        client: GatewayClient,
        cancelled: () -> Boolean,
        onlyUri: String? = null,
        manualOperation: String? = null,
        expectedShare: DisplayedShare? = null,
    ): Boolean {
        val stopped = {
            cancelled() || if (manualOperation != null) !SyncNetworkPolicy.allows(context, manual = true)
                else !networkAllowed()
        }
        if (stopped()) return true
        if (account() != client.accountId) return false
        var retry = if (onlyUri == null && manualOperation == null)
            FolderSync(context, this).synchronize(client, stopped) else false
        val rows = synchronized(lock) { read() }
        val ordered =
            (0 until rows.length()).map(rows::getJSONObject).sortedByDescending {
                it.optLong("manualRequested")
            }
        for (row in ordered) {
            if (manualOperation != null && (row.optString("operation") != manualOperation ||
                    row.optString("state") !in setOf("pending", "error"))) continue
            if (onlyUri != null && row.getString("uri") != onlyUri) continue
            if (stopped()) return true
            if (
                row.getString("account") != client.accountId ||
                    row.optString("state") in setOf("conflict", "cancelled")
            )
                continue
            val id = row.getString("id")
            if (row.optString("state") in setOf("pending", "error")) {
                expectedShare?.verify(row.optString("hash"))
            }
            try {
                if (row.optString("state") in setOf("pending", "error")) {
                    val source = File(row.getString("snapshot"))
                    check(CadTextGlyphs.sha256(source) == row.getString("hash")) {
                        "Yükleme kopyası doğrulanamadı; orijinal DWG korunuyor."
                    }
                    val metadata = row.uploadMetadata()
                    check(account() == client.accountId) { "Oturum değişti." }
                    // Creation never infers a revision from the name. A 409 goes back to the user.
                    if (stopped()) return true
                    val session = CloudSessionStore(context)
                    val operation = row.getString("operation")
                    val guard = UploadRevisionGuard()
                    transferring.add(id)
                    transferRevision.update { it + 1L }
                    val result =
                        try {
                            client.uploadDrawing(
                                row.getString("project"),
                                source,
                                metadata,
                                { percent ->
                                    if (progress.put(operation, percent) != percent)
                                        transferRevision.update { it + 1L }
                                },
                                {
                                    stopped() || synchronized(lock) {
                                        guard.cancelled(indexRevision, session.sessionRevision()) {
                                            operationCancelled(id, operation)
                                        }
                                    }
                                },
                            )
                        } finally {
                            transferring.remove(id)
                            progress.remove(operation)
                            transferRevision.update { it + 1L }
                        }
                    // The next login of this owner can recover a receipt by operation ID.
                    if (account() != client.accountId) return false
                    val uploaded = client.versionDetails(
                        row.getString("project"),
                        CloudDrawing(
                            result.getString("fileId"), result.getString("id"), row.getString("name"),
                            source.length(), result.optInt("number").takeIf { it > 0 },
                            SyncVersion.fromServer(result)?.created, row.getString("folder"),
                        ),
                    )
                    if (account() != client.accountId) return false
                    change(id) { current ->
                        check(current.getString("account") == client.accountId)
                        current
                            .put("fileId", uploaded.id)
                            .put("baseVersion", uploaded.version)
                            .put("versionNumber", uploaded.number)
                        uploaded.created?.let {
                            current.put("uploadedAt", it).put("uploadedVersion", uploaded.version)
                        }
                        current.put("syncedHash", row.getString("hash"))
                        current.remove("approvedRevision")
                        if (current.optString("operation") == row.getString("operation"))
                            current
                                .put("state", "synced")
                                .put("error", "")
                                .put("updated", System.currentTimeMillis())
                    }
                    source.delete()
                } else if (row.has("fileId")) {
                    pull(client, row)
                }
            } catch (e: Exception) {
                if (account() != client.accountId) return false
                change(id) { current ->
                    if (
                        current.optString("operation") == row.optString("operation") &&
                            current.optString("state") != "cancelled"
                    ) {
                        current.put("error", e.message ?: "Senkronizasyon tamamlanamadı.")
                        if (e is GatewayFailure && e.status == 409) current.put("state", "conflict")
                        // Keep clean download failures clean; never turn them into uploads.
                    }
                }
                if (e is GatewayFailure && e.status == 401) return false
                if (e !is GatewayFailure || e.status !in setOf(403, 409)) retry = true
            }
        }
        synchronized(lock) {
            val current = read()
            val retained =
                (0 until current.length())
                    .map { current.getJSONObject(it).optString("snapshot") }
                    .toSet() + staging
            root
                .listFiles()
                ?.filter { it.name.matches(Regex("[a-f0-9]{32}\\.dwg")) && it.path !in retained }
                ?.forEach { it.delete() }
        }
        return retry
    }

    companion object {
        private val lock = cloudIndexLock
        // Bounded stripes avoid retaining a lock for every document ever opened.
        private val documentLocks = Array(64) { Any() }
        private fun documentStripe(uri: String) = uri.hashCode() and (documentLocks.size - 1)
        private fun documentLock(uri: String) = documentLocks[documentStripe(uri)]
        private fun withDocumentLocks(stripes: Iterator<Int>, action: () -> Unit) {
            if (!stripes.hasNext()) return action()
            synchronized(documentLocks[stripes.next()]) { withDocumentLocks(stripes, action) }
        }

        // A foreground save may outlive its activity. Serialize its final source
        // check and replacement with pull even after activeUri has been cleared.
        internal fun withPublication(uri: Uri, replace: () -> Unit) {
            synchronized(documentLock(uri.toString()), replace)
        }

        // Called on the open worker after setting activeUri. A preceding provider write
        // may already have truncated the destination and must finish before staging reads.
        fun awaitPublication(uri: Uri) {
            withPublication(uri) { /* Publication barrier only. */ }
        }
        private val staging = mutableSetOf<String>()
        private val revision = MutableStateFlow(0L)
        val linkChanges = revision.asStateFlow()
        private val indexRevision get() = revision.value
        private val transferRevision = MutableStateFlow(0L)
        val transferChanges = transferRevision.asStateFlow()
        private val syncLock = java.util.concurrent.locks.ReentrantLock()
        private val progress = java.util.concurrent.ConcurrentHashMap<String, Int>()
        private val transferring = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        @Volatile var activeUri: String? = null

        const val PHOTO_JOB = 7403

        fun schedule(context: Context, replace: Boolean = false, photos: Boolean = false) {
            val scheduler = context.getSystemService(JobScheduler::class.java)
            val service = ComponentName(context, DrawingSyncService::class.java)
            if (replace) {
                scheduler.cancel(7401)
                scheduler.cancel(PERIODIC_SYNC_JOB)
                scheduler.cancel(PHOTO_JOB)
            }
            fun network(builder: JobInfo.Builder): JobInfo.Builder {
                if (SyncNetworkPolicy.wifiOnly(context) && android.os.Build.VERSION.SDK_INT >= 28)
                    return builder.setRequiredNetwork(
                        android.net.NetworkRequest.Builder()
                            .addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
                            .addTransportType(android.net.NetworkCapabilities.TRANSPORT_WIFI)
                            .build()
                    )
                return builder.setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            }
            if (photos && android.os.Build.VERSION.SDK_INT >= 31 &&
                scheduler.getPendingJob(PHOTO_JOB) == null) {
                // Quota exhaustion must not prevent registration of the durable fallback below.
                runCatching {
                    scheduler.schedule(network(JobInfo.Builder(PHOTO_JOB, service)).setExpedited(true).build())
                }
            }
            if (scheduler.getPendingJob(7401) == null)
                scheduler.schedule(
                    network(JobInfo.Builder(7401, service))
                        .setBackoffCriteria(30_000, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                        .setPersisted(true)
                        .build()
                )
            if (scheduler.getPendingJob(PERIODIC_SYNC_JOB) == null)
                scheduler.schedule(
                    network(JobInfo.Builder(PERIODIC_SYNC_JOB, service))
                        .setPeriodic(15 * 60_000L)
                        .setPersisted(true)
                        .build()
                )
        }
    }
}

private const val PERIODIC_SYNC_JOB = 7402

class DrawingSyncService : JobService() {
    private val worker = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val cancellations =
        java.util.concurrent.ConcurrentHashMap<Int, java.util.concurrent.atomic.AtomicBoolean>()

    override fun onStartJob(params: JobParameters): Boolean {
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        cancellations.put(params.jobId, cancelled)?.set(true)
        worker.execute {
            var retry = false
            try {
                // A previous process's downloads may still be too new at startup.
                if (params.jobId == PERIODIC_SYNC_JOB && !cancelled.get()) {
                    try {
                        DrawingDownloadScratch.expire(cacheDir)
                    } catch (_: SecurityException) {
                        // Retry on the next periodic run without disrupting sync.
                    }
                }
                val sessions = CloudSessionStore(this)
                val revision = sessions.sessionRevision()
                val client = GatewayClient(CLOUD_ORIGIN)
                val snapshot = sessions.loadFor(client)
                fun current() = !cancelled.get() && revision == sessions.sessionRevision()
                if (snapshot != null && current() && SyncNetworkPolicy.allows(this)) {
                    client.restoreSession(snapshot)
                    if (params.jobId == DrawingSync.PHOTO_JOB) {
                        uploadPendingPhotos(applicationContext, client, ::current)
                        return@execute
                    }
                    retry =
                        DrawingSync(this).synchronize(client) {
                            !current() || !SyncNetworkPolicy.allows(this)
                        }
                    // A pin may need the version just published by the drawing queue.
                    if (current()) kotlinx.coroutines.runBlocking {
                        val outbox = RecordOutbox(applicationContext)
                        outbox.load()
                        outbox.sync(client, ::current)
                    }
                    if (current() && uploadPendingPhotos(applicationContext, client, ::current)) retry = true
                } else if (snapshot != null) retry = true
            } catch (e: Exception) {
                retry = e !is GatewayFailure || e.status !in setOf(401, 403)
            }
            finally {
                if (!cancelled.get()) jobFinished(params, retry && params.jobId != DrawingSync.PHOTO_JOB)
                cancellations.remove(params.jobId, cancelled)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        cancellations.remove(params.jobId)?.set(true)
        return true
    }

    override fun onDestroy() {
        cancellations.values.forEach { it.set(true) }
        worker.shutdownNow()
        super.onDestroy()
    }
}
