package com.opencadcloud.bench

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.net.Uri
import android.util.AtomicFile
import java.io.File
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
)

internal data class SyncConflictEntry(val id: String, val name: String, val linked: Boolean)

/** Durable account-bound links. Network work never holds the metadata lock. */
internal class DrawingSync(
    private val context: Context,
    private val scheduleWork: (Context) -> Unit = { schedule(it) },
    private val networkAllowed: () -> Boolean = { SyncNetworkPolicy.allows(context) },
) {
    private val root = File(context.filesDir, "drawing-sync").apply { mkdirs() }
    private val index = AtomicFile(File(root, "links.json"))

    private fun read(): JSONArray =
        if (index.baseFile.exists() || File(index.baseFile.path + ".bak").exists())
            JSONArray(index.openRead().bufferedReader().use { it.readText() })
        else JSONArray()

    private fun write(rows: JSONArray) {
        indexRevision++
        index.commitContents { it.write(rows.toString().toByteArray()) }
    }

    private fun change(id: String, action: (JSONObject) -> Unit) =
        synchronized(lock) {
            val rows = read()
            for (i in 0 until rows.length()) if (rows.getJSONObject(i).getString("id") == id)
                action(rows.getJSONObject(i))
            write(rows)
        }

    private fun account(): String? =
        CloudSessionStore(context).load()?.let {
            JSONObject(it).optString("account").takeIf(String::isNotEmpty)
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
                    )
                }
                .sortedByDescending { it.updated }
                .toList()
        }

    fun retry(id: String) {
        synchronized(lock) {
            change(id) { row ->
                check(row.getString("account") == account()) { "Oturum değişti." }
                check(row.optString("state") != "conflict") { "Önce sürüm çakışmasını çözün." }
                check(id !in transferring) { "Yükleme zaten sürüyor." }
                if (row.optString("state") == "cancelled") row.put("state", "pending")
                row.put("error", "")
                    .put("updated", System.currentTimeMillis())
                    .put("manualRequested", System.currentTimeMillis())
                // Keep operation, hash and snapshot: server receipt makes retries idempotent.
            }
        }
        scheduleWork(context)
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

    fun linked(uri: Uri): Boolean =
        synchronized(lock) {
            val user = account()
            val rows = read()
            (0 until rows.length()).asSequence().map(rows::getJSONObject).any {
                it.getString("account") == user && it.getString("uri") == uri.toString()
            }
        }

    private fun copy(uri: Uri, target: File) {
        requireNotNull(context.contentResolver.openInputStream(uri)).use { input ->
            java.io.FileOutputStream(target).use { out ->
                val buffer = ByteArray(65536)
                var total = 0L
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    require(total <= 128L * 1024 * 1024) { "DWG boyut sınırı aşıldı." }
                    out.write(buffer, 0, count)
                }
                out.fd.sync()
            }
        }
        require(target.length() in 1..(128L * 1024 * 1024)) { "DWG boyut sınırı aşıldı." }
    }

    fun recordBinding(uri: Uri): Map<String, String> =
        synchronized(lock) {
            val user = account()
            val rows = read()
            (0 until rows.length()).asSequence()
                .map(rows::getJSONObject)
                .firstOrNull {
                    it.getString("account") == user && it.getString("uri") == uri.toString()
                }
                ?.let {
                    mapOf(
                        "_project" to it.getString("project"),
                        "_version" to it.optString("baseVersion"),
                        "_fileVersion" to "V${it.optInt("versionNumber")}",
                        "_syncedHash" to it.optString("syncedHash"),
                        "_owner" to user.orEmpty(),
                    )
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
                ?.let { CloudDestination(it.getString("project"), it.optString("folder", "root")) }
        }

    // Only clean up files created by this attempt. The previous snapshot may still be in flight.
    private inline fun stageCopy(target: File, persist: () -> Unit) {
        if (!target.createNewFile()) throw java.io.IOException("Yeni kopya oluşturulamadı.")
        var committed = false
        try {
            persist()
            committed = true
        } finally {
            if (!committed) {
                target.delete()
                CadTextGlyphs.sidecar(target).delete()
            }
        }
    }

    fun enqueue(
        uri: Uri,
        name: String,
        source: File? = null,
        destination: CloudDestination? = null,
    ) {
        val user = account() ?: error("Buluta yüklemek için giriş yapın.")
        synchronized(lock) {
            val rows = read()
            val row =
                (0 until rows.length()).asSequence().map(rows::getJSONObject).firstOrNull {
                    it.getString("account") == user && it.getString("uri") == uri.toString()
                }
                    ?: JSONObject()
                        .put("id", java.util.UUID.randomUUID().toString())
                        .put("account", user)
                        .put("uri", uri.toString())
                        .put("name", name)
                        .put("project", destination?.project ?: "personal")
                        .put("folder", destination?.folder ?: "root")
                        .also { rows.put(it) }
            val operation = java.util.UUID.randomUUID().toString().replace("-", "")
            val snapshot = File(root, "$operation.dwg")
            stageCopy(snapshot) {
                copy(source?.let(Uri::fromFile) ?: uri, snapshot)
                val hash = CadTextGlyphs.sha256(snapshot)
                if (
                    (row.optString("state") == "pending" && row.optString("hash") == hash) ||
                        (row.optString("state") == "synced" && row.optString("syncedHash") == hash)
                ) {
                    return@synchronized
                }
                row.put("snapshot", snapshot.path)
                    .put("operation", operation)
                    .put("hash", hash)
                    .put("bytes", snapshot.length())
                    .put("state", "pending")
                    .put("error", "")
                    .put("updated", System.currentTimeMillis())
                write(rows)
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
    ): Uri =
        synchronized(lock) {
            val rows = read()
            val existing =
                (0 until rows.length()).asSequence().map(rows::getJSONObject).firstOrNull {
                    it.getString("account") == client.accountId &&
                        it.optString("fileId") == drawing.id &&
                        it.getString("project") == project
                }
            if (existing != null) {
                val uri = Uri.parse(existing.getString("uri"))
                if (
                    existing.optString("state") == "synced" &&
                        existing.getString("baseVersion") != drawing.version &&
                        activeUri != uri.toString()
                ) {
                    val local = File.createTempFile("local-", ".dwg", root)
                    try {
                        copy(uri, local)
                        if (CadTextGlyphs.sha256(local) == existing.getString("syncedHash")) {
                            val hash = CadTextGlyphs.sha256(source)
                            MarkupCommit(context)
                                .replace(uri, source, existing.getString("syncedHash"), hash)
                            if (uri.scheme == "file")
                                CadTextGlyphs.copySidecar(source, File(uri.path!!))
                            existing
                                .put("baseVersion", drawing.version)
                                .put("versionNumber", drawing.number)
                                .put("syncedHash", hash)
                            write(rows)
                        } else enqueue(uri, drawing.name, local)
                    } finally {
                        local.delete()
                    }
                }
                return@synchronized uri
            }
            val id = java.util.UUID.randomUUID().toString()
            val target = File(root, "$id.dwg")
            stageCopy(target) {
                source.inputStream().use { input ->
                    target.outputStream().use { out ->
                        input.copyTo(out)
                        out.fd.sync()
                    }
                }
                CadTextGlyphs.copySidecar(source, target)
                rows.put(
                    JSONObject()
                        .put("id", id)
                        .put("account", client.accountId)
                        .put("uri", Uri.fromFile(target).toString())
                        .put("name", drawing.name)
                        .put("project", project)
                        .put("folder", folder)
                        .put("fileId", drawing.id)
                        .put("baseVersion", drawing.version)
                        .put("versionNumber", drawing.number)
                        .put("syncedHash", CadTextGlyphs.sha256(target))
                        .put("state", "synced")
                )
                write(rows)
            }
            scheduleWork(context)
            Uri.fromFile(target)
        }

    fun files(project: String): List<CloudDrawing> =
        synchronized(lock) {
            val user = account()
            val rows = read()
            (0 until rows.length())
                .map(rows::getJSONObject)
                .filter {
                    it.getString("account") == user &&
                        it.getString("project") == project &&
                        it.has("fileId")
                }
                .map {
                    CloudDrawing(
                        it.getString("fileId"),
                        it.optString("baseVersion"),
                        it.getString("name"),
                        Uri.parse(it.getString("uri")).path?.let { path -> File(path).length() }
                            ?: 0,
                    )
                }
        }

    fun stopOffline(project: String, file: String) =
        synchronized(lock) {
            val user = account()
            val rows = read()
            for (i in rows.length() - 1 downTo 0) {
                val row = rows.getJSONObject(i)
                if (
                    row.getString("account") == user &&
                        row.getString("project") == project &&
                        row.optString("fileId") == file
                ) {
                    check(row.optString("state") == "synced" && row.optString("error").isEmpty()) {
                        "Bekleyen değişiklikler eşitlenmeden çevrimdışı kopya kaldırılamaz."
                    }
                    check(activeUri != row.getString("uri")) { "Önce açık çizimi kapatın." }
                    rows.remove(i)
                    // Keep originals referenced by recents; disabling sync must not delete user
                    // work.
                }
            }
            write(rows)
        }

    fun cached(project: String, file: String): Uri? =
        synchronized(lock) {
            val user = account()
            val rows = read()
            (0 until rows.length()).asSequence()
                .map(rows::getJSONObject)
                .firstOrNull {
                    it.getString("account") == user &&
                        it.getString("project") == project &&
                        it.optString("fileId") == file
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
                        it.has("fileId")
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
            if (failed != null) "${failed.getString("name")}: ${failed.optString("error")}"
            else {
                val pending = items.count { it.optString("state") == "pending" }
                if (pending > 0) "$pending dosya yükleme bekliyor" else ""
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
                    SyncConflictEntry(it.getString("id"), it.getString("name"), it.has("fileId"))
                }
        }

    fun resolve(client: GatewayClient, id: String, keepLocal: Boolean, newName: String = "") {
        val row =
            synchronized(lock) {
                val rows = read()
                (0 until rows.length()).asSequence().map(rows::getJSONObject).first { it.getString("id") == id }
            }
        check(row.getString("account") == client.accountId && account() == client.accountId) {
            "Oturum değişti."
        }
        val head =
            if (row.has("fileId"))
                client.syncHead(row.getString("project"), row.getString("fileId"))
            else null
        if (head == null)
            require(
                keepLocal && newName.endsWith(".dwg", true) && newName != row.getString("name")
            ) {
                "Farklı bir DWG dosya adı girin."
            }
        change(id) { current ->
            check(
                current.optString("operation") == row.optString("operation") &&
                    current.optString("state") == "conflict"
            ) {
                "Dosya değişti; yeniden deneyin."
            }
            if (keepLocal) {
                if (head != null) current.put("baseVersion", head.version)
                else current.put("name", newName)
                current
                    .put("operation", java.util.UUID.randomUUID().toString().replace("-", ""))
                    .put("state", "pending")
            } else {
                val snapshot = File(row.getString("snapshot"))
                LocalDrawings(File(context.filesDir, "drawings")).save(
                    row.getString("name").removeSuffix(".dwg") + " - telefon sürümü.dwg"
                ) {
                    snapshot.inputStream()
                }
                current.put("state", "synced").put("syncedHash", row.getString("hash"))
            }
            current.put("error", "")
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

    fun shareLink(uri: Uri, name: String, source: File): String {
        val session =
            CloudSessionStore(context).load()
                ?: error("Link paylaşmak için önce buluta giriş yapın.")
        val client = GatewayClient(CLOUD_ORIGIN)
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
                            it.optString("state") == "conflict"
                    }
                ) {
                    "Link paylaşmadan önce sürüm çakışmasını çözün."
                }
            }
            enqueue(uri, name, source)
            synchronizeLocked(client, { false }, uri.toString())
            val row =
                synchronized(lock) {
                    val rows = read()
                    (0 until rows.length()).asSequence().map(rows::getJSONObject).firstOrNull {
                        it.getString("account") == client.accountId &&
                            it.getString("uri") == uri.toString()
                    }
                } ?: error("Dosyanın bulut bağlantısı bulunamadı.")
            check(row.optString("state") == "synced" && row.optString("error").isEmpty()) {
                row.optString("error").ifEmpty {
                    "Dosya yüklenemedi. Bulut alanınızı ve bağlantınızı kontrol edin."
                }
            }
            check(account() == client.accountId) { "Oturum değişti." }
            return client.shareLink(row.getString("project"), row.getString("fileId"))
        } finally {
            syncLock.unlock()
        }
    }

    private fun synchronizeLocked(
        client: GatewayClient,
        cancelled: () -> Boolean,
        onlyUri: String? = null,
    ): Boolean {
        if (!networkAllowed() || cancelled()) return true
        val stopped = { cancelled() || !networkAllowed() }
        var retry = if (onlyUri == null) FolderSync(context).synchronize(client, stopped) else false
        val rows = synchronized(lock) { read() }
        val ordered =
            (0 until rows.length()).map(rows::getJSONObject).sortedByDescending {
                it.optLong("manualRequested")
            }
        for (row in ordered) {
            if (onlyUri != null && row.getString("uri") != onlyUri) continue
            if (stopped()) return true
            if (
                row.getString("account") != client.accountId ||
                    row.optString("state") in setOf("conflict", "cancelled")
            )
                continue
            val id = row.getString("id")
            try {
                if (row.optString("state") in setOf("pending", "error")) {
                    val source = File(row.getString("snapshot"))
                    check(CadTextGlyphs.sha256(source) == row.getString("hash")) {
                        "Yükleme kopyası doğrulanamadı; orijinal DWG korunuyor."
                    }
                    val metadata =
                        JSONObject()
                            .put("name", row.getString("name"))
                            .put("folder", row.getString("folder"))
                            .put("operation", row.getString("operation"))
                    if (row.has("fileId"))
                        metadata
                            .put("fileId", row.getString("fileId"))
                            .put("baseVersion", row.getString("baseVersion"))
                    check(account() == client.accountId) { "Oturum değişti." }
                    // An explicit first upload of an existing name creates a version, not a
                    // duplicate.
                    if (!row.has("fileId")) {
                        val matches =
                            client
                                .drawings(row.getString("project"), row.getString("folder"))
                                .filter {
                                    it.name.lowercase(java.util.Locale.ROOT) ==
                                        row.getString("name").lowercase(java.util.Locale.ROOT)
                                }
                        check(matches.size <= 1) { "Dosya adı birden fazla kayıtla eşleşiyor." }
                        matches.singleOrNull()?.let { head ->
                            metadata.put("fileId", head.id).put("baseVersion", head.version)
                            row.put("fileId", head.id).put("baseVersion", head.version)
                            change(id) {
                                it.put("fileId", head.id).put("baseVersion", head.version)
                            }
                        }
                    }
                    if (stopped()) return true
                    val session = CloudSessionStore(context)
                    val operation = row.getString("operation")
                    val guard = UploadRevisionGuard()
                    transferring.add(id)
                    val result =
                        try {
                            client.uploadDrawing(
                                row.getString("project"),
                                source,
                                metadata,
                                { progress[row.getString("operation")] = it },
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
                            progress.remove(row.getString("operation"))
                        }
                    change(id) { current ->
                        current
                            .put("fileId", result.getString("fileId"))
                            .put("baseVersion", result.getString("id"))
                            .put("versionNumber", result.optInt("number"))
                        current.put("syncedHash", row.getString("hash"))
                        if (current.optString("operation") == row.getString("operation"))
                            current
                                .put("state", "synced")
                                .put("error", "")
                                .put("updated", System.currentTimeMillis())
                    }
                    source.delete()
                } else if (row.has("fileId")) {
                    val uri = Uri.parse(row.getString("uri"))
                    val head = client.syncHead(row.getString("project"), row.getString("fileId"))
                    // Never replace a drawing while it is open for viewing/editing.
                    if (activeUri == uri.toString()) {
                        if (head.version != row.getString("baseVersion"))
                            change(id) {
                                it.put(
                                    "error",
                                    "Bulutta yeni sürüm var; çizim kapatılınca indirilecek.",
                                )
                            }
                        continue
                    }
                    val local = File.createTempFile("local-", ".dwg", root)
                    try {
                        copy(uri, local)
                        if (CadTextGlyphs.sha256(local) != row.getString("syncedHash")) {
                            enqueue(uri, row.getString("name"), local)
                            continue
                        }
                        if (head.version == row.getString("baseVersion")) {
                            if (row.optString("error").isNotEmpty())
                                change(id) { it.put("error", "") }
                            continue
                        }
                        val incoming = File.createTempFile("remote-", ".dwg", root)
                        try {
                            client.download(row.getString("project"), head, incoming) {}
                            synchronized(lock) {
                                val currentRows = read()
                                val current =
                                    (0 until currentRows.length())
                                        .map(currentRows::getJSONObject)
                                        .first { it.getString("id") == id }
                                if (
                                    current.optString("state") != "synced" ||
                                        activeUri == uri.toString() ||
                                        account() != client.accountId
                                )
                                    return@synchronized
                                val hash = CadTextGlyphs.sha256(incoming)
                                MarkupCommit(context)
                                    .replace(uri, incoming, row.getString("syncedHash"), hash)
                                if (uri.scheme == "file")
                                    CadTextGlyphs.copySidecar(incoming, File(uri.path!!))
                                current
                                    .put("baseVersion", head.version)
                                    .put("versionNumber", head.number)
                                    .put("syncedHash", hash)
                                    .put("error", "")
                                write(currentRows)
                            }
                        } finally {
                            incoming.delete()
                            CadTextGlyphs.sidecar(incoming).delete()
                        }
                    } finally {
                        local.delete()
                    }
                }
            } catch (e: Exception) {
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
                    .toSet()
            root
                .listFiles()
                ?.filter { it.name.matches(Regex("[a-f0-9]{32}\\.dwg")) && it.path !in retained }
                ?.forEach { it.delete() }
        }
        return retry
    }

    companion object {
        private val lock = Any()
        private var indexRevision = 0L
        private val syncLock = java.util.concurrent.locks.ReentrantLock()
        private val progress = java.util.concurrent.ConcurrentHashMap<String, Int>()
        private val transferring = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        @Volatile var activeUri: String? = null

        fun schedule(context: Context, replace: Boolean = false) {
            val scheduler = context.getSystemService(JobScheduler::class.java)
            val service = ComponentName(context, DrawingSyncService::class.java)
            if (replace) {
                scheduler.cancel(7401)
                scheduler.cancel(7402)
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
            if (scheduler.getPendingJob(7401) == null)
                scheduler.schedule(
                    network(JobInfo.Builder(7401, service))
                        .setBackoffCriteria(30_000, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                        .setPersisted(true)
                        .build()
                )
            if (scheduler.getPendingJob(7402) == null)
                scheduler.schedule(
                    network(JobInfo.Builder(7402, service))
                        .setPeriodic(15 * 60_000L)
                        .setPersisted(true)
                        .build()
                )
        }
    }
}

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
                val snapshot = CloudSessionStore(this).load()
                if (snapshot != null && SyncNetworkPolicy.allows(this)) {
                    val client = GatewayClient(CLOUD_ORIGIN)
                    client.restoreSession(snapshot)
                    retry =
                        DrawingSync(this).synchronize(client) {
                            cancelled.get() || !SyncNetworkPolicy.allows(this)
                        }
                } else if (snapshot != null) retry = true
            } catch (e: Exception) {
                retry = e !is GatewayFailure || e.status !in setOf(401, 403)
            }
            if (!cancelled.get()) jobFinished(params, retry)
            cancellations.remove(params.jobId, cancelled)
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
