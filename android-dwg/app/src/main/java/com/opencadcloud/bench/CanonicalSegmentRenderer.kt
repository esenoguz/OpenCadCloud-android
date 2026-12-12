package com.opencadcloud.bench

import com.opencadcloud.independent.NativeSegments
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

/** GL-thread owner for ordered planar segments. Canonical coordinates survive
 * viewport changes and GL context loss. Publish targets only after draw succeeds.
 * These are caller-resolved strokes, not a complete DWG scene/dash/width model. */
internal class CanonicalSegmentRenderer(private val renderer: PacketRenderer,
    private val frameByteBudget: Int = 32 * 1024 * 1024) {
    data class Stroke(val xyxy: DoubleArray, val rgba: Int)
    private var source: List<Stroke>? = null
    private data class Frame(val bounds: DoubleArray, val width: Int, val height: Int,
        val buffers: List<ByteBuffer>)
    private var frame: Frame? = null

    init { require(frameByteBudget in 0..64 * 1024 * 1024) }

    fun setScene(strokes: List<Stroke>, cancellation: AtomicBoolean? = null) {
        require(strokes.size <= 100000)
        var coordinates = 0L
        val replacement = strokes.map { stroke ->
            checkpoint(cancellation)
            require(stroke.xyxy.size % 4 == 0)
            coordinates += stroke.xyxy.size
            require(coordinates <= 4_000_000) { "Canonical segment budget" }
            val copy = stroke.xyxy.copyOf()
            for (i in copy.indices) {
                if (i % 1024 == 0) checkpoint(cancellation)
                require(copy[i].isFinite())
            }
            Stroke(copy, stroke.rgba)
        }
        checkpoint(cancellation)
        source = replacement
        frame = null
    }

    fun draw(bounds: DoubleArray, width: Int, height: Int, light: Float,
        cancellation: AtomicBoolean? = null): Boolean {
        checkpoint(cancellation)
        require(light.isFinite())
        require(bounds.size == 4 && bounds.all { it.isFinite() })
        require(bounds[2] > bounds[0] && bounds[3] > bounds[1])
        require(width in 1..16384 && height in 1..16384)
        val scene = source ?: return false
        val view = bounds.copyOf()
        var prepared = frame
        if (prepared == null || prepared.width != width || prepared.height != height ||
            !prepared.bounds.contentEquals(view)) {
            var remaining = frameByteBudget
            val buffers = scene.map { stroke ->
                checkpoint(cancellation)
                val projection = NativeSegments.project(stroke.xyxy, view, width, height,
                    stroke.rgba, remaining, cancellation)
                remaining -= projection.vertices.size
                ByteBuffer.allocateDirect(projection.vertices.size).order(ByteOrder.nativeOrder()).apply {
                    put(projection.vertices); flip()
                }
            }
            checkpoint(cancellation)
            prepared = Frame(view, width, height, buffers)
            frame = prepared
        }
        for (buffer in prepared.buffers) {
            checkpoint(cancellation)
            if (!renderer.drawProjectedLines(buffer, light)) return false
        }
        checkpoint(cancellation)
        return true
    }

    /** Buffers are CPU-owned; PacketRenderer/GpuPages own and reset GL names. */
    fun trim() { frame = null }
    fun clear() { frame = null; source = null }
    private fun checkpoint(token: AtomicBoolean?) {
        if (token?.get() == true) throw CancellationException("Segment scene cancelled")
    }
}
