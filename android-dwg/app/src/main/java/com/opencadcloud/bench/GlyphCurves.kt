package com.opencadcloud.bench
object GlyphCurves {
    fun quadratic(a: Float, b: Float, c: Float, t: Float): Float {
        val u = 1 - t
        return u * u * a + 2 * u * t * b + t * t * c
    }

    fun cubic(a: Float, b: Float, c: Float, d: Float, t: Float): Float {
        val u = 1 - t
        return u * u * u * a + 3 * u * u * t * b + 3 * u * t * t * c + t * t * t * d
    }
}
