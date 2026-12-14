package com.opencadcloud.bench

import org.json.JSONArray
import org.json.JSONObject

/** Identity includes the exact source revision and normalization frame; never replay onto another DWG. */
internal data class DraftBinding(val uri: String, val revision: String, val frame: String)

internal object DraftSession {
    const val MAX_BYTES = 262144

    fun wrap(binding: DraftBinding, state: JSONObject): String = JSONObject()
        .put("schema", 1).put("uri", binding.uri).put("revision", binding.revision)
        .put("frame", binding.frame).put("state", state).toString().also {
            require(it.toByteArray(Charsets.UTF_8).size <= MAX_BYTES)
        }

    fun restore(binding: DraftBinding, raw: String?, transaction: String? = null): JSONObject? = runCatching {
        if (raw == null || raw.toByteArray(Charsets.UTF_8).size > MAX_BYTES) return null
        val value = JSONObject(raw)
        if (value.getInt("schema") != 1 || value.getString("uri") != binding.uri) return null
        val oldFrame = value.getString("frame")
        val state = value.getJSONObject("state")
        if (value.getString("revision") == binding.revision)
            return if (oldFrame == binding.frame) state else null
        val commit = JSONObject(transaction ?: return null)
        if (commit.getString("from") != value.getString("revision") ||
            commit.getString("to") != binding.revision) return null
        commit.optJSONObject("clearCurrent")?.let { snapshot ->
            val keys = snapshot.keys().asSequence().toList()
            if (keys.all { state.opt(it)?.toString() == snapshot.opt(it)?.toString() })
                keys.forEach { state.remove(it) }
        }
        val submitted = commit.getJSONArray("submitted")
        val pending = state.optJSONArray("pending") ?: JSONArray()
        val remaining = (0 until pending.length()).map { markup(pending.getJSONObject(it)) }.toMutableList()
        val currentPoints = points(state.optJSONArray("points"), 2)
        val current = if (currentPoints.size == 2) MarkupDraft(currentPoints[0], currentPoints[1],
            state.optString("note").trim(), state.optInt("color", 1)) else null
        for (i in 0 until submitted.length()) {
            val item = markup(submitted.getJSONObject(i))
            if (remaining.firstOrNull() == item) remaining.removeAt(0)
            else if (current == item) {
                state.put("points", JSONArray()).put("note", "").remove("editing")
            } else return null // ambiguous history must not replay mutations
        }
        state.put("pending", JSONArray().also { a -> remaining.forEach { a.put(markup(it)) } })
        if (oldFrame != binding.frame) rebase(state, oldFrame, binding.frame)
        state
    }.getOrNull()

    /** A verified publication may expand extents; preserve remaining drafts in world coordinates. */
    private fun rebase(state: JSONObject, from: String, to: String) {
        fun frame(raw: String) = raw.split(':').map(String::toDouble).also {
            require(it.size == 3 && it.all(Double::isFinite) && it[2] > 0)
        }
        val old = frame(from)
        val next = frame(to)
        fun visit(value: JSONObject) {
            for (key in value.keys().asSequence().toList()) {
                val child = value.get(key)
                if ((key == "points" || key == "bounds") && child is JSONArray) {
                    value.put(key, points(points(child).map {
                        MeasurePoint((old[0] + it.x * old[2] - next[0]) / next[2],
                            (old[1] + it.y * old[2] - next[1]) / next[2])
                    }))
                } else if (key == "height" && child is Number) {
                    value.put(key, child.toDouble() * old[2] / next[2])
                } else if (child is JSONObject) visit(child)
                else if (child is JSONArray) for (i in 0 until child.length()) child.optJSONObject(i)?.let(::visit)
            }
        }
        visit(state)
    }

    fun points(points: List<MeasurePoint>): JSONArray = JSONArray().also { array ->
        points.forEach { array.put(JSONArray().put(it.x).put(it.y)) }
    }

    fun points(array: JSONArray?, maximum: Int = 4096): List<MeasurePoint> {
        if (array == null) return emptyList()
        require(array.length() <= maximum)
        return (0 until array.length()).map {
            val item = array.getJSONArray(it)
            require(item.length() == 2)
            MeasurePoint(item.getDouble(0), item.getDouble(1)).also { p ->
                require(p.x.isFinite() && p.y.isFinite())
            }
        }
    }

    fun markup(value: MarkupDraft): JSONObject = JSONObject()
        .put("points", points(listOf(value.start, value.end))).put("note", value.note).put("color", value.color)

    fun markup(value: JSONObject): MarkupDraft {
        val p = points(value.getJSONArray("points"), 2)
        val note = value.getString("note")
        val color = value.getInt("color")
        require(p.size == 2 && note.toByteArray().size <= 2048 && color in markupPalette)
        return MarkupDraft(p[0], p[1], note, color)
    }

    fun command(command: DraftCommand): JSONObject = JSONObject()
        .put("tool", command.tool.name).put("points", points(command.points))
        .put("text", command.text).put("color", command.color).put("closed", command.closed)
        .put("height", command.textHeight).put("handle", command.handle)

    fun command(value: JSONObject?): DraftCommand? = runCatching {
        if (value == null) return null
        DraftCommand(DraftTool.valueOf(value.getString("tool")), points(value.getJSONArray("points"), 256),
            value.optBoolean("closed"), value.optString("text"), value.getInt("color"),
            if (value.has("height")) value.getDouble("height") else null, value.optLong("handle"))
            .also { require(it.color in markupPalette && it.handle >= 0 && it.text.toByteArray().size <= 2048) }
    }.getOrNull()
}
