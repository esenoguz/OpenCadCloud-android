package com.opencadcloud.bench

import java.io.File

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
        val target = known.firstOrNull()?.file ?: return remember(name, source, hash)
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
