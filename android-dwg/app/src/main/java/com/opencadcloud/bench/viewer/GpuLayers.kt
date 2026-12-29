package com.opencadcloud.bench

import java.nio.ByteBuffer
import org.json.JSONObject

/** One immutable palette snapshot per change, shared by snapping and the render thread. */
internal class GpuLayers(
    private val colors: IntArray,
    dependencies: List<List<String>>,
    private val masks: Set<String> = emptySet(),
    val ordered: Boolean = false,
) {
    private class Snapshot(val palette: IntArray, val version: Long) {
        // Only allocate the JNI filter when a spatial query actually needs it.
        val visibility: ByteBuffer by lazy {
            ByteBuffer.allocateDirect(palette.size).apply {
                for (ink in palette) put(if (ink and HIDDEN == 0) 1.toByte() else 0.toByte())
                rewind()
            }
        }
    }
    // Each negative group describes a covering mask. Its interior appears
    // when at least one layer in that mask's INSERT chain is hidden.
    private val required = dependencies.map { row -> row.filterNot { it.startsWith('!') } }
    private val covering = dependencies.map { row ->
        row.filter { it.startsWith('!') }.map { it.substring(1).split(',') }
    }
    private val defaults = if (covering.all { it.isEmpty() }) colors else resolve(emptySet())
    @Volatile private var state = Snapshot(defaults, 0)
    val version get() = state.version
    val palette get() = state.palette
    val visibility get() = state.visibility
    val allVisible get() = palette === colors

    fun visible(index: Int) = palette.getOrNull(index)?.let { it and HIDDEN == 0 } ?: false
    fun rgb(index: Int) = colors.getOrElse(index) { 0 } and 0xffffff

    val needsDecoder get() = !ordered || masks.isNotEmpty()

    // Check the immutable selection used to decode this packet. Successive palette
    // edits must never change the baseline for clipped or omitted geometry.
    fun canChange(base: LayerVisibility, next: LayerVisibility) =
        masks.none { base.overrides[it] != next.overrides[it] }

    private fun resolve(hidden: Set<String>) = IntArray(colors.size) { index ->
        val omitted = required[index].any { it in hidden } ||
            covering[index].any { chain -> chain.none { it in hidden } }
        if (omitted) colors[index] or HIDDEN else colors[index]
    }

    // Speculation never changes the published snap filter or its revision.
    fun previewPalette(hidden: Set<String>): IntArray =
        if (hidden.isEmpty()) defaults else resolve(hidden)

    fun update(hidden: Set<String>) {
        val result = previewPalette(hidden)
        if (result.contentEquals(palette)) return
        // Default-off layers can remain in the hidden set without contributing any
        // materials. Restore the unfiltered snap fast path in that case.
        state = Snapshot(if (result.contentEquals(colors)) colors else result, version + 1)
    }

    companion object {
        const val FORMAT = 38
        private const val HIDDEN = 0x1000000

        fun read(json: JSONObject): GpuLayers? {
            val rows = json.optJSONArray("gpuMaterials") ?: return null
            val colors = IntArray(rows.length())
            val dependencies = List(rows.length()) { index ->
                val row = rows.getJSONArray(index)
                colors[index] = row.getInt(0)
                List(row.length() - 1) { row.getString(it + 1) }
            }
            val masks = json.optJSONArray("gpuMasks")
            val blocked = buildSet {
                if (masks != null) repeat(masks.length()) { add(masks.getString(it)) }
            }
            // Keep legacy color decoding, but require both proofs before switching.
            val ordered = json.opt("orderedGpu") == true && masks != null
            return GpuLayers(colors, dependencies, blocked, ordered)
        }
    }
}

internal fun LayerVisibility.hiddenIds(layers: List<DwgLayer>) = buildSet {
    for (layer in layers) if (!visible(layer)) add(layer.id)
}
