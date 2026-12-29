package com.opencadcloud.bench

import org.json.JSONArray
import org.json.JSONObject

internal object DraftSession {
    const val MAX_BYTES = 262144
    const val MAX_MARKUPS = 256
    // A batched stylus event can cross the 4096-point flush threshold.
    // The journal envelope still limits the complete draft to MAX_BYTES.
    const val MAX_STROKE_POINTS = 8192

    /** Never cross a URI, normalization frame or revision when recovering archived edits. */
    fun recover(
        binding: DraftBinding,
        current: String?,
        transaction: String?,
        archived: () -> String?,
    ): JSONObject? = restore(binding, current, transaction, active = true) ?: restore(binding, archived())

    fun pendingMarkups(state: JSONObject?): List<MarkupDraft> {
        if (state == null || !state.has("pending")) return emptyList()
        val items = state.getJSONArray("pending")
        require(items.length() <= MAX_MARKUPS)
        return (0 until items.length()).map { markup(items.getJSONObject(it)) }
    }

    // The list editor stores hexadecimal handles and a world-space rectangle.
    // Redrawing replaces that rectangle with two normalized model points.
    fun matchesCloudEdit(state: JSONObject, frame: String, handle: Long, note: String,
                         color: Int, rect: DoubleArray): Boolean = runCatching {
        val edit = state.getJSONObject("editing")
        if (handle <= 0 || edit.getString("handle").toLongOrNull(16) != handle ||
            state.getString("note").trim() != note || state.getInt("color") != color ||
            state.getBoolean("mtext") || rect.size != 4 || !rect.all(Double::isFinite)) return false
        val points = points(state.getJSONArray("points"), 2)
        val expected = when (points.size) {
            0 -> {
                val saved = edit.getJSONArray("rect")
                require(saved.length() == 4)
                DoubleArray(4) { saved.getDouble(it) }
            }
            2 -> {
                val (x, y, scale) = frame.drawingFrame() ?: return false
                val (a, b) = points
                doubleArrayOf(x + minOf(a.x, b.x) * scale, y + minOf(a.y, b.y) * scale,
                    kotlin.math.abs(a.x - b.x) * scale, kotlin.math.abs(a.y - b.y) * scale)
            }
            else -> return false
        }
        expected.contentEquals(rect)
    }.getOrDefault(false)

    fun wrap(binding: DraftBinding, state: JSONObject): String = JSONObject()
        .put("schema", 1).put("uri", binding.uri).put("revision", binding.revision)
        .put("frame", binding.frame).put("state", state).toString().also {
            require(it.toByteArray(Charsets.UTF_8).size <= MAX_BYTES)
        }

    fun afterCopy(binding: DraftBinding, raw: String, transaction: String, hash: String, job: String?): String? {
        val commit = JSONObject(transaction)
        if (job != null && (commit.optString("job") != job || commit.optString("frame") != binding.frame)) return null
        if (commit.getString("from") != binding.revision || commit.getString("to") != hash ||
            hash == binding.revision) return null
        if (!commit.has("clearCurrent") && commit.getJSONArray("submitted").length() == 0) return null
        if (restore(binding, raw) == null) return null
        val remaining = restore(binding.copy(revision = hash), raw, transaction) ?: return null
        return wrap(binding, remaining)
    }

    private val contentHash = Regex("[a-f0-9]{64}")

