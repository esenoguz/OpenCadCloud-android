package com.opencadcloud.bench

import java.io.File
import org.json.JSONArray
import org.json.JSONObject

// Pin removal and the final insertion of a downloaded file form a single ordering.
// Both indices use this monitor only for metadata. Never acquire a document lock inside it.
internal val cloudIndexLock = Any()

/** A folder may have both a selected ancestor and independently selected descendants. */
internal fun uncoveredFolders(
    folders: List<CloudFolder>, removed: String, remaining: Set<String>,
): Set<String> {
    val children = folders.groupBy { it.parent }
    fun descendants(roots: Set<String>): MutableSet<String> {
        val visited = mutableSetOf<String>()
        val pending = java.util.ArrayDeque(roots)
        while (pending.isNotEmpty()) {
            val current = pending.removeFirst()
            if (!visited.add(current)) continue
            children[current].orEmpty().forEach { pending.add(it.id) }
        }
        return visited
    }
    return descendants(setOf(removed)).apply { removeAll(descendants(remaining)) }
}

/** LocalDrawings verifies the DWG signature and places the copy in its SHA-256 directory. */
internal fun stagePhoneCopy(root: File, name: String, snapshot: File): LocalDrawing =
    LocalDrawings(root).save(name, reuse = false) { snapshot.inputStream() }.drawing

internal fun validNewDrawingName(value: String, previous: String): Boolean =
    value == value.trim() && value.endsWith(".dwg", true) && value.dropLast(4).isNotBlank() &&
        !value.equals(previous, true) && value.none { it == '/' || it == '\\' || it.isISOControl() }

internal fun matchingDrawing(files: List<CloudDrawing>, name: String): CloudDrawing? {
    val matches = files.filter { it.name.equals(name, ignoreCase = true) }
    check(matches.size <= 1) { "Dosya adı birden fazla kayıtla eşleşiyor." }
    return matches.singleOrNull()
}

/** Only server-confirmed links and explicitly approved first revisions may advance a remote file. */
internal fun JSONObject.uploadMetadata(): JSONObject {
    val body = JSONObject()
        .put("name", getString("name"))
        .put("folder", getString("folder"))
        .put("operation", getString("operation"))
    // Older builds sometimes filled in fileId from a matching name before their first upload.
    // Keep the operation ID for receipt recovery, but never reuse that implicit approval.
    val confirmed = optString("syncedHash").isNotEmpty() || optBoolean("approvedRevision")
    if (confirmed && has("fileId")) {
        body.put("fileId", getString("fileId"))
        body.put("baseVersion", getString("baseVersion"))
    }
    return body
}

internal fun JSONObject.approveRevision(head: CloudDrawing) {
    require(head.id.isNotBlank() && head.version.isNotBlank())
    put("fileId", head.id)
    put("baseVersion", head.version)
    put("versionNumber", head.number)
    put("approvedRevision", true)
}

internal fun JSONObject.recordCloudVersion(drawing: CloudDrawing, hash: String) {
    val changed = optString("baseVersion") != drawing.version
    if (changed) {
        remove("versionNumber")
        remove("uploadedAt")
        remove("uploadedVersion")
    }
    put("baseVersion", drawing.version)
    drawing.number?.let { put("versionNumber", it) }
    drawing.created?.let { put("uploadedAt", it).put("uploadedVersion", drawing.version) }
    drawing.folder?.let { put("folder", it) }
    put("name", drawing.name)
    put("bytes", drawing.size)
    put("syncedHash", hash)
    put("error", "")
    remove("approvedRevision")
}

// An approved first upload only identifies the intended target. Until the server confirms
// the upload, this URI may contain an unrelated drawing (including after HTTP 409).
internal fun JSONObject.hasConfirmedFile() =
    optString("fileId").isNotBlank() && optString("syncedHash").isNotBlank()

/** Offline browsing reads the durable file index, even for folders never visited online. */
internal fun offlineDrawings(
    rows: JSONArray,
    account: String,
    project: String,
    folder: String,
    localSize: (String) -> Long?,
): List<CloudDrawing> {
    if (account.isBlank()) return emptyList()
    return (0 until rows.length()).asSequence().map(rows::getJSONObject)
        .filter {
            it.optString("account") == account && it.optString("project") == project &&
                it.optString("folder", "root") == folder && it.hasConfirmedFile()
        }
        .mapNotNull { row ->
            val size = localSize(row.getString("uri")) ?: return@mapNotNull null
            val version = row.optString("baseVersion")
            CloudDrawing(
                row.getString("fileId"), version, row.getString("name"), size,
                row.optInt("versionNumber").takeIf { it > 0 },
                row.optLong("uploadedAt").takeIf { it > 0 && row.optString("uploadedVersion") == version },
                folder,
            )
        }
        .distinctBy { it.id }
        .sortedBy { it.name.lowercase() }
        .toList()
}

internal fun allowsOriginal(root: File, file: File, owned: Set<File>, recovery: File? = null): Boolean {
    val original = file.canonicalFile
    return !original.toPath().startsWith(root.toPath()) || original in owned ||
        (recovery != null && original.toPath().startsWith(recovery.toPath()))
}
