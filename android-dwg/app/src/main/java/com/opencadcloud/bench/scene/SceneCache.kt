package com.opencadcloud.bench

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

internal fun ByteArray.digestHex(): String {
    val digits = "0123456789abcdef"
    val result = CharArray(size * 2)
    for (i in indices) {
        val b = this[i].toInt() and 255
        result[2 * i] = digits[b ushr 4]
        result[2 * i + 1] = digits[b and 15]
    }
    return result.concatToString()
}

/** Evict complete content-addressed groups, never a single file from a valid scene. */
object SceneCache {
    internal const val BLOCK_FORMAT = 53
    // Only a scheduling hint. A recent folder may still carry its old digest
    // after editing, and the sidecar is not known until the DWG has been read.
    internal fun candidateKey(recentRoot: File, aliases: List<File>, size: Long, speculate: Boolean = false): String? {
        if (size < (4L shl 20)) return null
        val recent = aliases.asSequence()
            .filter { it.parentFile?.parentFile == recentRoot && it.isFile && it.length() == size }
            .maxByOrNull { it.lastModified() }
            ?: (if (speculate) sameSizeHint(recentRoot, size) else null) ?: return null
        if (File(recent.path + ".edited").exists() || CadTextGlyphs.sidecar(recent).isFile) return null
        val digest = recent.parentFile!!.name
        if (!digest.matches(Regex("[0-9a-f]{64}"))) return null
        return java.security.MessageDigest.getInstance("SHA-256")
            .digest(digest.toByteArray()).digestHex()
    }

