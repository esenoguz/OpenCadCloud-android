package com.opencadcloud.bench

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/** Shared only by decodes of the same DWG and verified font sidecar, independent of layer choice. */
internal object OutlineCache {
    private const val DIRECTORY = "dwg-outlines"
    private const val VERSION = "v1"
    // OCCOUT01 needs a prefix, one record with a nonempty key and a commit trailer.
    // The isolated reader verifies the actual records and checksum.
    private const val MIN_ENTRY = 8L + 8 + 1 + 16
    private const val MAX_ENTRY = 32L * 1024 * 1024
    private const val MAX_TOTAL = 128L * 1024 * 1024
    private const val RESERVE = 512L * 1024 * 1024
    private val key = Regex("[a-f0-9]{64}")
    private val entry = Regex("v[0-9]+-[a-f0-9]{64}[.]outlines")

    // APK changes can replace bundled fonts. System updates can change glyph shaping.
    fun forDrawing(context: android.content.Context, sourceKey: String): File {
        val version = context.applicationInfo.sourceDir + "/" + android.os.Build.FINGERPRINT
        return file(context.cacheDir, layerCacheKey(sourceKey, version))
    }

    fun file(cacheDir: File, sourceKey: String): File {
        require(key.matches(sourceKey))
        return File(File(cacheDir, DIRECTORY), "$VERSION-$sourceKey.outlines")
    }

    fun job(cacheDir: File, destination: File, workspace: File): Job {
        val sourceKey = destination.name.removePrefix("$VERSION-").removeSuffix(".outlines")
        require(destination == file(cacheDir, sourceKey))
        return Job(destination, workspace)
    }

    class Job(private val destination: File, private val workspace: File) {
        private var pending: File? = null
        private var finished = false

        fun readable(): File? {
            if (!Files.isDirectory(destination.parentFile!!.toPath(), NOFOLLOW_LINKS) ||
                !Files.isRegularFile(destination.toPath(), NOFOLLOW_LINKS) ||
                destination.length() !in MIN_ENTRY..MAX_ENTRY) return null
            destination.setLastModified(System.currentTimeMillis())
            return destination
        }

        // Never return a writable descriptor for the published file, even on a repeated open.
        @Synchronized fun beginWrite(): File {
            check(!finished && pending == null)
            if (workspace.usableSpace < RESERVE + MAX_ENTRY) throw IOException("Outline cache disabled")
            return File.createTempFile("dwg-outlines-", ".part", workspace).also { pending = it }
        }

        @Synchronized fun discard() {
            finished = true
            pending?.delete()
            pending = null
        }

        @Synchronized fun commit(): Boolean {
            return try {
                val source = pending ?: return false
                publish(source, destination)
            } catch (_: Exception) {
                // The scene remains usable when cache storage is unavailable.
                false
            } finally {
                discard()
            }
        }
    }

    @Synchronized private fun publish(source: File, destination: File): Boolean {
        if (!Files.isRegularFile(source.toPath(), NOFOLLOW_LINKS)) return false
        val bytes = source.length()
        if (bytes !in MIN_ENTRY..MAX_ENTRY) return false
        val root = requireNotNull(destination.parentFile)
        if (!root.mkdir() && !Files.isDirectory(root.toPath(), NOFOLLOW_LINKS)) return false
        if (root.usableSpace < RESERVE + bytes) return false

        // A decoder can still hold its job descriptor while the result is delivered.
        // Publish a bounded private copy so late writes cannot mutate a cache hit.
        // This synchronized publisher is the only writer in the app process. Recover
        // its single private scratch file if Android killed a previous publication.
        val copy = File(root, "publish.part")
        Files.deleteIfExists(copy.toPath())
        Files.createFile(copy.toPath())
        try {
            val copied = source.inputStream().use { input ->
                copy.outputStream().use { output -> AttachmentCopy.copy(input, output, bytes) }
            }
            if (copied != bytes || !makeRoom(root, destination, bytes)) return false
            Files.move(copy.toPath(), destination.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            return true
        } finally {
            copy.delete()
        }
    }

    private fun makeRoom(root: File, destination: File, bytes: Long): Boolean {
        val others = root.listFiles()?.filter {
            it != destination && entry.matches(it.name) && Files.isRegularFile(it.toPath(), NOFOLLOW_LINKS)
        } ?: return false
        var total = bytes + others.sumOf { it.length() }
        if (total <= MAX_TOTAL) return true
        for (old in others.sortedBy { it.lastModified() }) {
            val size = old.length()
            if (old.delete()) total -= size
            if (total <= MAX_TOTAL) return true
        }
        return false
    }
}
