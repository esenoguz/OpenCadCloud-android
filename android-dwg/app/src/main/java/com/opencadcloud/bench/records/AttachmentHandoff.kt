package com.opencadcloud.bench

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

private val attachmentDirectory = Regex("attachment-[0-9]+")
private const val shareLifetimeMs = 24L * 60 * 60 * 1000

/** Run on the IO dispatcher. Never follow links or traverse drawing snapshots. */
internal fun expireSharedAttachments(cache: File, now: Long = System.currentTimeMillis()) {
    val root = File(cache, "shared-drawings")
    val cutoff = now - shareLifetimeMs
    if (Files.isSymbolicLink(root.toPath())) return
    root.listFiles()?.forEach { folder ->
        if (!attachmentDirectory.matches(folder.name) || Files.isSymbolicLink(folder.toPath()) ||
            !folder.isDirectory || folder.lastModified() !in 1L..cutoff) return@forEach
        val file = folder.listFiles()?.singleOrNull() ?: return@forEach
        if (Files.isRegularFile(file.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS) &&
            file.lastModified() in 1L..cutoff && file.delete()) folder.delete()
    }
}

/** Retain a cache copy only once Android has accepted the handoff. */
internal suspend fun openSharedAttachment(
    cache: File,
    label: String,
    download: (File) -> Unit,
    launch: (File) -> Unit,
) {
    val name = label.substringAfterLast('/').substringAfterLast('\\')
        .takeUnless { it.isBlank() || it == "." || it == ".." } ?: "attachment"
    var owned: File? = null
    var handedOff = false
    try {
        val file = withContext(Dispatchers.IO) {
            val root = File(cache, "shared-drawings").toPath()
            Files.createDirectories(root)
            val directory = Files.createTempDirectory(root, "attachment-")
            val copy = directory.resolve(name).toFile()
            owned = copy
            download(copy)
            copy
        }
        launch(file)
        handedOff = true
    } finally {
        if (!handedOff) owned?.let { copy ->
            withContext(NonCancellable + Dispatchers.IO) {
                // Never recurse through the share root or touch other handoffs.
                copy.delete()
                copy.parentFile?.delete()
            }
        }
    }
}
