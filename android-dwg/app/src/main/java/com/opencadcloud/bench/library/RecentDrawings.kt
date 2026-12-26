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
class RecentDrawings(private val root: File) {
    private val store = LocalDrawings(root)

    /** One durable recent entry per source URI, even when its contents change. */
    @Synchronized
    fun rememberVersion(
        name: String,
        source: File,
        hash: String,
        aliases: List<File>,
        openedFile: File? = null,
    ): LocalDrawing {
        // The source already supplies every possible alias. Looking these up directly
        // avoids walking every unrelated drawing directory during the first frame.
        val base = root.canonicalFile
        val known = aliases.asSequence()
            .map { it.canonicalFile }
            .filter { file ->
                val folder = file.parentFile
                folder?.parentFile == base && folder.name.matches(Regex("[a-f0-9]{64}")) &&
                    file.extension.equals("dwg", true) && file.isFile
            }
            // Keep the original library path spelling used in persisted URI keys.
            .map { File(File(root, requireNotNull(it.parentFile).name), it.name) }
            .distinct()
            .sortedByDescending { it.lastModified() }
            .toList()
        // Equal bytes from different origins must not share a writable destination.
        val opened = openedFile?.canonicalFile
        val target = known.firstOrNull { it.canonicalFile == opened } ?: known.firstOrNull() ?: run {
            val entry = store.saveVerified(name, source, hash, reuse = false).drawing
            CadTextGlyphs.copySidecar(source, entry.file)
            check(entry.file.setLastModified(System.currentTimeMillis()))
            return entry
        }
        // Keep the original observation for both conflict checks in replaceFile.
        val previousHash = CadTextGlyphs.sha256(target)
        if (previousHash != hash) {
            check(target.canonicalFile != opened) { "Çizim değişti." }
            MarkupCommit.replaceFile(target, source, previousHash, hash)
            File(target.path + ".edited").writeText("markup")
        }
        CadTextGlyphs.copySidecar(source, target)
        File(target.path + ".hidden").delete()
        check(target.setLastModified(System.currentTimeMillis()))
        // Hide historical snapshots; do not destroy files referenced by old shortcuts.
        known.filterNot { it == target }.forEach { File(it.path + ".hidden").writeText("") }
        return LocalDrawing(target, target.name, target.length())
    }

    @Synchronized
    fun clearHistory(allowed: (File) -> Boolean) {
        store.list().filter { allowed(it.file) }.forEach { File(it.file.path + ".hidden").writeText("") }
    }

    @Synchronized
    fun list(): List<LocalDrawing> =
        store
            .list()
            .filterNot { File(it.file.path + ".hidden").exists() }
            .sortedByDescending { it.file.lastModified() }
}
