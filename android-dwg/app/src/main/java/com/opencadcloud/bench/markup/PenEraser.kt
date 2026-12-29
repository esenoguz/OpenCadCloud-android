package com.opencadcloud.bench

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.sqrt

// Geometry only. The caller supplies draft ink or verified pen records.
internal fun erasePenInk(
    strokes: List<PenStroke>,
    path: List<MeasurePoint>,
    radius: Double,
): List<PenStroke> {
    if (path.isEmpty() || radius <= 0.0) return strokes
    val eraser = PenEraser(path, radius)
    return strokes.flatMap { eraser.cut(it) ?: listOf(it) }
}

internal class PenEraser(path: List<MeasurePoint>, radius: Double) {
    private val sweeps = List(maxOf(1, path.lastIndex)) { i ->
        Sweep(path[i], path[minOf(i + 1, path.lastIndex)], radius)
    }
    private val left = path.minOf { it.x } - radius
    private val right = path.maxOf { it.x } + radius
    private val bottom = path.minOf { it.y } - radius
    private val top = path.maxOf { it.y } + radius

    fun intersects(box: PenBounds): Boolean =
        box.right >= left && box.left <= right && box.top >= bottom && box.bottom <= top

    // A miss needs neither a scan of the vertices nor a replacement list.
    fun cut(stroke: PenStroke): List<PenStroke>? {
        if (stroke.points.size < 2) return null
        if (!intersects(stroke.penBounds)) return null
        return stroke.cut(sweeps)
    }
}

internal class PenBounds(points: List<MeasurePoint>) {
    val left = points.minOf { it.x }
    val right = points.maxOf { it.x }
    val bottom = points.minOf { it.y }
    val top = points.maxOf { it.y }
}

private data class Cut(val start: Double, val end: Double)

// The moving eraser covers a rectangle with a circular cap at each end.
// Intersect all three parts with the ink segment, including between input samples.
private class Sweep(val a: MeasurePoint, val b: MeasurePoint, val radius: Double) {
    private val left = minOf(a.x, b.x) - radius
    private val right = maxOf(a.x, b.x) + radius
    private val bottom = minOf(a.y, b.y) - radius
    private val top = maxOf(a.y, b.y) + radius
    private val length = hypot(b.x - a.x, b.y - a.y)
    private val ux = if (length == 0.0) 0.0 else (b.x - a.x) / length
    private val uy = if (length == 0.0) 0.0 else (b.y - a.y) / length

    fun intersect(p: MeasurePoint, q: MeasurePoint, cuts: MutableList<Cut>) {
        if (maxOf(p.x, q.x) < left || minOf(p.x, q.x) > right ||
            maxOf(p.y, q.y) < bottom || minOf(p.y, q.y) > top) return
        val dx = q.x - p.x
        val dy = q.y - p.y
        val size = hypot(dx, dy)
        if (size == 0.0) return

        fun add(start: Double, end: Double) {
            val lo = maxOf(0.0, start)
            val hi = minOf(1.0, end)
            if (lo < hi) cuts.add(Cut(lo, hi))
        }

        fun cap(center: MeasurePoint) {
            val x = center.x - p.x
            val y = center.y - p.y
            val distance = abs(x * dy - y * dx) / size
            if (distance >= radius) return
            val along = (x * dx + y * dy) / size
            val half = sqrt((radius - distance) * (radius + distance))
            add((along - half) / size, (along + half) / size)
        }

        cap(a)
        if (length == 0.0) return
        cap(b)

        // Clip in coordinates parallel and perpendicular to the sweep.
        var first = 0.0
        var last = 1.0
        fun clip(origin: Double, delta: Double, low: Double, high: Double): Boolean {
            if (delta == 0.0) return origin in low..high
            val t0 = (low - origin) / delta
            val t1 = (high - origin) / delta
            first = maxOf(first, minOf(t0, t1))
            last = minOf(last, maxOf(t0, t1))
            return first < last
        }
        val x = p.x - a.x
        val y = p.y - a.y
        if (clip(x * ux + y * uy, dx * ux + dy * uy, 0.0, length) &&
            clip(y * ux - x * uy, dy * ux - dx * uy, -radius, radius)) {
            add(first, last)
        }
    }
}

// Position i + t denotes fraction t of segment i. Emit the complement of the
// union of cuts, preserving intermediate vertices even around sharp corners.
private fun PenStroke.cut(sweeps: List<Sweep>): List<PenStroke>? {
    val pieces = mutableListOf<PenStroke>()
    val cuts = mutableListOf<Cut>()
    var cursor = 0.0
    for (i in 0 until points.lastIndex) {
        cuts.clear()
        for (sweep in sweeps) sweep.intersect(points[i], points[i + 1], cuts)
        if (cuts.isEmpty()) continue
        cuts.sortBy { it.start }
        for (cut in cuts) {
            if (cursor < i + cut.start) piece(cursor, i + cut.start)?.let(pieces::add)
            cursor = maxOf(cursor, i + cut.end)
        }
    }
    if (cursor == 0.0) return null
    if (cursor < points.lastIndex) piece(cursor, points.lastIndex.toDouble())?.let(pieces::add)
    return pieces
}

private fun PenStroke.piece(start: Double, end: Double): PenStroke? {
    val vertices = mutableListOf<MeasurePoint>()
    val pressure = widths?.let { mutableListOf<Double>() }
    fun append(position: Double) {
        val i = position.toInt()
        val t = position - i
        val a = points[i]
        fun blend(u: Double, v: Double) = u * (1.0 - t) + v * t
        val point = if (t == 0.0) a else {
            val b = points[i + 1]
            MeasurePoint(blend(a.x, b.x), blend(a.y, b.y))
        }
        if (vertices.lastOrNull() == point) return
        vertices.add(point)
        if (widths != null) pressure?.add(
            if (t == 0.0) widths[i] else blend(widths[i], widths[i + 1])
        )
    }
    append(start)
    for (i in start.toInt() + 1 until kotlin.math.ceil(end).toInt()) append(i.toDouble())
    append(end)
    if (vertices.size < 2) return null
    return copy(points = vertices, widths = pressure)
}
