package com.opencadcloud.bench

import kotlin.math.*

/** Model-anchored grid with bounded screen density at every zoom level. */
internal data class DrawingDotGrid(val step: Float, val x: Float, val y: Float) {
    companion object {
        fun from(t: DrawingTransform, minimum: Float): DrawingDotGrid {
            val pixelsPerUnit = min(t.width, t.height) * t.zoom.toDouble() / 2
            if (!pixelsPerUnit.isFinite() || pixelsPerUnit <= 0 || minimum <= 0)
                return DrawingDotGrid(minimum.coerceAtLeast(1f), 0f, 0f)
            val units = 2.0.pow(ceil(log2(minimum / pixelsPerUnit)))
            val step = pixelsPerUnit * units
            val origin = t.screen(MeasurePoint(0.0, 0.0))
            fun phase(value: Double): Float =
                if (value.isFinite()) (((value % step) + step) % step).toFloat() else 0f
            return DrawingDotGrid(step.toFloat(), phase(origin.x), phase(origin.y))
        }
    }
}