    // A different provider URI may refer to a known drawing. Only schedule
    // checksum work here. The staged digest and layer key still decide reuse.
    private fun sameSizeHint(root: File, size: Long): File? {
        if (size < (8L shl 20) || !root.isDirectory) return null
        return runCatching {
            Files.newDirectoryStream(root.toPath()).use { dirs ->
                dirs.asSequence().take(32).filter {
                    it.fileName.toString().matches(Regex("[0-9a-f]{64}")) &&
                        Files.isDirectory(it, LinkOption.NOFOLLOW_LINKS)
                }.firstNotNullOfOrNull { dir ->
                    Files.newDirectoryStream(dir).use { files ->
                        files.asSequence().take(8).firstOrNull {
                            it.fileName.toString().endsWith(".dwg", true) &&
                                Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) && Files.size(it) == size
                        }?.toFile()
                    }
                }
            }
        }.getOrNull()
    }

    internal fun <T : Any> verifiedTask(candidate: String?, actual: String, early: T?, start: () -> T): T =
        if (candidate == actual && early != null) early else start()

    // Final render records supply the frame used for viewport restoration,
    // measurements and markup. Never coerce strings or use UI defaults here.
    internal fun validReport(field: (String) -> Any?): Boolean {
        if (field("dwgReader") != "ACadRust") return false
        if (field("blockView") == true && field("blockFormat") != BLOCK_FORMAT) return false
        if (field("error") != null || field("preview")?.let { it != false } == true) return false
        fun number(name: String) = (field(name) as? Number)?.toDouble() ?: Double.NaN
        val scale = number("modelScale")
        val units = number("insunits")
        val segments = number("segments")
        return scale.isFinite() && scale > 0.0 &&
            number("modelOriginX").isFinite() && number("modelOriginY").isFinite() &&
            units in 0.0..65535.0 && units == units.toInt().toDouble() &&
            segments in 0.0..Int.MAX_VALUE.toDouble() && segments == segments.toInt().toDouble()
    }

    // Submit only after the actual source and sidecar have been hashed. The
    // verification task is already ahead of this work on the same serial executor.
    internal fun <T : Any, M : Any> prefetchVerified(
        executor: java.util.concurrent.Executor,
        candidate: String?,
        actual: String,
        verification: java.util.concurrent.Future<Pair<M?, Long>>,
        active: () -> Boolean,
        load: (M) -> T?,
    ): java.util.concurrent.CompletableFuture<T?>? {
        if (candidate != actual || !active()) return null
        return try {
            java.util.concurrent.CompletableFuture.supplyAsync({
                try {
                    val metadata = verification.get().first
                    if (metadata == null || !active()) null else load(metadata)?.takeIf { active() }
                } catch (_: Exception) {
                    null
                } catch (_: OutOfMemoryError) {
                    null
                }
            }, executor)
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            null
        }
    }

    internal fun needsRam(available: Long, sourceBytes: Long): Boolean =
        available < workspaceBytes(sourceBytes)

    internal fun workspaceBytes(sourceBytes: Long): Long {
        val mb = 1024L * 1024
        val estimate = sourceBytes.takeIf { it > 0 } ?: (128 * mb)
        if (estimate > (Long.MAX_VALUE - 128 * mb) / 24) return Long.MAX_VALUE
        return maxOf(512 * mb, 128 * mb + estimate * 24)
    }

    // Only formats emitted by the decoder and SceneDirectory are disposable.
    private val generated = Regex(
        "[a-f0-9]{64}[.](?:json|occ|occ-[0-9]+[.]part|bvh(?:[.]part)?|" +
            "scene(?:[.](?:tiles|preview|fill|snap|raw|phase|visible|visiblefill|blocks|tileindex|fillorder|coarse|fine|images))?(?:[.]part)?)"
    )

    private fun artifact(file: File) =
        generated.matches(file.name) && Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)

    private val version = Regex("dwg-v[0-9]+-[a-z0-9-]+")

    fun clearGenerated(noBackup: File) {
        val parent = File(noBackup, "drawing-scenes")
        if (Files.isSymbolicLink(parent.toPath())) return
        for (folder in parent.listFiles().orEmpty()) {
            if (version.matches(folder.name) && Files.isDirectory(folder.toPath(), LinkOption.NOFOLLOW_LINKS))
                makeRoom(folder, keep = "", requiredFree = 0, budget = 0)
        }
    }

    /** Active decoder files must survive OS cache eviction, and must not enter backups. */
    fun workspace(noBackup: File, engineVersion: String): File {
        require(version.matches(engineVersion)) { "Invalid scene workspace version" }
        val parent = File(noBackup, "drawing-scenes")
        val root = File(parent, engineVersion)
        // Do not follow a redirected workspace outside app-owned no-backup storage.
        if (parent.canonicalFile.parentFile != noBackup.canonicalFile ||
            root.canonicalFile.parentFile != parent.canonicalFile)
            throw java.io.IOException("Invalid scene workspace location")
        if (!root.mkdirs() && !root.isDirectory)
            throw java.io.IOException("Cannot create drawing workspace")
        return root
    }

    /** Retire only generated artifacts from incompatible engine versions. Never DWGs. */
    fun retireVersions(parent: File, current: File) {
        parent
            .listFiles()
            .orEmpty()
            .filter {
                it != current && version.matches(it.name) &&
                    Files.isDirectory(it.toPath(), LinkOption.NOFOLLOW_LINKS)
            }
            .forEach { folder ->
                folder
                    .listFiles()
                    .orEmpty()
                    .filter(::artifact)
                    .forEach { it.delete() }
            }
    }

    /** Never sacrifice cached scenes if the full disk workspace cannot fit anyway. */
    fun reclaimForOpen(root: File, keep: String, required: Long, free: () -> Long = { root.usableSpace }) {
        val missing = required - free()
        if (missing <= 0L) return
        val possible = root.listFiles().orEmpty().asSequence()
            .filter { artifact(it) && !it.name.startsWith(keep) }
            .sumOf { it.length() }
        if (possible >= missing) makeRoom(root, keep, required, freeBytes = free)
    }

    /** Release only reproducible cache groups when decode workspace needs disk space. */
    fun makeRoom(
        root: File,
        keep: String,
        requiredFree: Long,
        budget: Long = Long.MAX_VALUE,
        freeBytes: () -> Long = { root.usableSpace },
    ) {
        if (budget == Long.MAX_VALUE && freeBytes() >= requiredFree) return
        // A miss creates the active scene after eviction. Give inactive entries
        // the same allowance on a hit, while still enforcing actual free space.
        val groups = root.listFiles().orEmpty()
            .filter { artifact(it) && it.name.take(64) != keep }
            .groupBy { it.name.take(64) }
        var total = groups.values.sumOf { files -> files.sumOf { it.length() } }
        if (total <= budget && freeBytes() >= requiredFree) return
        val oldestFirst = groups.entries.sortedBy { it.value.maxOf(File::lastModified) }
        for ((hash, files) in oldestFirst) {
            // Invalidate the commit record first in case eviction is interrupted.
            val record = files.firstOrNull { it.name == "$hash.occ" }
            if (record != null) {
                val bytes = record.length()
                if (!record.delete()) continue
                total -= bytes
            }
            for (file in files) {
                if (file == record) continue
                val bytes = file.length()
                if (file.delete()) total -= bytes
            }
            if (total <= budget && freeBytes() >= requiredFree) break
        }
    }

    fun touch(root: File, hash: String) {
        val now = System.currentTimeMillis()
        root.listFiles().orEmpty()
            .filter { it.name.startsWith(hash + ".") && artifact(it) }
            .forEach { it.setLastModified(now) }
    }
}
