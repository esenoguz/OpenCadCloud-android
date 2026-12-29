package com.opencadcloud.bench

import kotlin.math.abs

// Match lineweight.glsl. Keep adjacent pen choices at least one raster pixel apart.
internal fun penLinePixels(width: Int, enabled: Boolean): Float = when {
    !enabled || width <= 25 -> 1f
    width <= 40 -> 2f
    width <= 53 -> 3f
    width <= 60 -> 4f
    width <= 80 -> 5f
    width <= 90 -> 6f
    width <= 106 -> 7f
    width <= 120 -> 8f
    width <= 140 -> 9f
    width <= 158 -> 10f
    width <= 200 -> 12f
    else -> 13f
}

internal val DrawingTransform.pixelsPerModelUnit: Double
    get() = zoom.toDouble() * minOf(width, height) / 2.0

// Android also reports a synthetic constant pressure on some passive pens.
// Require real variation during contact before using a device's samples.
internal class PenPressure {
    private var activeDevice: Int? = null
    private var provenDevice: Int? = null
    private var maximum = 0.0
    private var first = 0f
    private var last = 0f
    private val samples = ArrayList<Float>()

    fun begin(stylusDevice: Int?, maximumModelWidth: Double) {
        activeDevice = stylusDevice
        maximum = maximumModelWidth
        first = 0f
        last = 0f
        samples.clear()
    }

    fun add(value: Float, lifting: Boolean, replaceLast: Boolean = false) {
        val device = activeDevice ?: return
        // Lift-off often reports zero even for a pen that has no pressure sensor.
        if (!lifting && value.isFinite() && value > 0f) {
            last = value.coerceAtMost(1f)
            if (first == 0f) first = last
            if (abs(last - first) >= .02f) provenDevice = device
        }
        if (replaceLast && samples.isNotEmpty()) samples[samples.lastIndex] = last
        else samples.add(last)
    }

    fun widths(): List<Double>? {
        if (activeDevice == null || provenDevice != activeDevice || first == 0f) return null
        return samples.map { sample ->
            val pressure = if (sample > 0f) sample else first
            maximum * (.15 + .85 * pressure)
        }
    }

    fun continueFromLastPoint() {
        samples.clear()
        if (activeDevice != null) samples.add(last)
    }
}
