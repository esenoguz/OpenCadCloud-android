package com.opencadcloud.bench

import org.json.JSONArray
import org.json.JSONObject

internal data class SavedPen(val handle: Long, val ink: PenStroke, val removal: MarkupWrite?)

internal data class PenCatalog(val strokes: List<SavedPen>, val hiddenTargets: Set<String> = emptySet())

internal fun savedPens(
    json: String, visible: Set<Long>,
    ox: Double, oy: Double, scale: Double, hiddenLayers: Set<String> = emptySet(),
): List<SavedPen> {
    return penCatalog(json, visible, ox, oy, scale, hiddenLayers, emptySet()).strokes
}

internal fun penCatalog(
    json: String, visible: Set<Long>,
    ox: Double, oy: Double, scale: Double, hiddenLayers: Set<String>, erased: Set<Long>,
): PenCatalog {
    val rows = JSONArray(json)
    // Hidden source handles can be absent from the prepared scene. Inspect the
    // revision-bound DWG catalog before exposing any recovered replacement ink.
    if (erased.isNotEmpty() && hiddenLayers.isNotEmpty()) {
        val required = mutableSetOf<String>()
        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)
            if (row.getLong("handle") !in erased) continue
            val id = row.optString("layerHandle").toULongOrNull()?.toString()
            if (id != null && id in hiddenLayers) required.add(id)
        }
        if (required.isNotEmpty()) return PenCatalog(emptyList(), required)
    }
    val candidates = (0 until rows.length()).map { rows.getJSONObject(it) }
        .filter { it.getLong("handle") in visible }
    require(candidates.size == visible.size && candidates.map { it.getLong("handle") }.toSet() == visible)
    // GPU layer toggles do not rebuild the scene handle list.
    val records = candidates.mapNotNull { row ->
        if (hiddenLayers.isNotEmpty()) {
            val layer = row.optString("layerHandle").toULongOrNull()
            if (layer == null || layer == 0uL || layer.toString() in hiddenLayers) return@mapNotNull null
        }
        val handle = row.getLong("handle")
        val stroke = restorePenStroke(row)
        val removal = if (row.getInt("marked") != 1 || handle <= 0) null else {
            // Preserve the reader's exact doubles for the native identity check.
            val note = buildString {
                append("1 0 1 ${stroke.points.size}")
                for (p in stroke.points) append(" ${p.x} ${p.y}")
                append("\nERASE_PEN")
            }
            MarkupWrite(doubleArrayOf(0.0, 0.0, 1.0, 1.0), note, stroke.color, handle)
        }
        val ink = stroke.copy(
            points = stroke.points.map { MeasurePoint((it.x - ox) / scale, (it.y - oy) / scale) },
            widths = stroke.widths?.map { it / scale },
        )
        SavedPen(handle, ink, removal)
    }
    if (erased.isNotEmpty()) {
        val editable = records.mapNotNull { it.removal?.erasePenHandle }.toSet()
        require(editable.containsAll(erased))
    }
    return PenCatalog(if (records.size < 128) records else IndexedPens(records))
}

// Build consecutive bounds once during catalog loading. Keeping document order preserves the
// draw order of cut pieces, including when strokes overlap and have varying pressure.
internal class IndexedPens(private val records: List<SavedPen>) : AbstractList<SavedPen>() {
    override val size get() = records.size
    override fun get(index: Int) = records[index]

    private val pageSize = 64
    private val pages = List((size + pageSize - 1) / pageSize) { page ->
        val start = page * pageSize
        val end = minOf(start + pageSize, size)
        val boxes = records.subList(start, end).mapNotNull {
            if (it.removal == null || it.ink.points.size < 2) null else it.ink.penBounds
        }
        if (boxes.isEmpty()) null else PenBounds(
            listOf(
                MeasurePoint(boxes.minOf { it.left }, boxes.minOf { it.bottom }),
                MeasurePoint(boxes.maxOf { it.right }, boxes.maxOf { it.top }),
            )
        )
    }

    fun candidates(eraser: PenEraser, visit: (SavedPen) -> Unit) {
        for (page in pages.indices) {
            if (!eraser.intersects(pages[page] ?: continue)) continue
            val start = page * pageSize
            for (i in start until minOf(start + pageSize, size)) visit(records[i])
        }
    }
}

