package com.opencadcloud.bench

import org.json.JSONArray
import org.json.JSONObject

// DWG lineweights are hundredths of a millimetre. Keep old draft values
// readable even when they are no longer offered by the picker.
internal val penWidths = listOf(15, 30, 50, 60, 70, 90, 100, 120, 140, 158, 200, 211)

internal fun penWidthLabel(width: Int): String = when (width) {
    120 -> "1.2"
    140 -> "1.4"
    200 -> "2"
    else -> "${width / 100}.${(width % 100).toString().padStart(2, '0')}"
}

internal data class PenStroke(
    val color: Int,
    val points: List<MeasurePoint>,
    val width: Int = 30,
    // Full geometric widths in the same normalized space as the points.
    val widths: List<Double>? = null,
    // Cut fragments retain the erased source through subsequent cuts and undo.
    val cutFrom: Long = 0,
) {
    val penBounds by lazy(LazyThreadSafetyMode.NONE) { PenBounds(points) }

    init {
        require(cutFrom >= 0)
        require(width in penWidths)
        require(widths == null || (widths.size == points.size && widths.all { it.isFinite() && it > 0 }))
    }
}

// Iterative Douglas-Peucker in normalized drawing units. Keep the tolerance tied
// to the capture camera, independent of any subsequent zoom or pan.
internal fun simplifyPen(points: List<MeasurePoint>, tolerance: Double): List<MeasurePoint> =
    PenPath(points).simplify(tolerance).points

internal data class PenPath(val points: List<MeasurePoint>, val widths: List<Double>? = null)

// Both preview and commit use the same endpoints. Pressure changes affect width only.
internal fun straightPenPath(
    start: MeasurePoint, end: MeasurePoint, widths: List<Double>?, tolerance: Double,
    snappedEnd: Boolean = false,
): PenPath {
    val dx = end.x - start.x
    val dy = end.y - start.y
    val length = kotlin.math.hypot(dx, dy)
    if (length <= tolerance) return PenPath(listOf(start))
    // An exact DWG hit takes precedence over the free endpoint's angle increment.
    val target = if (snappedEnd) end else {
        val step = Math.toRadians(10.0)
        val angle = kotlin.math.round(kotlin.math.atan2(dy, dx) / step) * step
        MeasurePoint(start.x + length * kotlin.math.cos(angle), start.y + length * kotlin.math.sin(angle))
    }
    if (widths == null || widths.size < 2)
        return PenPath(listOf(start, target))
    val points = List(widths.size) { index ->
        if (index == 0) return@List start
        if (index == widths.lastIndex) return@List target
        val fraction = index.toDouble() / widths.lastIndex
        MeasurePoint(start.x + (target.x - start.x) * fraction, start.y + (target.y - start.y) * fraction)
    }
    return PenPath(points, widths).simplify(tolerance)
}

internal fun PenPath.simplify(tolerance: Double): PenPath {
    if (points.size < 3) return this
    val keep = BooleanArray(points.size)
    keep[0] = true
    keep[points.lastIndex] = true
    val stack = ArrayDeque<Pair<Int,Int>>()
    stack.add(0 to points.lastIndex)
    while (stack.isNotEmpty()) {
        val (first, last) = stack.removeLast()
        val a = points[first]
        val dx = points[last].x - a.x
        val dy = points[last].y - a.y
        val length2 = dx*dx + dy*dy
        var best = tolerance * tolerance
        var split = -1
        for (i in first+1 until last) {
            val x = points[i].x - a.x
            val y = points[i].y - a.y
            val t = if (length2 == 0.0) 0.0 else ((x*dx+y*dy)/length2).coerceIn(0.0,1.0)
            // A pressure peak on a straight stroke is still a required vertex.
            val deviation = if (widths == null) 0.0 else
                widths[i] - (widths[first] + t * (widths[last] - widths[first]))
            val distance2 = (x-t*dx)*(x-t*dx)+(y-t*dy)*(y-t*dy) + deviation * deviation
            if (distance2 > best) { best = distance2; split = i }
        }
        if (split >= 0) {
            keep[split] = true
            stack.add(first to split)
            stack.add(split to last)
        }
    }
    return PenPath(points.filterIndexed { i, _ -> keep[i] }, widths?.filterIndexed { i, _ -> keep[i] })
}

internal fun penWrites(source: DraftBinding, strokes: List<PenStroke>): List<MarkupWrite> {
    val (x,y,scale) = requireNotNull(source.frame.drawingFrame())
    require(strokes.isNotEmpty())
    return strokes.flatMap { stroke ->
        require(stroke.points.size >= 2)
        // Share only the seam vertex. Never connect two separate pen gestures.
        val limit = DraftTool.POLYLINE.limit
        (0 until stroke.points.lastIndex step limit-1).map { start ->
            val segment = stroke.points.subList(start, minOf(start+limit, stroke.points.size))
            val command = DraftCommand(DraftTool.POLYLINE, segment, color = stroke.color)
            val suffix = when {
                stroke.widths != null -> stroke.widths.subList(start, start + segment.size)
                    .joinToString(" ", prefix = "PENWIDTHS ") { normalized ->
                        val value = normalized * scale
                        require(value.isFinite() && value > 0)
                        value.toString()
                    }
                else -> "PEN ${stroke.width}"
            }
            MarkupWrite(doubleArrayOf(0.0,0.0,1.0,1.0), command.payload(x,y,scale) + suffix, stroke.color, cutFrom = stroke.cutFrom)
        }
    }
}

internal fun penState(strokes: List<PenStroke>) = JSONObject().put("strokes", JSONArray().also { items ->
    for (stroke in strokes) {
        val item = JSONObject().put("color", stroke.color).put("width", stroke.width)
            .put("points", DraftSession.points(stroke.points))
        stroke.widths?.let { item.put("widths", JSONArray(it)) }
        if (stroke.cutFrom != 0L) item.put("cutFrom", stroke.cutFrom.toString())
        items.put(item)
    }
})

internal fun restorePen(state: JSONObject?): List<PenStroke> {
    if (state == null || !state.has("strokes")) return emptyList()
    val items = state.getJSONArray("strokes")
    return (0 until items.length()).map { restorePenStroke(items.getJSONObject(it)) }
}

internal fun restorePenStroke(entry: JSONObject): PenStroke {
    val points = DraftSession.points(entry.getJSONArray("points"), DraftSession.MAX_STROKE_POINTS)
    val widths = if (entry.has("widths")) entry.getJSONArray("widths").let { values ->
        require(values.length() == points.size)
        List(points.size) { values.getDouble(it) }
    } else null
    return PenStroke(entry.getInt("color"), points, entry.getInt("width"), widths,
        if (entry.has("cutFrom")) entry.getString("cutFrom").toLong().also { require(it > 0) } else 0L).also { stroke ->
        require(stroke.color in markupPalette && stroke.points.size >= 2)
    }
}
