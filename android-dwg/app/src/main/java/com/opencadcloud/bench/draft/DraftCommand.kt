package com.opencadcloud.bench

import kotlin.math.*

internal const val BY_LAYER = 256

internal enum class DraftTool(val label: String, val hint: String, val limit: Int) {
    LINE("Line", "Çizginin iki ucunu seçin", 2),
    POLYLINE("Polyline", "Noktaları seçin; taşımak için noktayı sürükleyin", 256),
    CIRCLE("Circle", "Merkezi ve çember üzerindeki bir noktayı seçin", 2),
    LINEAR("Linear dimension", "Ölçülecek iki noktayı seçin", 2),
    ALIGNED("Aligned dimension", "Ölçülecek iki noktayı seçin", 2),
    DIAMETER("Diameter", "Çemberin karşılıklı iki çap ucunu seçin", 2),
    MTEXT("MText", "Yazı alanının iki köşesini seçin", 2);

    val displayName: String
        get() = when (this) {
            LINEAR -> ui("Linear")
            ALIGNED -> ui("Aligned")
            else -> ui(label)
        }

    val icon: String
        get() =
            when (this) {
                LINE -> "line"
                POLYLINE -> "polyline"
                LINEAR -> "linearDimension"
                ALIGNED -> "alignedDimension"
                MTEXT -> "mtext"
                else -> "measure"
            }

    companion object {
        val editTools = listOf(LINE, MTEXT)
    }
}

// Reuse a DWG value only when it projects to the exact same scene coordinate.
// A tolerance here could silently discard a small intentional drag.
internal fun worldCoordinate(value: Double, origin: Double, scale: Double, source: Double?): Double =
    if (source != null && (source - origin) / scale == value) source else origin + value * scale

internal fun MeasurePoint.worldPoint(ox: Double, oy: Double, scale: Double, source: MeasurePoint?) =
    MeasurePoint(worldCoordinate(x, ox, scale, source?.x), worldCoordinate(y, oy, scale, source?.y), z)

/** Keep the editor's edge check in the same world units as foreign_path::parse. */
internal data class PathFrame(val x: Double, val y: Double, val scale: Double) {
    fun edge(a: MeasurePoint, b: MeasurePoint, originalA: MeasurePoint?, originalB: MeasurePoint?): Boolean {
        val start = a.worldPoint(x, y, scale, originalA)
        val end = b.worldPoint(x, y, scale, originalB)
        return hypot(end.x - start.x, end.y - start.y) >= 1e-8
    }
}

