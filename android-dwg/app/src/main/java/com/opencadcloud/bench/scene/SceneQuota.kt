package com.opencadcloud.bench

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

/** Disk retention only. Run on the worker after the renderer has mapped every section. */
internal object SceneQuota {
    private const val MIB = 1048576L
    private const val CAP = 2048 * MIB
    private const val RESERVE = 512 * MIB
    private const val SATURATION = RESERVE + 5 * CAP
    data class Usage(val drawings: Int, val bytes: Long, val limit: Long)

    private const val MAX_DRAWINGS = 10
    private val outline = Regex("v[0-9]+-[a-f0-9]{64}[.]outlines")
    private val owner = Regex("[a-f0-9]{64}[.]owner-([a-f0-9]{64})")

    // Include reclaimable bytes so merely populating the cache cannot shrink its own budget.
    internal fun budget(free: Long, retained: Long): Long {
        val available = free.coerceIn(0, SATURATION) + retained.coerceIn(0, SATURATION)
        return ((available - RESERVE).coerceAtLeast(0) / 5).coerceAtMost(CAP)
    }

    private data class Entry(val record: File, val files: List<File>, val drawing: String) {
        val bytes = files.sumOf { it.length() }
        val stamp = record.lastModified()

        fun evict(): Long {
            // A failed invalidation must leave every section intact.
            val size = record.length()
            if (!record.delete()) return 0
            var released = size
            for (file in files) if (file != record) {
                val length = file.length()
                if (file.delete()) released += length
            }
            return released
        }
    }

    // The zero-byte owner marker joins independently keyed layer variants and shared
    // outlines without opening a DWG, parsing scene JSON or reading geometry again.
    @Synchronized
    fun trim(main: File, layers: File, fonts: File, current: File, key: String,
             outlineFile: File, free: () -> Long = { main.usableSpace }): Usage {
        val active = File(current, "$key.occ")
        val digest = outlineFile.name.removePrefix("v1-").removeSuffix(".outlines")
        val marker = File(current, "$key.owner-$digest")
        if (owner.matches(marker.name) && Files.isRegularFile(active.toPath(), NOFOLLOW_LINKS) &&
            !marker.exists()) runCatching { marker.createNewFile() }

        val entries = mutableListOf<Entry>()
        for (folder in listOf(main, layers)) {
            if (!Files.isDirectory(folder.toPath(), NOFOLLOW_LINKS)) continue
            val groups = folder.listFiles().orEmpty().filter { SceneCache.artifact(it) }
                .groupBy { it.name.take(64) }
            for ((id, files) in groups) {
                // Do not race an incomplete decoder job or a layer publication.
                val record = files.firstOrNull { it.name == "$id.occ" } ?: continue
                val markers = files.filter { owner.matches(it.name) }
                if (record == active && marker in markers) markers.filter { it != marker }.forEach { it.delete() }
                val linked = markers.firstOrNull()?.name?.substringAfter(".owner-")
                entries.add(Entry(record, files, if (record == active) digest else linked ?: id))
            }
        }
        val byDrawing = entries.groupBy { it.drawing }
        val outlines = if (Files.isDirectory(fonts.toPath(), NOFOLLOW_LINKS))
            fonts.listFiles().orEmpty().filter {
                outline.matches(it.name) && Files.isRegularFile(it.toPath(), NOFOLLOW_LINKS)
            }.groupBy { it.name.substringAfter('-').substringBefore('.') }
        else emptyMap()
        for ((id, files) in outlines) if (id !in byDrawing) files.forEach { it.delete() }

        var total = entries.sumOf { it.bytes } +
            outlines.filterKeys { it in byDrawing }.values.sumOf { files -> files.sumOf { it.length() } }
        val limit = budget(free(), total)
        var count = byDrawing.size
        if (count <= MAX_DRAWINGS && total <= limit) return Usage(count, total, limit)
        // If the current scene alone cannot fit, do not evict every useful smaller scene first.
        val oversized = entries.any { it.record == active && it.bytes > limit }
        val oldest = byDrawing.entries.sortedWith(
            compareBy<Map.Entry<String, List<Entry>>> { (it.key == digest) != oversized }
                .thenBy { group -> group.value.maxOf { it.stamp } }
        )
        for ((id, scenes) in oldest) {
            // Prefer removing extra layer variants before the active mapped scene.
            for (scene in scenes.sortedWith(compareBy<Entry> { it.record == active }.thenBy { it.stamp })) {
                if (count <= MAX_DRAWINGS && total <= limit) return Usage(count, total, limit)
                total -= scene.evict()
            }
            if (scenes.none { it.record.exists() }) {
                count--
                for (file in outlines[id].orEmpty()) {
                    val length = file.length()
                    if (file.delete()) total -= length
                }
            }
        }
        return Usage(count, total, limit)
    }
}
