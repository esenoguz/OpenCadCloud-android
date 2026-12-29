package com.opencadcloud.bench

import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.PixelCopy
import androidx.compose.ui.geometry.Offset

/** Bounded two-buffer crop; never reads the entire drawing back from the GPU. */
class DetailLens(private val view: DrawingView, private val pixels: Int) {
    data class Frame(val bitmap: Bitmap, val target: Offset, val sequence: Long)

    private val buffers = Array(2) { Bitmap.createBitmap(pixels, pixels, Bitmap.Config.ARGB_8888) }
    private var slot = 0
    private var pending = false
    private var last = 0L
    private var generation = 0

    fun hide() {
        generation++
    }

    fun capture(point: Offset, onFrame: (Frame) -> Unit) {
        val now = SystemClock.uptimeMillis()
        if (pending || now - last < 50 || view.width < 2 || view.height < 2) return
        val edge = (pixels / 2.5f).toInt().coerceAtMost(minOf(view.width, view.height))
        if (edge < 2) return
        val x = (point.x - edge / 2).toInt().coerceIn(0, view.width - edge)
        val y = (point.y - edge / 2).toInt().coerceIn(0, view.height - edge)
        val token = generation
        val target = buffers[slot]
        pending = true
        last = now
        try {
            PixelCopy.request(
                view.renderSurface,
                Rect(x, y, x + edge, y + edge),
                target,
                { result ->
                    pending = false
                    if (result == PixelCopy.SUCCESS && token == generation) {
                        slot = 1 - slot
                        onFrame(
                            Frame(
                                target,
                                Offset(
                                    (point.x - x) * pixels / edge,
                                    (point.y - y) * pixels / edge,
                                ),
                                now,
                            )
                        )
                    }
                },
                Handler(Looper.getMainLooper()),
            )
        } catch (_: IllegalArgumentException) {
            pending = false
        }
    }
}
