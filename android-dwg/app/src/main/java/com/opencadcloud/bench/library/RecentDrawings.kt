package com.opencadcloud.bench

import java.io.File

/** Collapse only identical private snapshots. Never merge two distinct save destinations. */
internal fun recentRows(files: List<LocalDrawing>, destination: (File) -> String?): List<LocalDrawing> {
    val seen = mutableSetOf<String>()
    val origins = files.associateWith { destination(it.file) }
    val rows = files.filter { origins[it]?.let(seen::add) ?: true }
    val replacements = mutableMapOf<LocalDrawing, LocalDrawing>()
    for (group in rows.groupBy { it.name.lowercase() to it.bytes }.values) {
        if (group.size < 2 || group.none { origins[it] == null }) continue
        val byHash = group.groupBy { runCatching { CadTextGlyphs.sha256(it.file) }.getOrNull() }
        for ((digest, copies) in byHash) {
            if (digest == null || copies.size < 2) continue
            val sources = copies.filter { origins[it] != null }
            if (sources.size > 1) continue
            val source = sources.singleOrNull() ?: copies.first()
            copies.forEach { replacements[it] = source }
        }
    }
    return rows.map { replacements[it] ?: it }.distinctBy { it.file }
}

/** Durable originals: external VIEW URI grants can expire when the sending app closes. */
class RecentDrawings(root: File) {
    private val store = LocalDrawings(root)

    @Synchronized
    fun remember(name: String, source: File, verifiedHash: String? = null): LocalDrawing {
        val item =
            (if (verifiedHash != null) store.saveVerified(name, source, verifiedHash)
                else store.save(name) { source.inputStream() })
                .drawing
        File(item.file.path + ".hidden").delete()
        check(item.file.setLastModified(System.currentTimeMillis()))
        CadTextGlyphs.copySidecar(source, item.file)
        return item
    }

    /** One durable recent entry per source URI, even when its contents change. */
    @Synchronized
    fun rememberVersion(
        name: String,
        source: File,
        hash: String,
        aliases: List<File>,
    ): LocalDrawing {
        val known =
            store
                .list()
                .filter { item -> aliases.any { it.canonicalFile == item.file.canonicalFile } }
                .sortedByDescending { it.file.lastModified() }
        // Equal bytes from different origins must not share a writable destination.
        val target = known.firstOrNull()?.file ?: run {
            val entry = store.saveVerified(name, source, hash, reuse = false).drawing
            CadTextGlyphs.copySidecar(source, entry.file)
            check(entry.file.setLastModified(System.currentTimeMillis()))
            return entry
        }
        // Keep the original observation for both conflict checks in replaceFile.
        val previousHash = CadTextGlyphs.sha256(target)
        if (previousHash != hash) {
            MarkupCommit.replaceFile(target, source, previousHash, hash)
            File(target.path + ".edited").writeText("markup")
        }
        CadTextGlyphs.copySidecar(source, target)
        File(target.path + ".hidden").delete()
        check(target.setLastModified(System.currentTimeMillis()))
        // Hide historical snapshots; do not destroy files referenced by old shortcuts.
        known.drop(1).forEach { File(it.file.path + ".hidden").writeText("") }
        return LocalDrawing(target, target.name, target.length())
    }

    @Synchronized
    fun clearHistory() {
        store.list().forEach { File(it.file.path + ".hidden").writeText("") }
    }

    @Synchronized
    fun list(): List<LocalDrawing> =
        store
            .list()
            .filterNot { File(it.file.path + ".hidden").exists() }
            .sortedByDescending { it.file.lastModified() }
}
