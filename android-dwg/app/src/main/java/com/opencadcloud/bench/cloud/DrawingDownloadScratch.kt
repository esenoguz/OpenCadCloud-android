package com.opencadcloud.bench

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.UUID

/** Only transient downloads owned by the main app process belong here. */
internal object DrawingDownloadScratch {
    private val prefix = "download-${UUID.randomUUID()}-"
    private val owned = Regex("download-[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}--?[0-9]+[.]dwg(?:[.]cad[.]json)?")
    private const val lifetimeMs = 24L * 60 * 60 * 1000

    private fun root(cache: File) = File(cache, "drawing-download-work")

    fun create(cache: File): File {
        val folder = root(cache)
        folder.mkdir()
        check(Files.isDirectory(folder.toPath(), NOFOLLOW_LINKS))
        return File.createTempFile(prefix, ".dwg", folder)
    }

    /** Recover leftovers after process death, including orphaned glyph sidecars. */
    fun expire(cache: File, now: Long = System.currentTimeMillis()) {
        val folder = root(cache)
        if (!Files.isDirectory(folder.toPath(), NOFOLLOW_LINKS)) return
        val cutoff = now - lifetimeMs
        folder.listFiles()?.forEach { file ->
            if (!file.name.startsWith(prefix) && owned.matches(file.name) &&
                Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) &&
                file.lastModified() in 1L..cutoff) file.delete()
        }
    }
}
