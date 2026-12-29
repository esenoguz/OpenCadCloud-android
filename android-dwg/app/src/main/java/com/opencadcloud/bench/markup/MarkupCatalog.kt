package com.opencadcloud.bench

/** One immutable revision, owned by the activity on the main thread. */
internal class MarkupCatalog {
    private var revision: DraftBinding? = null
    private var rows: List<MarkupEntry>? = null
    private var sourceJson: String? = null

    fun snapshot(binding: DraftBinding?) = sourceJson.takeIf { binding != null && revision == binding }

    fun get(binding: DraftBinding?) = rows.takeIf { binding != null && revision == binding }

    fun clear() {
        revision = null
        rows = null
        sourceJson = null
    }

    fun remember(binding: DraftBinding?, entries: List<MarkupEntry>, json: String? = null) {
        clear()
        // Avoid retaining unusually large catalogs after closing the editor.
        if (binding == null || entries.size > 2048 || entries.sumOf { it.note.length } > 262144) return
        revision = binding
        rows = entries
        sourceJson = json?.takeIf { it.length <= 512 * 1024 }
    }
}

internal fun readMarkupCatalog(json: String, ox: Double, oy: Double, modelScale: Double): List<MarkupEntry> {
    val entries =
        org.json.JSONArray(json)
    return List(entries.length()) { i ->
        entries.getJSONObject(i).let {
            val rect = it.getJSONArray("rect")
            val r = List(4) { i -> rect.getDouble(i) }
            val bounds =
                if (ox.isFinite() && oy.isFinite() && modelScale > 0)
                    MeasurePoint(
                        (r[0] - ox) / modelScale,
                        (r[1] - oy) / modelScale,
                    ) to
                        MeasurePoint(
                            (r[0] + r[2] - ox) / modelScale,
                            (r[1] + r[3] - oy) / modelScale,
                        )
                else null
            MarkupEntry(
                it.getString("handle"),
                markupPlainText(it.getString("note")),
                r,
                bounds,
                it.optInt("color", 1),
                it.optLong("createdAt", 0),
                it.optBoolean("mtext", false),
                layerHandle = if (it.has("layerHandle")) {
                    val id = it.getString("layerHandle").toULong()
                    require(id != 0uL)
                    id.toString()
                } else null,
                standalone = it.optBoolean("standalone", false),
            )
        }
    }
}
