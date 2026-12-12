package com.opencadcloud.bench

import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

/** GL-thread scene/viewport owner. Canonical geometry survives GPU/context loss.
 * A false return or exception must not publish the caller's frame/tile target. */
internal class CanonicalMtextRenderer(private val renderer: PacketRenderer,
    private val frameByteBudget: Int = 32*1024*1024) {
    init { require(frameByteBudget in 0..64*1024*1024) }
    private var scene: MtextSceneAdapter.CanonicalScene? = null
    private var frame: MtextSceneAdapter.ProjectedScene? = null
    private var batch: ProjectedMtextBatch? = null

    fun setScene(value: MtextSceneAdapter.CanonicalScene?) {
        if(scene===value)return
        trim()
        scene=value
    }

    fun draw(bounds: DoubleArray,width: Int,height: Int,light: Float,
        cancellation: AtomicBoolean? = null): Boolean {
        if(cancellation?.get()==true)throw CancellationException("Text frame cancelled")
        require(light.isFinite())
        val source=scene ?: return false
        val viewport=bounds.copyOf()
        val previous=frame
        if(previous==null||!previous.matches(viewport,width,height)) {
            // Prepare before replacing the old owner. A failed preparation never
            // makes its partial output eligible for drawing/publication.
            val prepared=MtextSceneAdapter.project(source,viewport,width,height,frameByteBudget,cancellation)
            val replacement=ProjectedMtextBatch(prepared)
            batch?.close()
            frame=prepared;batch=replacement
        } else if(batch==null)batch=ProjectedMtextBatch(previous)
        return checkNotNull(batch).draw(renderer,viewport,width,height,light,cancellation)
    }

    /** Source-coordinate rendering; source metadata defines the uniform fit.
     * Picking/editing must use the corresponding inverse mapping separately. */
    fun drawSource(normalized: DoubleArray,width: Int,height: Int,light: Float,
        cancellation: AtomicBoolean? = null): Boolean {
        val source=scene ?: return false
        val bounds=requireNotNull(source.bounds){"Source-coordinate text requires bounds"}
        require(bounds.min.z==0.0&&bounds.max.z==0.0){"Source-coordinate text must be planar"}
        val mapped=com.opencadcloud.independent.NativeGlyphTriangles.sourceViewport(
            doubleArrayOf(bounds.min.x,bounds.min.y,bounds.max.x,bounds.max.y),normalized,width,height,cancellation)
        return draw(mapped.bounds,width,height,light,cancellation)
    }

    /** Call with delete=false after EGL context loss; old numeric GL names must
     * not be deleted in the replacement context. PacketRenderer has its own reset. */
    fun releaseGpu(delete: Boolean = true) {batch?.close(delete);batch=null}

    /** Discard screen/texture caches while retaining the canonical scene. */
    fun trim() {
        releaseGpu()
        frame=null
        scene?.clearProjections()
    }

    fun clear() {trim();scene=null}
}