    fun restore(
        binding: DraftBinding, raw: String?, transaction: String? = null, active: Boolean = false,
    ): JSONObject? = runCatching {
        if (raw == null || raw.toByteArray(Charsets.UTF_8).size > MAX_BYTES) return null
        val value = JSONObject(raw)
        if (value.getInt("schema") != 1 || value.getString("uri") != binding.uri) return null
        val oldFrame = value.getString("frame")
        val state = value.getJSONObject("state")
        if (value.getString("revision") == binding.revision) {
            if (oldFrame == binding.frame) return state
            // Only the active slot of the same byte-identical DWG may follow
            // a changed view frame. Archived drafts require an exact frame.
            if (!active || !contentHash.matches(binding.revision)) return null
            rebase(state, oldFrame, binding.frame)
            wrap(binding, state) // Reject expansion beyond the journal budget.
            return state
        }
        val commit = JSONObject(transaction ?: return null)
        if (commit.getString("from") != value.getString("revision") ||
            commit.getString("to") != binding.revision) return null
        commit.optJSONObject("clearCurrent")?.let { snapshot ->
            val keys = snapshot.keys().asSequence().toList()
            val sameColor = !commit.has("markupColor") || state.opt("color") == commit.get("markupColor")
            if (sameColor && keys.all { state.opt(it)?.toString() == snapshot.opt(it)?.toString() })
                keys.forEach { state.remove(it) }
        }
        val submitted = commit.getJSONArray("submitted")
        val pending = if (state.has("pending")) state.getJSONArray("pending") else JSONArray()
        val remaining = (0 until pending.length()).map { markup(pending.getJSONObject(it)) }.toMutableList()
        val currentPoints = if (submitted.length() == 0) emptyList() else points(state.optJSONArray("points"), 2)
        val current = if (currentPoints.size == 2) MarkupDraft(currentPoints[0], currentPoints[1],
            state.optString("note").trim(), state.optInt("color", 1), state.optBoolean("mtext")) else null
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

    /** Preserve world geometry when the renderer changes its normalization frame. */
    private fun rebase(state: JSONObject, from: String, to: String) {
        val old = requireNotNull(from.drawingFrame())
        val next = requireNotNull(to.drawingFrame())
        fun rescale(length: Double): Double {
            val scaled = length * old[2] / next[2]
            require(scaled.isFinite() && (length == 0.0 || scaled != 0.0))
            return scaled
        }
        fun visit(value: JSONObject, stroke: Boolean = false) {
            val source = points(value.optJSONArray("sourcePoints"), 257)
            fun shift(p: MeasurePoint, index: Int): MeasurePoint {
                val world = p.worldPoint(old[0], old[1], old[2], source.getOrNull(index))
                return MeasurePoint((world.x - next[0]) / next[2], (world.y - next[1]) / next[2], p.z)
            }
            for (key in value.keys().asSequence().toList()) {
                val child = value.get(key)
                if ((key == "points" || key == "bounds") && child is JSONArray) {
                    value.put(key, points(points(child, if (stroke) MAX_STROKE_POINTS else 4096).mapIndexed { index, p -> shift(p, index) }))
                } else if (key == "dimensionPoint" && child is JSONArray) {
                    require(child.length() == 2)
                    val p = shift(MeasurePoint(child.getDouble(0), child.getDouble(1)), 2)
                    value.put(key, JSONArray().put(p.x).put(p.y))
                } else if (key == "widths" && child is JSONArray) {
                    for (i in 0 until child.length()) child.put(i, rescale(child.getDouble(i)))
                } else if (key == "height" && child is Number) {
                    val height = (value.opt("sourceHeight") as? Number)?.toDouble()
                    val scaled = worldCoordinate(child.toDouble(), 0.0, old[2], height) / next[2]
                    require(scaled.isFinite() && (child.toDouble() == 0.0 || scaled != 0.0))
                    value.put(key, scaled)
                } else if (child is JSONObject) visit(child)
                else if (child is JSONArray) for (i in 0 until child.length()) child.optJSONObject(i)?.let { visit(it, key == "strokes") }
            }
        }
        visit(state)
    }

    fun points(points: List<MeasurePoint>): JSONArray = JSONArray().also { array ->
        points.forEach { p -> array.put(JSONArray().put(p.x).put(p.y).also { a -> p.z?.let { a.put(it) } }) }
    }

    fun points(array: JSONArray?, maximum: Int = 4096): List<MeasurePoint> {
        if (array == null) return emptyList()
        require(array.length() <= maximum)
        return (0 until array.length()).map {
            val item = array.getJSONArray(it)
            require(item.length() in 2..3)
            MeasurePoint(item.getDouble(0), item.getDouble(1),
                if (item.length()==3) item.getDouble(2).also { require(it.isFinite()) } else null).also { p ->
                require(p.x.isFinite() && p.y.isFinite())
            }
        }
    }

    fun markup(value: MarkupDraft): JSONObject = JSONObject()
        .put("points", points(listOf(value.start, value.end))).put("note", value.note).put("color", value.color)
        .also { if (value.mtext) it.put("mtext", true) }

    fun markup(value: JSONObject): MarkupDraft {
        val p = points(value.getJSONArray("points"), 2)
        val note = value.getString("note")
        val color = value.getInt("color")
        require(p.size == 2 && note.toByteArray().size <= 2048 && color in markupPalette)
        return MarkupDraft(p[0], p[1], note, color, value.optBoolean("mtext"))
    }

    fun editState(draft: DraftCommand?, original: DraftEntry?): JSONObject =
        JSONObject().put("command", draft?.let(::command))
            .put("layerId", original?.layerId).put("layerRgb", original?.layerRgb)
            .put("original", original?.command?.let(::command))

    // Deletion needs the unmodified DWG geometry and color, never the preview.
    fun editSource(state: JSONObject?, draft: DraftCommand): DraftEntry? {
        if (draft.handle <= 0 || state == null) return null
        val original = command(state.optJSONObject("original")) ?: return null
        if (original.handle != draft.handle || original.tool != draft.tool || !original.valid()) return null
        val layer = state.optString("layerId").toULongOrNull()?.takeIf { it > 0uL } ?: return null
        return DraftEntry(draft.handle, original, layer.toString(),
            state.optInt("layerRgb", -1).takeIf { it in 0..0xffffff })
    }

    fun command(command: DraftCommand): JSONObject = JSONObject()
        .put("tool", command.tool.name).put("points", points(command.points))
        .put("text", command.text).put("color", command.color).put("closed", command.closed)
        .put("height", command.textHeight).put("handle", command.handle)
        .put("sourcePoints", command.sourcePoints.takeIf { it.isNotEmpty() }?.let { points(it) })
        .put("sourceHeight", command.sourceHeight)
        .put("dimensionPoint", command.dimensionPoint?.let { JSONArray().put(it.x).put(it.y) })

    fun command(value: JSONObject?): DraftCommand? = runCatching {
        if (value == null) return null
        DraftCommand(DraftTool.valueOf(value.getString("tool")), points(value.getJSONArray("points"), 256),
            value.optBoolean("closed"), value.optString("text"), value.getInt("color"),
            if (value.has("height")) value.getDouble("height") else null, if (value.has("handle")) value.get("handle").toString().toLong() else 0L,
            sourcePoints = points(value.optJSONArray("sourcePoints"), 257),
            sourceHeight = if (value.has("sourceHeight")) value.getDouble("sourceHeight") else null,
            dimensionPoint = value.optJSONArray("dimensionPoint")?.let {
                require(it.length() == 2)
                MeasurePoint(it.getDouble(0), it.getDouble(1))
            })
            .also { require(it.validColor() && it.handle >= 0 && it.text.toByteArray().size <= 2048) }
    }.getOrNull()
}
