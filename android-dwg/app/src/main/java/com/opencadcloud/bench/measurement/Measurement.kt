package com.opencadcloud.bench

import kotlin.math.*

data class MeasurePoint(val x: Double, val y: Double, val z: Double? = null)

internal fun List<MeasurePoint>.measurementAnchor(area: Boolean, moving: Int, closed: Boolean): MeasurePoint? {
    if (isEmpty()) return null
    if (!area) return getOrNull(if (moving == 0) 1 else 0)
    // Constrain the incoming edge. The first vertex has one neighbour until closure.
    return when {
        moving < 0 -> last()
        moving > 0 -> getOrNull(moving - 1)
        closed && size >= 3 -> last()
        else -> getOrNull(1)
    }
}

data class DrawingTransform(
    val width: Int = 1,
    val height: Int = 1,
    val zoom: Float = .85f,
    val panX: Float = 0f,
    val panY: Float = 0f,
    val rotation: Double = 0.0,
) {
    private val sx = zoom / max(1.0, width.toDouble() / height)
    private val sy = sx * width / height
    private val c = cos(rotation)
    private val s = sin(rotation)

    // Twist is counterclockwise in world XY. Pan stays in screen axes.
    internal fun rotated(x: Double, y: Double) = MeasurePoint(c * x - s * y, s * x + c * y)

    private fun inverse(x: Double, y: Double) = MeasurePoint(c * x + s * y, c * y - s * x)

    fun model(x: Float, y: Float) =
        inverse((x * 2.0 / width - 1 - panX) / sx, (1 - y * 2.0 / height - panY) / sy)

    internal fun modelLength(pixels: Double) = pixels * 2.0 / width / sx
    internal fun modelDelta(dx: Double, dy: Double) = inverse(modelLength(dx), -modelLength(dy))
    internal fun pixels(length: Double) = length * sx * width / 2

    internal fun rotatedSize(w: Double, h: Double) =
        MeasurePoint(abs(c) * w + abs(s) * h, abs(s) * w + abs(c) * h)

    internal fun screenX(x: Double, y: Double) = ((c * x - s * y) * sx + panX + 1) * width / 2
    internal fun screenY(x: Double, y: Double) = (1 - (s * x + c * y) * sy - panY) * height / 2
    fun screen(p: MeasurePoint) = MeasurePoint(screenX(p.x, p.y), screenY(p.x, p.y))

    // For each screen axis the extremum is at the corner selected by the
    // signs of its two coefficients. Avoid allocating corners during picking.
    internal fun outside(
        x0: Double, y0: Double, x1: Double, y1: Double,
        left: Double, right: Double, top: Double, bottom: Double,
    ): Boolean =
        screenX(if (c >= 0) x0 else x1, if (s >= 0) y1 else y0) > right ||
            screenX(if (c >= 0) x1 else x0, if (s >= 0) y0 else y1) < left ||
            screenY(if (s >= 0) x1 else x0, if (c >= 0) y1 else y0) > bottom ||
            screenY(if (s >= 0) x0 else x1, if (c >= 0) y0 else y1) < top
}

object Measurement {
    const val FINGER_RADIUS_DP = 48

    // Test in screen space so zoom and view twist never change the touch radius.
    internal fun handle(points: List<MeasurePoint>, camera: DrawingTransform,
                        x: Float, y: Float, radius: Float): Int {
        var nearest = -1
        var best = radius.toDouble() * radius
        for (i in points.indices) {
            val p = camera.screen(points[i])
            val d = (p.x - x) * (p.x - x) + (p.y - y) * (p.y - y)
            if (d < best || (nearest == -1 && d == best)) {
                nearest = i
                best = d
            }
        }
        return nearest
    }

    fun distance(p: List<MeasurePoint>, scale: Double) =
        if (p.size < 2) 0.0 else hypot(p[1].x - p[0].x, p[1].y - p[0].y) * scale

    fun angle(p: List<MeasurePoint>) =
        if (p.size < 2) 0.0
        else (Math.toDegrees(atan2(p[1].y - p[0].y, p[1].x - p[0].x)) + 360) % 360

    fun area(p: List<MeasurePoint>, scale: Double): Double {
        if (p.size < 3) return 0.0
        val o = p.first()
        var twice = 0.0
        for (i in p.indices) {
            val a = p[i]
            val b = p[(i + 1) % p.size]
            twice += (a.x - o.x) * (b.y - o.y) - (b.x - o.x) * (a.y - o.y)
        }
        return abs(twice) * scale * scale / 2
    }

    fun perimeter(p: List<MeasurePoint>, scale: Double): Double {
        if (p.size < 2) return 0.0
        return (0 until if (p.size > 2) p.size else 1).sumOf { i ->
            val a = p[i]
            val b = p[(i + 1) % p.size]
            hypot(b.x - a.x, b.y - a.y)
        } * scale
    }

    fun unit(code: Int) =
        when (code) {
            1 -> "in"
            2 -> "ft"
            3 -> "mi"
            4 -> "mm"
            5 -> "cm"
            6 -> "m"
            7 -> "km"
            8 -> "µin"
            9 -> "mil"
            10 -> "yd"
            11 -> "Å"
            12 -> "nm"
            13 -> "µm"
            14 -> "dm"
            15 -> "dam"
            16 -> "hm"
            17 -> "Gm"
            18 -> "AU"
            19 -> "ly"
            20 -> "pc"
            21 -> "US ft"
            22 -> "US in"
            23 -> "US yd"
            24 -> "US mi"
            else -> "çizim birimi"
        }
}
