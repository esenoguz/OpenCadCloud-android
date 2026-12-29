package com.opencadcloud.bench

import androidx.compose.ui.geometry.Offset
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.sqrt

// Keep distant markers visible and cap close-ups at the original size.
internal fun drawingPinScale(zoom: Float): Float =
    sqrt((zoom / 2.5f).coerceIn(.09f, 1f))

internal data class PlacedDrawingPin(val pin: DrawingPin, val center: Offset, val tip: Offset)

/**
 * A cell is at least one marker spacing wide, so only its eight neighbours can also
 * contain a conflict. Two border cells cover the screen margin and the neighbour lookup.
 */
private class PinGrid(
    t: DrawingTransform,
    spacing: Float,
    private val placed: List<PlacedDrawingPin>,
    capacity: Int,
) {
    private val cellSize = maxOf(spacing.toDouble(), maxOf(t.width, t.height) / 256.0)
    private val columns = ceil(t.width / cellSize).toInt() + 5
    private val heads = IntArray(columns * (ceil(t.height / cellSize).toInt() + 5))
    private val next = IntArray(capacity)
    private val radiusSquared = spacing * spacing

    private fun cell(center: Offset): Int =
        (floor(center.y / cellSize).toInt() + 2) * columns + floor(center.x / cellSize).toInt() + 2

    fun insert(index: Int, fullRow: Boolean = false) {
        val cell = cell(placed[index].center)
        if (fullRow) {
            // Overflow pins must still draw and receive taps in order. Identical fallback
            // centres only need to participate once in subsequent distance checks.
            var head = heads[cell]
            while (head != 0) {
                if (placed[head - 1].center == placed[index].center) return
                head = next[head - 1]
            }
        }
        // One-based indices leave zero as the end of a chain.
        next[index] = heads[cell]
        heads[cell] = index + 1
    }

    fun conflicts(center: Offset): Boolean {
        val cell = cell(center)
        for (row in -1..1) {
            val mid = cell + row * columns
            for (column in -1..1) {
                var head = heads[mid + column]
                while (head != 0) {
                    val i = head - 1
                    if ((placed[i].center - center).getDistanceSquared() < radiusSquared) return true
                    head = next[i]
                }
            }
        }
        return false
    }
}

/** Keep the original horizontal search order and final fallback when a row is full. */
internal fun layoutDrawingPins(
    pins: List<DrawingPin>,
    active: String?,
    t: DrawingTransform,
    density: Float,
): List<PlacedDrawingPin> {
    val result = ArrayList<PlacedDrawingPin>()
    val unit = density * drawingPinScale(t.zoom)
    val spacing = 26f * unit
    val radiusSquared = spacing * spacing
    val maxSteps = (t.width / spacing * 2).toInt()
    var grid: PinGrid? = null
    for (pin in pins) {
        if (pin.key == active) continue
        val p = t.screen(pin.point)
        val x = p.x.toFloat()
        val y = p.y.toFloat() - 18f * unit
        if (x !in -spacing..t.width + spacing || y !in -spacing..t.height + spacing) continue
        // For a handful of visible pins a linear scan costs less than building a grid.
        if (result.size == 16) {
            grid = PinGrid(t, spacing, result, pins.size)
            for (i in result.indices) grid.insert(i)
        }
        var center = Offset(x, y)
        var fullRow = true
        for (step in 0..maxSteps) {
            if (step != 0) {
                val delta = ((step + 1) / 2) * spacing * (if (step % 2 == 1) 1 else -1)
                if (x + delta !in 0f..t.width.toFloat()) continue
                center = Offset(x + delta, y)
            }
            val conflict = grid?.conflicts(center)
                ?: result.any { (it.center - center).getDistanceSquared() < radiusSquared }
            if (!conflict) {
                fullRow = false
                break
            }
        }
        result.add(PlacedDrawingPin(pin, center, Offset(x, p.y.toFloat())))
        grid?.insert(result.lastIndex, fullRow)
    }
    return result
}
