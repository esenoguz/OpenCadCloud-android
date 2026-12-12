package com.opencadcloud.independent

import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

/** Closed planar XY edges to XY triangle triples. C++ owns the fill algorithm;
 * this transport has no font selection, stroke expansion or colour policy.
 * The host loads the independent JNI library before invoking it. */
object NativeGlyphTriangles {
    data class SourceViewport(val bounds: DoubleArray,val maximumErrorPixels: Double)
    @JvmStatic fun sourceViewport(sourceBounds: DoubleArray,normalized: DoubleArray,width: Int,height: Int,
        cancellation: AtomicBoolean? = null): SourceViewport {
        if(cancellation?.get()==true)throw CancellationException("Viewport mapping cancelled")
        require(sourceBounds.size==4&&normalized.size==4&&width in 1..16384&&height in 1..16384)
        val result=viewportNative(sourceBounds.copyOf(),normalized.copyOf(),width,height,cancellation)
        if(cancellation?.get()==true)throw CancellationException("Viewport mapping cancelled")
        check(result.size==5&&result.all{it.isFinite()})
        return SourceViewport(result.copyOfRange(0,4),result[4])
    }
    @JvmStatic private external fun viewportNative(sourceBounds: DoubleArray,normalized: DoubleArray,
        width: Int,height: Int,cancellation: AtomicBoolean?): DoubleArray
    data class ProjectedRaster(val vertices: java.nio.ByteBuffer,val quantizedDegenerate: Int,
        val maximumErrorPixels: Double,val maximumErrorTexels: Double)
    /** Four XYZUV source corners to clipped XYUV triangles. Identity transform
     * required at draw time; output is not necessarily a six-vertex quad. */
    @JvmStatic fun projectRaster(corners: DoubleArray,bounds: DoubleArray,width: Int,height: Int,
        textureWidth: Int,textureHeight: Int,byteBudget: Int = 1024,
        cancellation: AtomicBoolean? = null): ProjectedRaster {
        if(cancellation?.get()==true)throw CancellationException("Raster projection cancelled")
        require(corners.size==20&&bounds.size==4&&width in 1..16384&&height in 1..16384)
        require(textureWidth in 1..1024&&textureHeight in 1..1024&&byteBudget in 0..64*1024*1024)
        val stats=DoubleArray(3)
        val values=rasterNative(corners.copyOf(),bounds.copyOf(),width,height,textureWidth,textureHeight,byteBudget,stats,cancellation)
        if(cancellation?.get()==true)throw CancellationException("Raster projection cancelled")
        check(values.size%12==0&&values.size.toLong()*4<=byteBudget)
        val bytes=java.nio.ByteBuffer.allocateDirect(values.size*4).order(java.nio.ByteOrder.nativeOrder())
        bytes.asFloatBuffer().put(values)
        return ProjectedRaster(bytes.asReadOnlyBuffer().order(java.nio.ByteOrder.nativeOrder()),stats[0].toInt(),stats[1],stats[2])
    }
    @JvmStatic private external fun rasterNative(corners: DoubleArray,bounds: DoubleArray,
        width: Int,height: Int,textureWidth: Int,textureHeight: Int,byteBudget: Int,
        diagnostics: DoubleArray,cancellation: AtomicBoolean?): FloatArray
    /** Owns canonical doubles; a single cached projection is keyed by the exact
     * viewport, pixel dimensions and output budget. Returned buffers are read-only
     * views with independent cursors. This cache never substitutes old-view output. */
    class CanonicalFill internal constructor(triangles: DoubleArray, val rgba: Int) {
        init { require(triangles.size%6==0&&triangles.size<=6000000) }
        private val triangles=triangles.copyOf()
        private data class View(val left: Double,val bottom: Double,val right: Double,val top: Double,
            val width: Int,val height: Int,val budget: Int)
        private var cachedView: View? = null
        private var cached: ProjectedFill? = null
        val triangleCount: Int get() = triangles.size/6
        val canonicalBytes: Long get() = triangles.size.toLong()*8
        @Synchronized fun project(bounds: DoubleArray,width: Int,height: Int,
            byteBudget: Int = 32*1024*1024,cancellation: AtomicBoolean? = null): ProjectedFill {
            if(cancellation?.get()==true)throw CancellationException("Projection cancelled")
            require(bounds.size==4)
            val snapshot=bounds.copyOf()
            val key=View(snapshot[0],snapshot[1],snapshot[2],snapshot[3],width,height,byteBudget)
            val result=if(key==cachedView)checkNotNull(cached) else
                NativeGlyphTriangles.project(triangles,rgba,snapshot,width,height,byteBudget,cancellation).also {
                    cached=it;cachedView=key
                }
            if(cancellation?.get()==true)throw CancellationException("Projection cancelled")
            return result.copy(vertices=result.vertices.asReadOnlyBuffer().order(java.nio.ByteOrder.nativeOrder()))
        }
        @Synchronized fun clearProjection() { cached=null;cachedView=null }
    }

