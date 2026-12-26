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

// Keep compact native catalogs rather than complete copies of customer drawings.
internal class MarkupHistory(root: File, uri: String, owner: String) {
    private val key = MessageDigest.getInstance("SHA-256")
        .digest("$owner\n$uri".toByteArray()).digestHex()
    private val directory = File(root, "markup-history/$key")

    fun versions(except: String) = directory.listFiles().orEmpty()
        .filter { it.isFile && it.name.matches(Regex("[a-f0-9]{64}[.]json")) && it.nameWithoutExtension != except }
        .sortedByDescending { it.lastModified() }

    fun archive(revision: String, catalog: File) {
        if (!revision.matches(Regex("[a-f0-9]{64}")) || catalog.length() !in 2..MAX_CATALOG) return
        val raw = catalog.readBytes()
        if (JSONArray(String(raw, Charsets.UTF_8)).length() == 0) return
        directory.mkdirs()
        AtomicFile(File(directory, "$revision.json")).commitContents { it.write(raw) }
        versions("").drop(10).forEach { it.delete() }
    }
}

internal fun markupOwner(context: Context) = CloudSessionStore(context).load()?.let {
    JSONObject(it).optString("account")
}.orEmpty()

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
    context: Context, binding: DraftBinding, catalog: File? = null,
    local: Uri? = null, client: GatewayClient? = null, project: String? = null,
    drawing: CloudDrawing? = null,
): List<MarkupEntry> = withContext(Dispatchers.IO) {
    fun parse(file: File): List<MarkupEntry> {
        require(file.length() in 2..MAX_CATALOG)
        return readMarkupCatalog(file.readText(), 0.0, 0.0, 1.0)
            .filterNot(MarkupEntry::mtext)
    }
    if (catalog != null) return@withContext parse(catalog)
    val folder = File(context.noBackupFilesDir, "markup-jobs/" + UUID.randomUUID())
    check(folder.mkdirs())
    try {
        val target = File(folder, "input.dwg")
        if (local != null) {
            require(local.scheme == "content")
            requireNotNull(context.contentResolver.openInputStream(local)).use { input ->
                target.outputStream().use { AttachmentCopy.copy(input, it, 128L * 1024 * 1024) }
            }
        } else {
            require(client != null && project != null && drawing != null && markupOwner(context) == client.accountId)
            if (client.downloadIfChanged(project, drawing, target, binding.revision) {} == null)
                return@withContext emptyList()
            check(markupOwner(context) == client.accountId)
        }
        ensureActive()
        if (CadTextGlyphs.sha256(target) == binding.revision) return@withContext emptyList()
        // Wait for the isolated reader to release its file broker before cleanup.
        val problem = withContext(Dispatchers.Main + NonCancellable) {
            suspendCoroutine<String?> { result -> MarkupWriter(context).list(folder) { result.resume(it) } }
        }
        check(problem == null) { problem!! }
        parse(File(folder, "markups.json"))
    } finally {
        folder.deleteRecursively()
    }
}