// Consecutive pen gestures need only a count. Keep full snapshots for
// eraser gestures because a cut can replace one stroke with many pieces.
internal class PenHistory private constructor(
    val current: PenEdits,
    private val added: Int,
    private val previous: List<Checkpoint>,
) {
    private data class Checkpoint(val edits: PenEdits, val added: Int)

    val canUndo get() = added > 0 || previous.isNotEmpty()

    fun append(stroke: PenStroke): PenHistory {
        require(stroke.cutFrom == 0L)
        return PenHistory(current.copy(strokes = current.strokes + stroke), added + 1, previous)
    }

    fun change(next: PenEdits): PenHistory =
        if (next == current) this else PenHistory(next, 0, previous.takeLast(31) + Checkpoint(current, added))

    fun undo(): PenHistory {
        if (added > 0) return PenHistory(current.copy(strokes = current.strokes.dropLast(1)), added - 1, previous)
        val step = previous.lastOrNull() ?: return this
        return PenHistory(step.edits, step.added, previous.dropLast(1))
    }

    // Persist the latest eraser boundary and the runs on each side of it.
    fun state(): JSONObject = current.state().also { state ->
        if (added > 0) state.put("penAdds", added)
        if (current.dirty) previous.lastOrNull()?.let { step ->
            state.put("penUndo", step.edits.state().put("penAdds", step.added))
        }
    }

    companion object {
        private fun additions(state: JSONObject?, edits: PenEdits): Int {
            val count = state?.opt("penAdds")?.toString()?.toIntOrNull() ?: return 0
            val strokes = edits.strokes
            if (count !in 1..strokes.size) return 0
            return if ((strokes.size - count until strokes.size).all { strokes[it].cutFrom == 0L }) count else 0
        }

        fun restore(state: JSONObject?): PenHistory {
            val current = PenEdits.restore(state)
            val added = additions(state, current)
            val prior = state?.optJSONObject("penUndo")?.takeIf {
                current.dirty && it.has("strokes") && it.has("erasedPenHandles")
            }?.let { saved ->
                runCatching {
                    val edits = PenEdits.restore(saved)
                    Checkpoint(edits, additions(saved, edits))
                }.getOrNull()
            }
            // An undo must never introduce a new deletion target.
            return PenHistory(current, added, listOfNotNull(prior?.takeIf {
                current.erased.containsAll(it.edits.erased) &&
                    it.edits != current.copy(strokes = current.strokes.dropLast(added))
            }))
        }
    }
}

internal data class PenEdits(
    val strokes: List<PenStroke> = emptyList(),
    val erased: Set<Long> = emptySet(),
) {
    val dirty get() = strokes.isNotEmpty() || erased.isNotEmpty()

    fun erase(saved: List<SavedPen>, path: List<MeasurePoint>, radius: Double): PenEdits {
        if (path.isEmpty() || radius <= 0.0) return this
        val eraser = PenEraser(path, radius)
        val next = ArrayList<PenStroke>(strokes.size)
        var changed = false
        for (stroke in strokes) {
            val pieces = eraser.cut(stroke)
            if (pieces == null) next.add(stroke) else {
                changed = true
                next.addAll(pieces)
            }
        }
        val removed = erased.toMutableSet()
        fun cutSaved(record: SavedPen) {
            if (record.removal == null || record.handle in removed) return
            val pieces = eraser.cut(record.ink) ?: return
            removed.add(record.handle)
            pieces.mapTo(next) { it.copy(cutFrom = record.handle) }
        }
        if (saved is IndexedPens) saved.candidates(eraser, ::cutSaved)
        else saved.forEach(::cutSaved)
        return if (changed || removed.size != erased.size) PenEdits(next, removed) else this
    }

    fun state() = penState(strokes).put("erasedPenHandles", JSONArray(erased.toList()))

    fun fitsBatch(binding: DraftBinding, editable: Map<Long, MarkupWrite>): Boolean {
        var count = erased.size
        if (count + strokes.size > DraftSession.MAX_MARKUPS) return false
        // A cut deletes the source and writes each piece. Long strokes share one seam point.
        val step = DraftTool.POLYLINE.limit - 1
        var vertices = 0
        for (stroke in strokes) {
            if (stroke.points.size !in 2..DraftSession.MAX_STROKE_POINTS) return false
            val seams = (stroke.points.size - 2) / step
            count += 1 + seams
            if (count > DraftSession.MAX_MARKUPS) return false
            vertices += stroke.points.size + seams
        }
        // Bound ASCII doubles (XY and pressure) plus headers. Serialize only near the byte limit.
        var upper = count * 128L + vertices * 80L
        for (handle in erased) upper += editable[handle]?.note?.length ?: return false
        if (upper <= MARKUP_PAYLOAD_LIMIT) return true
        return runCatching { indexedPens(writes(binding, editable)) != null }.getOrDefault(false)
    }

    fun writes(binding: DraftBinding, saved: List<SavedPen>): List<MarkupWrite> {
        val editable = buildMap {
            if (erased.isNotEmpty()) for (record in saved) {
                if (record.handle in erased) record.removal?.let { put(record.handle, it) }
            }
        }
        return writes(binding, editable)
    }

    private fun writes(binding: DraftBinding, editable: Map<Long, MarkupWrite>): List<MarkupWrite> {
        val deletions = erased.map { editable.getValue(it) }
        return deletions + if (strokes.isEmpty()) emptyList() else penWrites(binding, strokes)
    }

    companion object {
        fun restore(state: JSONObject?): PenEdits {
            val handles = if (state?.has("erasedPenHandles") == true) state.getJSONArray("erasedPenHandles") else JSONArray()
            require(handles.length() == 0 || state?.has("strokes") == true)
            val erased = mutableSetOf<Long>()
            for (i in 0 until handles.length()) {
                // JSON getLong also accepts rounded doubles. A deletion needs the exact handle.
                val id = handles.get(i).toString().toLong()
                require(id > 0 && erased.add(id))
            }
            val strokes = restorePen(state)
            require(strokes.all { it.cutFrom == 0L || it.cutFrom in erased })
            return PenEdits(strokes, erased)
        }
    }
}