    /** Validate CGTX fill/style data in the same C++ path as strict packing,
     * retaining doubles before any renderer conversion. */
    @JvmStatic fun canonicalFill(edges: FloatArray,rgba: Int,triangleBudget: Int = 1000000,
        cancellation: AtomicBoolean? = null): CanonicalFill {
        if(cancellation?.get()==true)throw CancellationException("Canonical fill cancelled")
        require(edges.isNotEmpty()&&edges.size%6==0&&edges.size<=600000&&triangleBudget in 0..1000000)
        val triangles=canonicalNative(edges.copyOf(),rgba,triangleBudget,cancellation)
        if(cancellation?.get()==true)throw CancellationException("Canonical fill cancelled")
        check(triangles.size%6==0&&triangles.size/6<=triangleBudget)
        return CanonicalFill(triangles,rgba)
    }
    @JvmStatic private external fun canonicalNative(edges: FloatArray,rgba: Int,
        triangleBudget: Int,cancellation: AtomicBoolean?): DoubleArray
    @JvmStatic fun canonicalFillPrecise(edges: DoubleArray,rgba: Int,triangleBudget: Int = 1000000,
        cancellation: AtomicBoolean? = null): CanonicalFill {
        if(cancellation?.get()==true)throw CancellationException("Canonical fill cancelled")
        require(edges.isNotEmpty()&&edges.size%6==0&&edges.size<=600000&&triangleBudget in 0..1000000)
        val triangles=canonicalPreciseNative(edges.copyOf(),rgba,triangleBudget,cancellation)
        if(cancellation?.get()==true)throw CancellationException("Canonical fill cancelled")
        check(triangles.size%6==0&&triangles.size/6<=triangleBudget)
        return CanonicalFill(triangles,rgba)
    }
    @JvmStatic private external fun canonicalPreciseNative(edges: DoubleArray,rgba: Int,
        triangleBudget: Int,cancellation: AtomicBoolean?): DoubleArray
    data class ProjectedFill(val vertices: java.nio.ByteBuffer,
        val visibleTriangles: Int, val quantizedNonpositive: Int, val maximumErrorPixels: Double)

    /** Canonical XY doubles to clip-space vertices. Render with identity transforms.
     * Error covers final coordinate quantization only, not GPU pixel coverage. */
    @JvmStatic fun project(triangles: DoubleArray, rgba: Int, bounds: DoubleArray,
        width: Int, height: Int, byteBudget: Int = 32*1024*1024,
        cancellation: AtomicBoolean? = null): ProjectedFill {
        if(cancellation?.get()==true)throw CancellationException("Projection cancelled")
        require(triangles.size%6==0&&triangles.size<=6000000&&bounds.size==4)
        require(width in 1..16384&&height in 1..16384&&byteBudget in 0..64*1024*1024)
        val diagnostics=DoubleArray(3)
        val bytes=projectNative(triangles.copyOf(),rgba,bounds.copyOf(),width,height,byteBudget,diagnostics,cancellation)
        if(cancellation?.get()==true)throw CancellationException("Projection cancelled")
        check(bytes.size%36==0&&bytes.size<=byteBudget)
        return ProjectedFill(java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.nativeOrder()),
            diagnostics[0].toInt(),diagnostics[1].toInt(),diagnostics[2])
    }
    @JvmStatic private external fun projectNative(triangles: DoubleArray, rgba: Int,
        bounds: DoubleArray, width: Int, height: Int, byteBudget: Int,
        diagnostics: DoubleArray, cancellation: AtomicBoolean?): ByteArray
    /** One uniform-colour filled CGTX glyph. Resolved colour includes renderer
     * metadata bits; no ACI/by-layer policy is guessed here. Empty can be valid. */
    @JvmStatic fun fill(edges: FloatArray, rgba: Int, byteBudget: Int,
        cancellation: AtomicBoolean? = null): java.nio.ByteBuffer {
        if(cancellation?.get()==true)throw CancellationException("Fill conversion cancelled")
        require(edges.isNotEmpty()&&edges.size%6==0&&edges.size<=600000&&byteBudget in 0..64*1024*1024)
        val bytes=fillNative(edges.copyOf(),rgba,byteBudget,cancellation)
        if(cancellation?.get()==true)throw CancellationException("Fill conversion cancelled")
        check(bytes.size%36==0&&bytes.size<=byteBudget)
        return java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.nativeOrder())
    }
    @JvmStatic private external fun fillNative(edges: FloatArray, rgba: Int, byteBudget: Int,
        cancellation: AtomicBoolean?): ByteArray
    @JvmStatic fun triangulate(edges: FloatArray, triangleBudget: Int = 1000000,
        cancellation: AtomicBoolean? = null): DoubleArray {
        fun checkpoint() { if(cancellation?.get()==true)throw CancellationException("Triangle conversion cancelled") }
        checkpoint()
        require(edges.size % 4 == 0 && edges.size <= 400000 && triangleBudget in 0..1000000)
        val snapshot=edges.copyOf()
        for(value in snapshot){checkpoint();require(value.isFinite())}
        val result=triangulateNative(snapshot,triangleBudget,cancellation)
        checkpoint()
        check(result.size % 6 == 0 && result.size / 6 <= triangleBudget)
        for(value in result){checkpoint();check(value.isFinite())}
        return result
    }
    @JvmStatic private external fun triangulateNative(edges: FloatArray, triangleBudget: Int,
        cancellation: AtomicBoolean?): DoubleArray
}
