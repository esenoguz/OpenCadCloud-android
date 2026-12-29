package com.opencadcloud.bench

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect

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
    fun free(x: Float, y: Float): Offset? {
        if (x !in margin..maxX || y !in margin..maxY) return null
        if (avoid != null && Rect(x, y, x + diameter, y + diameter).overlaps(avoid)) return null
        return Offset(x,y)
    }
    val above = target.y - diameter - clearance
    val centered = (target.x - diameter / 2).coerceIn(margin, maxX)
    free(centered, above)?.let { return it }
    val sideY = (target.y - diameter / 2).coerceIn(margin, maxY)
    val left = target.x - diameter - clearance
    val right = target.x + clearance
    val sides = if (target.x < width / 2) listOf(right,left) else listOf(left,right)
    for (x in sides) free(x,sideY)?.let { return it }
    // Shift away from a floating panel, without ever switching to a lower row.
    for (x in listOf(margin,maxX)) {
        free(x,above)?.let { return it }
        if (x <= left || x >= right) free(x,sideY)?.let { return it }
    }
    return null
}
