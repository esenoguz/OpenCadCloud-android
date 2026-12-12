package com.opencadcloud.bench

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import kotlin.math.hypot

/** Returns no lens when the viewport cannot contain it without covering the target. */
internal fun placeLens(
    width: Float,
    height: Float,
    diameter: Float,
    target: Offset,
    margin: Float,
    clearance: Float,
    avoid: Rect? = null,
): Offset? {
    val maxX = width - margin - diameter
    val maxY = height - margin - diameter
    if (maxX < margin || maxY < margin) return null
    fun bounded(x: Float, y: Float) = Offset(x.coerceIn(margin, maxX), y.coerceIn(margin, maxY))
    val candidates =
        listOf(
            bounded(target.x - diameter / 2, target.y - diameter - clearance),
            bounded(target.x - diameter / 2, target.y + clearance),
            bounded(target.x - diameter - clearance, target.y - diameter / 2),
            bounded(target.x + clearance, target.y - diameter / 2),
            Offset(margin, margin),
            Offset(maxX, margin),
            Offset(margin, maxY),
            Offset(maxX, maxY),
        )
    return candidates.firstOrNull {
        hypot(target.x - it.x - diameter / 2, target.y - it.y - diameter / 2) >=
            diameter / 2 + clearance &&
            (avoid == null || !Rect(it.x, it.y, it.x + diameter, it.y + diameter).overlaps(avoid))
    }
}
