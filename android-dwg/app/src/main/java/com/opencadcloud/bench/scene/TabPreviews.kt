package com.opencadcloud.bench

import java.io.File
import kotlin.math.abs

/** Covers are optional. They never authorize access or mark a drawing ready. */
internal data class PreviewSource(val file: File, val target: String, val sceneKey: String)

internal class PreviewSlot(val source: PreviewSource) {
    var frame: TabFrame? = null
}

/** Main thread only. PixelCopy callbacks hold the slot, never the scene or its mapped geometry. */
internal class TabPreviews {
    private val slots = LinkedHashMap<File, PreviewSlot>()

    fun capture(source: PreviewSource): PreviewSlot {
        val previous = slots.remove(source.file)
        val slot = previous?.takeIf { it.source == source } ?: PreviewSlot(source)
        if (slots.size >= 2) slots.remove(slots.keys.first())
        slots[source.file] = slot
        return slot
    }

    fun find(source: PreviewSource) = slots[source.file]?.takeIf { it.source == source }
    fun retain(files: Set<File>) { slots.keys.retainAll(files) }
    fun clear() = slots.clear()

    companion object {
        // Two ARGB frames limited to two million pixels each.
        const val RESERVE = 16L shl 20
    }
}

internal fun DrawingTransform.matchesViewport(restore: Triple<Double, Double, Float>): Boolean {
    if (width <= 0 || height <= 0 || zoom <= 0f) return false
    val (x, y, z) = restore
    val center = rotated(x, y)
    val sx = z / maxOf(1f, width.toFloat() / height)
    return abs(zoom / z - 1f) * maxOf(width, height) < .25f &&
        abs(panX - (-center.x * sx).toFloat()) * width < .5f &&
        abs(panY - (-center.y * sx * width / height).toFloat()) * height < .5f
}
