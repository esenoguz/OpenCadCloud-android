package com.opencadcloud.bench

import java.security.MessageDigest
import org.json.JSONObject

internal data class DwgLayer(val id: String, val name: String, val visible: Boolean) {
    val applicationLayer get() = name.equals("OpenCadCloud", true) || name.startsWith("OpenCadCloud-", true)
}

internal data class LayerView(
    val visibility: LayerVisibility = LayerVisibility(),
    val specification: String = "",
)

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

    fun change(layers: List<DwgLayer>, enabled: Boolean): LayerVisibility {
        val next = overrides.toMutableMap()
        for (layer in layers) {
            if (layer.visible == enabled) next.remove(layer.id) else next[layer.id] = enabled
        }
        return copy(overrides = next)
    }

    fun specification(frame: String?): String {
        if (overrides.isEmpty()) return ""
        val flags = overrides.toSortedMap().entries.joinToString(",") { (handle, show) ->
            (if (show) "+" else "-") + handle
        }
        return if (frame == null) flags else flags + ";" + frame.replace(':', ',')
    }
}

internal fun layerCacheKey(source: String, specification: String): String {
    if (specification.isEmpty()) return source
    return MessageDigest.getInstance("SHA-256")
        .digest("layers-v1/$source/$specification".toByteArray()).digestHex()
}

internal fun JSONObject.drawingLayers(): List<DwgLayer> {
    val rows = optJSONArray("layers") ?: return emptyList()
    return List(rows.length()) { index ->
        val row = rows.getJSONArray(index)
        DwgLayer(row.getString(0), row.getString(1), row.getBoolean(2))
    }.distinctBy { it.id }
        .sortedWith(compareByDescending<DwgLayer> { it.applicationLayer }.thenBy { it.name.lowercase() })
}
