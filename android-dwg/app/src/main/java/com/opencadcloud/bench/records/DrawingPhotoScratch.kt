package com.opencadcloud.bench

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.UUID

/** Only the foreground app process creates temporary drawing captures. */
internal object DrawingPhotoScratch {
    private val prefix = "shot-" + UUID.randomUUID().toString() + "-"
    private val capture = Regex("shot-[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}--?[0-9]+[.]jpg")
    private const val lifetimeMs = 24L * 60 * 60 * 1000

    private fun root(cache: File) = File(cache, "drawing-photo-work")

    fun create(cache: File): File {
        val folder = root(cache)
        folder.mkdir()
        check(Files.isDirectory(folder.toPath(), NOFOLLOW_LINKS))
        return File.createTempFile(prefix, ".jpg", folder)
    }

    /** Activity recreation can overlap an import, so spare this process even after a clock jump. */
    fun expire(cache: File, now: Long = System.currentTimeMillis()) {
        val folder = root(cache)
        if (!Files.isDirectory(folder.toPath(), NOFOLLOW_LINKS)) return
        val cutoff = now - lifetimeMs
        folder.listFiles()?.forEach { file ->
            if (!file.name.startsWith(prefix) && capture.matches(file.name) &&
                Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) &&
                file.lastModified() in 1L..cutoff) file.delete()
        }
    }
}
