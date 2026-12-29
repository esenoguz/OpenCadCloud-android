package com.opencadcloud.bench

import android.content.Context
import android.net.Uri
import android.util.AtomicFile
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlin.math.abs
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject

// Lifetime of one picker. Only the final state change is serialized with logout.
// Reading catalogs, downloading and converting geometry stay outside the lock.
internal class MarkupSession(
    private val store: CloudSessionStore,
    private val revision: String?,
    private val generation: Long,
    val owner: String,
    val expires: Long,
) {
    fun current() = CloudSessionStore.changes.value == generation &&
        store.sessionRevision() == revision && System.currentTimeMillis() < expires

    fun history(context: Context, uri: String): MarkupHistory {
        check(current())
        return MarkupHistory(context, uri, owner)
    }

    fun publish(change: () -> Unit) {
        val guarded = {
            check(current())
            change()
        }
        if (revision == null) store.publishLocal(generation, guarded)
        else store.publishIfCurrent(revision, guarded)
    }
}

// Keep compact native catalogs rather than complete copies of customer drawings.
internal class MarkupHistory(context: Context, uri: String, owner: String) {
    // Recents and our DocumentsProvider can open the same private drawing.
    private val storageKey = context.drawingStorageKey(Uri.parse(uri))
    private val key = MessageDigest.getInstance("SHA-256")
        .digest("$owner\n$storageKey".toByteArray()).digestHex()
    private val directory = File(context.noBackupFilesDir, "markup-history/$key")

    fun versions(except: String) = directory.listFiles().orEmpty()
        .filter { it.isFile && it.name.matches(Regex("[a-f0-9]{64}[.]json")) && it.nameWithoutExtension != except }
        .sortedByDescending { it.lastModified() }

    // Only a verified independent save can inherit its own account's prior versions.
    fun inherit(previous: MarkupHistory, current: String) {
        if (previous.directory == directory) return
        for (file in previous.versions(current).take(10)) {
            if (file.length() !in 2..MAX_CATALOG) continue
            val copy = File(directory, file.name)
            if (copy.exists()) continue
            directory.mkdirs()
            try {
                AtomicFile(copy).commitContents { output ->
                    file.inputStream().use { AttachmentCopy.copy(it, output, MAX_CATALOG) }
                }
                copy.setLastModified(file.lastModified())
            } catch (_: Exception) {
                // An unavailable older snapshot must not prevent archiving the latest one.
                continue
            }
        }
    }

    fun archive(revision: String, catalog: File) {
        if (!revision.matches(Regex("[a-f0-9]{64}")) || catalog.length() !in 2..MAX_CATALOG) return
        archive(revision, catalog.readBytes())
    }

    fun archive(revision: String, raw: ByteArray) {
        if (!revision.matches(Regex("[a-f0-9]{64}")) || raw.size.toLong() !in 2..MAX_CATALOG) return
        if (JSONArray(String(raw, Charsets.UTF_8)).length() == 0) return
        directory.mkdirs()
        AtomicFile(File(directory, "$revision.json")).commitContents { it.write(raw) }
        versions("").drop(10).forEach { it.delete() }
    }
}

internal fun markupOwner(context: Context) = CloudSessionStore(context).currentAccount().orEmpty()

private const val MAX_CATALOG = 4L * 1024 * 1024

internal fun transferMarkups(
    source: List<MarkupEntry>, existing: List<MarkupEntry>, binding: DraftBinding,
): List<MarkupDraft> {
    val frame = binding.frame.split(':').map(String::toDouble)
    require(frame.size == 3 && frame.all { it.isFinite() } && frame[2] > 0)
    val (ox, oy, scale) = frame
    val seen = existing.groupBy { it.note to it.color }
        .mapValues { (_, values) -> values.map { it.rect }.toMutableList() }.toMutableMap()
    val drafts = mutableListOf<MarkupDraft>()
    for (entry in source) {
        val r = entry.rect
        require(r.size == 4 && r.all { it.isFinite() } && r[2] > 0 && r[3] > 0)
        val rects = seen.getOrPut(entry.note to entry.color) { mutableListOf() }
        if (rects.any { old -> r.indices.all { abs(old[it] - r[it]) <= maxOf(1e-8, Math.ulp(r[it]) * 8) } }) continue
        require(entry.note.isNotBlank() && entry.note.toByteArray().size <= 2048 &&
            '\u0000' !in entry.note && entry.color in markupPalette)
        val a = MeasurePoint((r[0] - ox) / scale, (r[1] - oy) / scale)
        val b = MeasurePoint((r[0] + r[2] - ox) / scale, (r[1] + r[3] - oy) / scale)
        require(listOf(a.x, a.y, b.x, b.y).all { it.toFloat().isFinite() } && b.x > a.x && b.y > a.y)
        rects.add(r)
        drafts.add(MarkupDraft(a, b, entry.note, entry.color))
        require(drafts.size <= DraftSession.MAX_MARKUPS)
    }
    val pending = JSONArray().also { array -> drafts.forEach { array.put(DraftSession.markup(it)) } }
    DraftSession.wrap(binding, JSONObject().put("pending", pending).put("points", JSONArray())
        .put("note", "").put("color", 1))
    return drafts
}

internal suspend fun readTransferSource(
    context: Context, binding: DraftBinding, session: MarkupSession, catalog: File? = null,
    local: Uri? = null, client: GatewayClient? = null, project: String? = null,
    drawing: CloudDrawing? = null,
): List<MarkupEntry> = withContext(Dispatchers.IO) {
    fun parse(file: File): List<MarkupEntry> {
        require(file.length() in 2..MAX_CATALOG)
        return readMarkupCatalog(file.readText(), 0.0, 0.0, 1.0)
            .filterNot(MarkupEntry::mtext)
    }
    check(session.current())
    if (catalog != null) {
        val history = session.history(context, binding.uri)
        check(catalog in history.versions(binding.revision))
        return@withContext parse(catalog).also { check(session.current()) }
    }
    val folder = File(context.noBackupFilesDir, "markup-jobs/" + UUID.randomUUID())
    check(folder.mkdirs())
    try {
        val target = File(folder, "input.dwg")
        if (local != null) {
            require(local.scheme == "content")
            copyProviderDrawing(context, local, target)
        } else {
            require(client != null && project != null && drawing != null && session.owner.isNotBlank() && session.owner == client.accountId)
            if (client.downloadIfChanged(project, drawing, target, binding.revision) {} == null)
                return@withContext emptyList()
            check(session.current())
        }
        ensureActive()
        val actualHash = CadTextGlyphs.sha256(target)
        if (actualHash == binding.revision) return@withContext emptyList()
        val catalogKey = trustedPlan(context, actualHash)
        // Wait for the isolated reader to release its file broker before cleanup.
        val problem = withContext(Dispatchers.Main + NonCancellable) {
            suspendCoroutine<String?> { result -> MarkupWriter(context, catalogKey).list(folder) { result.resume(it) } }
        }
        check(problem == null) { problem!! }
        parse(File(folder, "markups.json"))
    } finally {
        folder.deleteRecursively()
    }
}
