package com.opencadcloud.bench

import org.json.JSONArray
import org.json.JSONObject

internal data class SavedPen(val handle: Long, val ink: PenStroke, val removal: MarkupWrite?)

internal fun savedPens(
    json: String, visible: Set<Long>, previous: List<PenStroke>,
    ox: Double, oy: Double, scale: Double,
): List<SavedPen> {
    val rows = JSONArray(json)
    val candidates = (0 until rows.length()).map { rows.getJSONObject(it) }
        .filter { it.getLong("handle") in visible }
    require(candidates.size == visible.size && candidates.map { it.getLong("handle") }.toSet() == visible)
    val world = restorePen(JSONObject().put("strokes", JSONArray(candidates)))
    val counts = world.groupingBy { it }.eachCount()
    val history = previous.toSet()
    val records = candidates.mapIndexed { i, row ->
        val handle = row.getLong("handle")
        val stroke = world[i]
        val marked = row.getInt("marked") == 1
        val owned = marked || (counts[stroke] == 1 && stroke in history)
        val removal = if (!owned || handle <= 0) null else {
            // Preserve the reader's exact doubles for the native identity check.
            val note = buildString {
                append("1 0 1 ${stroke.points.size}")
                for (p in stroke.points) append(" ${p.x} ${p.y}")
                append(if (marked) "\nERASE_PEN" else "\nERASE_LEGACY_PEN")
            }
            MarkupWrite(doubleArrayOf(0.0, 0.0, 1.0, 1.0), note, stroke.color, handle)
        }
        val ink = stroke.copy(
            points = stroke.points.map { MeasurePoint((it.x - ox) / scale, (it.y - oy) / scale) },
            widths = stroke.widths?.map { it / scale },
        )
        SavedPen(handle, ink, removal)
    }
    return if (records.size < 128) records else IndexedPens(records)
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
            next.addAll(pieces)
        }
        if (saved is IndexedPens) saved.candidates(eraser, ::cutSaved)
        else saved.forEach(::cutSaved)
        return if (changed || removed.size != erased.size) PenEdits(next, removed) else this
    }

    fun state() = penState(strokes).put("erasedPenHandles", JSONArray(erased.toList()))

    fun writes(binding: DraftBinding, saved: List<SavedPen>): List<MarkupWrite> {
        val byHandle = saved.associateBy { it.handle }
        val deletions = erased.map { requireNotNull(byHandle[it]?.removal) }
        return deletions + if (strokes.isEmpty()) emptyList() else penWrites(binding, strokes)
    }

    companion object {
        fun restore(state: JSONObject?): PenEdits {
            val handles = state?.optJSONArray("erasedPenHandles") ?: JSONArray()
            return PenEdits(restorePen(state), (0 until handles.length()).map { handles.getLong(it) }.toSet())
        }
    }
}
