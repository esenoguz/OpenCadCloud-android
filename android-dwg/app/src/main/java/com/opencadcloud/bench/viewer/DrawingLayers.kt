package com.opencadcloud.bench

import java.security.MessageDigest
import org.json.JSONObject

internal data class DwgLayer(val id: String, val name: String, val visible: Boolean) {
    val applicationLayer get() = name.equals("OpenCadCloud", true) || name.startsWith("OpenCadCloud-", true)
}

internal data class LayerView(
    val visibility: LayerVisibility = LayerVisibility(),
    val specification: String = "",
    val revision: String? = null,
) {
    // Both layer handles and the saved model frame belong to one DWG revision.
    fun forRevision(hash: String): LayerView =
        if (revision == hash) this else LayerView(revision = hash)
}

internal fun List<DwgLayer>.matchingLayers(query: String): List<DwgLayer> {
    val term = query.trim()
    return if (term.isEmpty()) this else filter { it.name.contains(term, ignoreCase = true) }
}

internal data class LayerVisibility(
    val overrides: Map<String, Boolean> = emptyMap(),
    val issues: Boolean = true,
    val tasks: Boolean = true,
    val photos: Boolean = true,
) {
    fun visible(layer: DwgLayer) = overrides[layer.id] ?: layer.visible

    // Visibility overrides are session state. Never persist them into the DWG.
    // Zero means the writer must apply its normal, source-visible layer rules.
    fun draftLayerOverride(id: String?, layers: List<DwgLayer>): Long {
        if (id == null || overrides[id] != true) return 0L
        if (layers.none { it.id == id && !it.visible }) return 0L
        return id.toLongOrNull()?.takeIf { it > 0 } ?: 0L
    }

    fun change(layers: List<DwgLayer>, enabled: Boolean): LayerVisibility {
        val next = overrides.toMutableMap()
        for (layer in layers) {
            if (layer.visible == enabled) next.remove(layer.id) else next[layer.id] = enabled
        }
        return copy(overrides = next)
    }

    // In-place replacements keep the live camera and snap coordinate system,
    // even when the last override is removed. Ordinary opens may auto-fit.
    fun specification(frame: String?, keepFrame: Boolean = false): String {
        if (overrides.isEmpty() && !keepFrame) return ""
        val flags = overrides.toSortedMap().entries.joinToString(",") { (handle, show) ->
            (if (show) "+" else "-") + handle
        }
        return if (frame == null) flags else flags + ";" + frame.replace(':', ',')
    }
}

internal fun layerCacheKey(source: String, specification: String): String {
    if (specification.isEmpty()) return source
    return MessageDigest.getInstance("SHA-256")
        .digest("layers-v97/$source/$specification".toByteArray()).digestHex()
}

internal fun JSONObject.drawingLayers(): List<DwgLayer> {
    val rows = optJSONArray("layers") ?: return emptyList()
    return List(rows.length()) { index ->
        val row = rows.getJSONArray(index)
        DwgLayer(row.getString(0), row.getString(1), row.getBoolean(2))
    }.distinctBy { it.id }
        .sortedWith(compareByDescending<DwgLayer> { it.applicationLayer }.thenBy { it.name.lowercase() })
}
