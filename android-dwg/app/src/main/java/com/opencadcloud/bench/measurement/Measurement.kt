package com.opencadcloud.bench

import kotlin.math.*

data class MeasurePoint(val x: Double, val y: Double, val z: Double? = null)

data class DrawingTransform(
    val width: Int = 1,
    val height: Int = 1,
    val zoom: Float = .85f,
    val panX: Float = 0f,
    val panY: Float = 0f,
) {
    private val sx
        get() = zoom / max(1.0, width.toDouble() / height)

    private val sy
        get() = sx * width / height

    fun model(x: Float, y: Float) =
        MeasurePoint((x * 2.0 / width - 1 - panX) / sx, (1 - y * 2.0 / height - panY) / sy)

    fun screen(p: MeasurePoint) =
        MeasurePoint((p.x * sx + panX + 1) * width / 2, (1 - p.y * sy - panY) * height / 2)
}

object Measurement {
    const val HANDLE_RADIUS_DP = 250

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
