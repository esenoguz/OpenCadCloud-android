package com.opencadcloud.independent

import java.util.concurrent.atomic.AtomicBoolean

/** Explicit XY view coordinates. Output is clip XY/RGBA, stride 12, native order.
 * Caller retains canonical geometry and uses identity model/camera for drawing.
 * Library loading follows the existing independent-engine lifecycle. */
object NativeSegments {
    data class Projection(val vertices: ByteArray, val inputSegments: Int,
        val visibleSegments: Int, val quantizedDegenerate: Int, val maximumErrorPixels: Double)

    fun project(xyxy: DoubleArray, bounds: DoubleArray, width: Int, height: Int,
        rgba: Int, byteBudget: Int = 32 * 1024 * 1024,
        cancellation: AtomicBoolean? = null): Projection {
        require(xyxy.size % 4 == 0 && xyxy.size <= 4_000_000)
        require(bounds.size == 4 && width in 1..16384 && height in 1..16384)
        require(byteBudget in 0..64 * 1024 * 1024)
        val diagnostics = DoubleArray(4)
        val bytes = projectNative(xyxy, bounds, width, height, rgba, byteBudget, diagnostics, cancellation)
        return Projection(bytes, diagnostics[0].toInt(), diagnostics[1].toInt(),
            diagnostics[2].toInt(), diagnostics[3])
    }

    @JvmStatic private external fun projectNative(xyxy: DoubleArray, bounds: DoubleArray,
        width: Int, height: Int, rgba: Int, byteBudget: Int, diagnostics: DoubleArray,
        cancellation: AtomicBoolean?): ByteArray
}
