package com.opencadcloud.bench

import kotlin.math.*

internal enum class DraftTool(val label: String, val hint: String, val limit: Int) {
    LINE("Line", "Çizginin iki ucunu seçin", 2),
    POLYLINE("Polyline", "Noktaları seçin; taşımak için noktayı sürükleyin", 256),
    CIRCLE("Circle", "Merkezi ve çember üzerindeki bir noktayı seçin", 2),
    LINEAR("Linear dimension", "Ölçülecek iki noktayı seçin", 2),
    ALIGNED("Aligned dimension", "Ölçülecek iki noktayı seçin", 2),
    DIAMETER("Diameter", "Çemberin karşılıklı iki çap ucunu seçin", 2),
    MTEXT("MText", "Yazı alanının iki köşesini seçin", 2);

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
        // Keep wire opcodes stable for saved commands and the native writer.
        val available = listOf(LINE, LINEAR, ALIGNED, MTEXT)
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
) {
    fun height(): Double =
        textHeight
            ?: if (tool == DraftTool.MTEXT) abs(points[1].y - points[0].y) / 4
            else hypot(points[1].x - points[0].x, points[1].y - points[0].y) / 25

    fun valid(): Boolean =
        (textHeight == null || (textHeight.isFinite() && textHeight > 0)) &&
            points.size >= (if (tool == DraftTool.POLYLINE) if (closed) 3 else 2 else tool.limit) &&
            points.size <= tool.limit &&
            points.all { it.x.isFinite() && it.y.isFinite() } &&
            points.zipWithNext().all { (a, b) -> hypot(a.x - b.x, a.y - b.y) > 1e-12 } &&
            (tool != DraftTool.MTEXT ||
                (text.isNotBlank() &&
                    text.toByteArray().size <= 2048 &&
                    abs(points[0].x - points[1].x) > 1e-12 &&
                    abs(points[0].y - points[1].y) > 1e-12))

    val dimension: Boolean
        get() = tool == DraftTool.LINEAR || tool == DraftTool.ALIGNED

    fun dimensionLocation(): MeasurePoint {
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
            return if (abs(b.x - a.x) >= abs(b.y - a.y))
                MeasurePoint(a.x, c.y) to MeasurePoint(b.x, c.y)
            else MeasurePoint(c.x, a.y) to MeasurePoint(c.x, b.y)
        val dx = b.x - a.x
        val dy = b.y - a.y
        val length = hypot(dx, dy).coerceAtLeast(1e-12)
        val offset = (c.x - a.x) * (-dy / length) + (c.y - a.y) * (dx / length)
        return MeasurePoint(a.x - dy / length * offset, a.y + dx / length * offset) to
            MeasurePoint(b.x - dy / length * offset, b.y + dx / length * offset)
    }

    fun payload(originX: Double, originY: Double, scale: Double): String {
        require(
            valid() &&
                handle >= 0 &&
                (!delete || handle > 0) &&
                color in markupPalette &&
                scale.isFinite() &&
                scale > 0 &&
                originX.isFinite() &&
                originY.isFinite() &&
                !text.contains('\u0000')
        )
        val wirePoints = if (dimension) points + dimensionLocation() else points
        return buildString {
            append("${tool.ordinal} ${if(closed)1 else 0} ${height()*scale} ${wirePoints.size}")
            wirePoints.forEach { append(" ${originX+it.x*scale} ${originY+it.y*scale}") }
            append('\n')
            append(text)
        }
    }
}

/** Coordinates are normalized to the currently opened scene, while identity stays in the DWG. */
internal data class DraftEntry(val handle: Long, val command: DraftCommand) {
    val label: String
        get() = "${command.tool.label} · ${handle.toString(16).uppercase()}"
}
