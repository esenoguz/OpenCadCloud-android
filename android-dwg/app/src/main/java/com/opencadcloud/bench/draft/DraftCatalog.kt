package com.opencadcloud.bench

internal fun readDraftCatalog(json: String, ox: Double, oy: Double, scale: Double): List<DraftEntry> {
    require(ox.isFinite() && oy.isFinite() && scale.isFinite() && scale > 0) {
        "Çizimi yeniden açın."
    }
    val data = org.json.JSONArray(json)
    return (0 until data.length()).mapNotNull { i ->
        val item = data.getJSONObject(i)
        val handle = item.getString("handle").toLong(16)
        val raw = item.getJSONArray("points")
        val pts =
            List(raw.length()) { j ->
                val a = raw.getJSONArray(j)
                MeasurePoint(
                    (a.getDouble(0) - ox) / scale,
                    (a.getDouble(1) - oy) / scale,
                )
            }
        val height =
            item.getDouble("height").takeIf { it > 0 }?.div(scale)
        val command =
            DraftCommand(
                DraftTool.entries[item.getInt("kind")],
                pts,
                item.optInt("closed") == 1,
                color = item.getInt("color"),
                textHeight = height,
                handle = handle,
            )
        if (command.valid()) DraftEntry(handle, command)
        else null
    }
}