internal data class DraftCommand(
    val tool: DraftTool,
    val points: List<MeasurePoint>,
    val closed: Boolean = false,
    val text: String = "",
    val color: Int = 7,
    val textHeight: Double? = null,
    val handle: Long = 0,
    val delete: Boolean = false,
    val dimensionPoint: MeasurePoint? = null,
    val sourcePoints: List<MeasurePoint> = emptyList(),
    val sourceHeight: Double? = null,
) {
    fun validColor() = color in markupPalette || (color == BY_LAYER && handle > 0 &&
        (tool == DraftTool.LINE || tool == DraftTool.POLYLINE))

    fun height(): Double =
        textHeight
            ?: if (tool == DraftTool.MTEXT) abs(points[1].y - points[0].y) / 4
            else hypot(points[1].x - points[0].x, points[1].y - points[0].y) / 25

    fun valid(): Boolean =
        (textHeight == null || (textHeight.isFinite() && textHeight > 0)) &&
            (dimensionPoint == null || (dimension && dimensionPoint.x.isFinite() && dimensionPoint.y.isFinite())) &&
            points.size >= (if (tool == DraftTool.POLYLINE) if (closed) 3 else 2 else tool.limit) &&
            points.size <= tool.limit &&
            points.all { it.x.isFinite() && it.y.isFinite() } &&
            points.zipWithNext().all { (a, b) -> hypot(a.x - b.x, a.y - b.y) > 1e-12 } &&
            (tool != DraftTool.LINEAR || dimensionPoint == null ||
                (if (horizontal(dimensionPoint)) points[0].x != points[1].x else points[0].y != points[1].y)) &&
            (tool != DraftTool.POLYLINE || !closed ||
                hypot(points.first().x - points.last().x, points.first().y - points.last().y) > 1e-12) &&
            (tool != DraftTool.MTEXT ||
                (text.isNotBlank() &&
                    text.toByteArray().size <= 2048 &&
                    abs(points[0].x - points[1].x) > 1e-12 &&
                    abs(points[0].y - points[1].y) > 1e-12))

    val dimension: Boolean
        get() = tool == DraftTool.LINEAR || tool == DraftTool.ALIGNED

    private fun horizontal(c: MeasurePoint) =
        abs(c.x - (points[0].x + points[1].x) / 2) <= abs(c.y - (points[0].y + points[1].y) / 2)

    fun editedDimensionPoint(next: List<MeasurePoint>): MeasurePoint? {
        val c = dimensionPoint ?: return null
        if (tool != DraftTool.LINEAR || next.size != 2 || points == next) return c
        // The writer infers the axis from the line point relative to the new midpoint.
        val (a, b) = next
        if (horizontal(c)) return c.copy(x = (a.x + b.x) / 2)
        val midX = (a.x + b.x) / 2
        // At the midpoint the writer breaks ties horizontally. Keep the old offset here.
        val x = if (c.x == midX) midX + (c.x - (points[0].x + points[1].x) / 2) else c.x
        return c.copy(x = x, y = (a.y + b.y) / 2)
    }

    fun dimensionLocation(): MeasurePoint {
        // Only a new dimension needs an automatically positioned line.
        dimensionPoint?.let { return it }
        val a = points[0]
        val b = points[1]
        val dx = b.x - a.x
        val dy = b.y - a.y
        val mid = MeasurePoint((a.x + b.x) / 2, (a.y + b.y) / 2)
        val offset = height() * 3
        return if (tool == DraftTool.LINEAR) {
            if (abs(dx) >= abs(dy)) MeasurePoint(mid.x, max(a.y, b.y) + offset)
            else MeasurePoint(max(a.x, b.x) + offset, mid.y)
        } else {
            val length = hypot(dx, dy).coerceAtLeast(1e-12)
            MeasurePoint(mid.x - dy / length * offset, mid.y + dx / length * offset)
        }
    }

    fun dimensionEnds(): Pair<MeasurePoint, MeasurePoint> {
        val a = points[0]
        val b = points[1]
        val c = dimensionLocation()
        if (tool == DraftTool.LINEAR)
            return if (horizontal(c))
                MeasurePoint(a.x, c.y) to MeasurePoint(b.x, c.y)
            else MeasurePoint(c.x, a.y) to MeasurePoint(c.x, b.y)
        val dx = b.x - a.x
        val dy = b.y - a.y
        val length = hypot(dx, dy).coerceAtLeast(1e-12)
        val offset = (c.x - a.x) * (-dy / length) + (c.y - a.y) * (dx / length)
        return MeasurePoint(a.x - dy / length * offset, a.y + dx / length * offset) to
            MeasurePoint(b.x - dy / length * offset, b.y + dx / length * offset)
    }

    fun validEdges(frame: PathFrame): Boolean {
        if (tool != DraftTool.POLYLINE) return true
        fun edge(i: Int, j: Int) =
            frame.edge(points[i], points[j], sourcePoints.getOrNull(i), sourcePoints.getOrNull(j))
        return points.size >= 2 && (1 until points.size).all { edge(it - 1, it) } &&
            (!closed || edge(points.lastIndex, 0))
    }

    fun payload(originX: Double, originY: Double, scale: Double): String {
        require(
            valid() &&
                handle >= 0 &&
                (!delete || handle > 0) &&
                validColor() &&
                scale.isFinite() &&
                scale > 0 &&
                originX.isFinite() &&
                originY.isFinite() &&
                validEdges(PathFrame(originX, originY, scale)) &&
                !text.contains('\u0000')
        )
        val wirePoints = if (dimension) points + dimensionLocation() else points
        val worldHeight = worldCoordinate(height(), 0.0, scale, sourceHeight)
        return buildString {
            append("${tool.ordinal} ${if(closed)1 else 0} ${worldHeight} ${wirePoints.size}")
            wirePoints.forEachIndexed { index, point ->
                val world = point.worldPoint(originX, originY, scale, sourcePoints.getOrNull(index))
                append(" ${world.x} ${world.y}")
            }
            append('\n')
            append(text)
        }
    }
}

/** Coordinates are normalized to the currently opened scene, while identity stays in the DWG. */
internal data class DraftEntry(val handle: Long, val command: DraftCommand, val layerId: String? = null, val layerRgb: Int? = null) {
    val label: String
        get() {
            val name = command.tool.displayName
            return "$name · ${handle.toString(16).uppercase()}"
        }
}
