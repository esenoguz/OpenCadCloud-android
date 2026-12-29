package com.opencadcloud.bench

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime

/** Already decoded drawing and its matching pick index. No Activity, surface or GPU handle. */
internal data class TabScene(
    val scene: RenderScene,
    val snaps: SnapIndex,
    val report: String,
    val original: File,
    val target: String,
    val revision: String,
    val packet: VulkanScene?,
    val sceneKey: String = "",
)

internal data class TabFrame(
    val bitmap: android.graphics.Bitmap, val pose: DrawingTransform,
    val background: Int, val light: Boolean, val weights: Boolean,
)

internal data class TabFileStamp(val bytes: Long, val modified: FileTime, val key: Any?) {
    companion object {
        fun read(file: File): TabFileStamp? {
            val path = file.toPath()
            val attributes = try {
                Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            } catch (_: java.nio.file.NoSuchFileException) { return null }
            require(attributes.isRegularFile)
            return TabFileStamp(attributes.size(), attributes.lastModifiedTime(), attributes.fileKey())
        }
    }
}

/** All file checks run on the serial DWG worker. Cache loss always falls back to verified open. */
internal class TabSceneCache {
    private data class Entry(val value: TabScene, val files: Map<File,TabFileStamp?>, val bytes: Long,
                             val sources: List<File>)
    private val entries = LinkedHashMap<File,Entry>(8,.75f,true)

    @Synchronized fun clear() = entries.clear()
    @Synchronized fun retain(open: Set<File>) { entries.keys.retainAll(open) }

    @Synchronized private fun trim(limit: Long) {
        var size = entries.values.sumOf { it.bytes }
        val oldest = entries.values.iterator()
        while ((size > limit || entries.size > 8) && oldest.hasNext()) {
            size -= oldest.next().bytes
            oldest.remove()
        }
    }

    fun put(value: TabScene, directory: SceneDirectory, targetFile: File?, limit: Long) {
        trim(limit)
        if (limit <= 0 || value.scene.volatileStorage) return
        runCatching {
            val mapped = directory.retainedFiles()
            val sources = listOfNotNull(value.original, targetFile).distinct()
            val watched = (mapped + sources + sources.map(CadTextGlyphs::sidecar)).associateWith(TabFileStamp::read)
            if ((mapped + sources).any { watched[it] == null }) return
            // Include extra space for the decoded spatial index, tile objects and command buffers.
            val bytes = (10L shl 20) + mapped.sumOf { watched.getValue(it)!!.bytes } +
                watched.getValue(mapped.first { it.extension == "bvh" })!!.bytes * 2 +
                value.scene.blocks.placements.size * 192L
            if (bytes > limit) {
                clear()
                return
            }
            synchronized(this) {
                entries[value.original] = Entry(value,watched,bytes,sources)
                trim(limit)
            }
        }
    }

    fun get(original: File, target: String, limit: Long): TabScene? {
        val entry = synchronized(this) {
            trim(limit)
            entries[original]
        } ?: return null
        if (entry.value.target == target && runCatching {
            entry.files.all { (file, stamp) -> TabFileStamp.read(file) == stamp } &&
                entry.sources.all { CadTextGlyphs.sha256(it) == entry.value.revision }
        }.getOrDefault(false)) return entry.value
        synchronized(this) { entries.remove(original) }
        return null
    }

    companion object {
        fun budget(sceneBudget: Long, heapFree: Long, low: Boolean): Long {
            if (low || heapFree < (48L shl 20)) return 0
            return minOf(384L shl 20, sceneBudget / 2, heapFree).coerceAtLeast(0)
        }
    }
}
