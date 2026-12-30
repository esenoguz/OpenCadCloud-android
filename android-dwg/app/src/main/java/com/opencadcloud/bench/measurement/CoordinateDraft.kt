package com.opencadcloud.bench

import org.json.JSONArray
import org.json.JSONObject

/** Omitted fields still belong to the catalog, including their exact source values. */
internal data class TablePlacement(val origin: MeasurePoint?, val height: Double?) {
    init {
        require(origin != null || height != null)
        require(origin == null || (origin.x.isFinite() && origin.y.isFinite() && origin.z == null))
        require(height == null || (height.isFinite() && height > 0.0))
    }

    fun encode() = JSONObject().apply {
        origin?.let { put("points", DraftSession.points(listOf(it))) }
        height?.let { put("height", it) }
    }

    companion object {
        fun changed(table: CoordinateTable?, origin: MeasurePoint, height: Double): TablePlacement? {
            val position = origin.takeUnless { it == table?.origin }
            val size = height.takeUnless { it == table?.height }
            return if (position == null && size == null) null else TablePlacement(position, size)
        }

        fun read(state: JSONObject?): TablePlacement? = state?.optJSONObject("placement")?.let {
            val origin = it.optJSONArray("points")?.let { a -> DraftSession.points(a, 1).single() }
            TablePlacement(origin, if (it.has("height")) it.getDouble("height") else null)
        }
    }
}

// Keep labels out of geometry and DWG payloads. Null denotes a manual pick,
// while an empty string denotes an imported row with no supplied point name.
internal fun JSONObject.putPointNames(names: List<String?>): JSONObject = apply {
    if (names.any { it != null }) put("pointNames", JSONArray(names))
}

internal fun JSONObject?.pointNames(count: Int): List<String?> {
    val names = this?.optJSONArray("pointNames") ?: return emptyList()
    if (names.length() > count || count > 255) return emptyList()
    return List(names.length()) { i ->
        (names.opt(i) as? String)?.takeIf { it.length <= 80 && it.none(Char::isISOControl) }
    }
}

internal fun tableDraftKey(handle: Long) = "table-$handle"

internal fun CoordinateTable.storeRows(state: JSONObject, points: List<MeasurePoint>, imported: Boolean,
    placement: TablePlacement? = null,
    names: List<String?> = emptyList(),
) {
    require(handle > 0 && points.size <= 255)
    val key = tableDraftKey(handle)
    if (points == rows && placement == null && names.none { it != null }) {
        state.remove(key)
        return
    }
    // Keep source indices, not coordinate matches. Coincident rows can have different origins.
    val indices = java.util.IdentityHashMap<MeasurePoint, Int>()
    rows.forEachIndexed { index, row -> indices[row] = index }
    val order = JSONArray()
    points.forEach { order.put(indices[it] ?: -1) }
    state.put(key, JSONObject().putPointNames(names).put("points", DraftSession.points(points))
        .put("placement", placement?.encode()).put("order", order).put("importedZ", imported && points.any { it.z != null }))
}

internal fun CoordinateTable.restoreRows(entry: JSONObject): List<MeasurePoint> {
    val points = DraftSession.points(entry.getJSONArray("points"), 255)
    val order = entry.getJSONArray("order")
    require(order.length() == points.size)
    return points.mapIndexed { i, p ->
        val source = order.getInt(i)
        if (source == -1) p else rows[source]
    }
}
