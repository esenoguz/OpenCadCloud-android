package com.opencadcloud.bench

import com.opencadcloud.independent.MtextDisplayPacket
import com.opencadcloud.independent.NativeGlyphTriangles
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

/** Development bridge for a planar CGTX display. Contour conversion is required:
 * it must tessellate every supplied edge/style in the same coordinates into
 * native-order XY/RGBA triangles. No missing-contour or stroke fallback exists.
 * byteBudget covers output buffers and duplicate fill staging; input snapshots
 * and converter workspace are additional. The caller supplies the converter;
 * this is not a production font route. */
internal object MtextSceneAdapter {
    class ProjectedScene internal constructor(draws: List<Draw>,images: List<EmbeddedImage>,
        bounds: DoubleArray,val width: Int,val height: Int,val payloadBytes: Int) {
        sealed class Draw {
            class Fill internal constructor(val vertices: ByteBuffer): Draw()
            class Raster internal constructor(val image: Int): Draw()
        }
        private val viewport=bounds.copyOf()
        val draws: List<Draw> = java.util.Collections.unmodifiableList(ArrayList(draws))
        val images: List<EmbeddedImage> = java.util.Collections.unmodifiableList(ArrayList(images))
        fun matches(bounds: DoubleArray,width: Int,height: Int)=
            this.width==width&&this.height==height&&viewport.contentEquals(bounds)
    }

    /** Build a complete owned frame before any draw. The budget covers retained
     * projected vertices and unique pixel copies; canonical/cache/workspace
     * allocations are separate. A failure never returns a partially built frame. */
    fun project(scene: CanonicalScene,bounds: DoubleArray,width: Int,height: Int,
        byteBudget: Int = 32*1024*1024,cancellation: AtomicBoolean? = null): ProjectedScene {
        fun checkpoint(){if(cancellation?.get()==true)throw CancellationException("Text frame cancelled")}
        checkpoint()
        require(bounds.size==4&&width in 1..16384&&height in 1..16384&&byteBudget in 0..64*1024*1024)
        val viewport=bounds.copyOf()
        require(viewport.all{it.isFinite()}&&viewport[2]>viewport[0]&&viewport[3]>viewport[1])
        val draws=ArrayList<ProjectedScene.Draw>();val images=ArrayList<EmbeddedImage>()
        val pixels=java.util.IdentityHashMap<MtextDisplayPacket.Image,ByteBuffer>()
        var spent=0
        fun reserve(bytes: Int){require(bytes>=0&&bytes<=byteBudget-spent){"Projected text payload budget exceeded"};spent+=bytes}
        for(draw in scene.draws){
            checkpoint()
            when(draw){
                is CanonicalScene.Draw.Fill -> {
                    val projected=draw.geometry.project(viewport,width,height,byteBudget-spent,cancellation)
                    reserve(projected.vertices.limit())
                    val owned=ByteBuffer.allocateDirect(projected.vertices.limit()).order(ByteOrder.nativeOrder())
                    owned.put(projected.vertices.duplicate().apply{position(0)});owned.flip()
                    draws.add(ProjectedScene.Draw.Fill(owned.asReadOnlyBuffer().order(ByteOrder.nativeOrder())))
                }
                is CanonicalScene.Draw.Raster -> {
                    val rgba=pixels[draw.image] ?: run {
                        reserve(draw.image.width*draw.image.height*4)
                        ByteBuffer.allocateDirect(draw.image.width*draw.image.height*4).apply{put(draw.image.copyRgba());flip()}
                            .asReadOnlyBuffer().also{pixels[draw.image]=it}
                    }
                    val projected=draw.project(viewport,width,height,byteBudget-spent,cancellation)
                    reserve(projected.vertices.limit())
                    draws.add(ProjectedScene.Draw.Raster(images.size))
                    images.add(EmbeddedImage(draw.image.width,draw.image.height,projected.vertices,rgba))
                }
            }
        }
        checkpoint()
        return ProjectedScene(draws,images,viewport,width,height,spent)
    }

    /** Canonical text payload. Raster positions/UVs remain double precision;
     * projection and ordered submission are separate from this preparation. */
    class CanonicalScene internal constructor(draws: List<Draw>,val payloadBytes: Long,
        val bounds: MtextDisplayPacket.Bounds?) {
        sealed class Draw {
            class Fill internal constructor(val geometry: NativeGlyphTriangles.CanonicalFill): Draw()
            class Raster internal constructor(val image: MtextDisplayPacket.Image,
                val vertices: List<MtextDisplayPacket.Vertex>): Draw() {
                fun project(bounds: DoubleArray,width: Int,height: Int,byteBudget: Int = 1024,
                    cancellation: AtomicBoolean? = null): NativeGlyphTriangles.ProjectedRaster {
                    val corners=DoubleArray(20)
                    for(i in vertices.indices){val v=vertices[i];val at=i*5
                        corners[at]=v.position.x;corners[at+1]=v.position.y;corners[at+2]=v.position.z
                        corners[at+3]=v.u;corners[at+4]=v.v
                    }
                    return NativeGlyphTriangles.projectRaster(corners,bounds,width,height,image.width,image.height,byteBudget,cancellation)
                }
            }
        }
        val draws: List<Draw> = java.util.Collections.unmodifiableList(ArrayList(draws))
        fun clearProjections() { for(draw in draws)if(draw is Draw.Fill)draw.geometry.clearProjection() }
    }

    /** Budget covers retained double triangles, unique RGBA pixels and double
     * raster vertices. Object overhead, temporary copies, native workspace and
     * later viewport projections are additional; no float packing occurs here. */
    fun prepareCanonical(packet: MtextDisplayPacket,byteBudget: Int = 32*1024*1024,
        cancellation: AtomicBoolean? = null,resolveColor: (Int)->Int): CanonicalScene {
        require(byteBudget in 0..64*1024*1024)
        fun checkpoint(){if(cancellation?.get()==true)throw CancellationException("Canonical text scene cancelled")}
        checkpoint()
        val contours=if(packet.version==1)packet.copyContours()else null
        val precise=if(packet.version==2)packet.copyPreciseContours()else null
        val draws=ArrayList<CanonicalScene.Draw>()
        val images=HashSet<Int>()
        var spent=0L
        fun reserve(bytes: Long){require(bytes>=0&&bytes<=byteBudget-spent){"Canonical text payload budget exceeded"};spent+=bytes}
        for(draw in packet.draws){
            checkpoint()
            when(draw){
                is MtextDisplayPacket.Draw.Contour -> {
                    val remaining=minOf(1000000L,(byteBudget-spent)/48).toInt()
                    val end=draw.offset+draw.count*6
                    val fill=if(precise!=null){
                        val edges=precise.copyOfRange(draw.offset,end)
                        NativeGlyphTriangles.canonicalFillPrecise(edges,resolveColor(edges[4].toInt()),remaining,cancellation)
                    }else{
                        val edges=checkNotNull(contours).copyOfRange(draw.offset,end)
                        NativeGlyphTriangles.canonicalFill(edges,resolveColor(edges[4].toInt()),remaining,cancellation)
                    }
                    reserve(fill.canonicalBytes)
                    // Retain even a certified empty draw: source order stays explicit.
                    draws.add(CanonicalScene.Draw.Fill(fill))
                }
                is MtextDisplayPacket.Draw.Raster -> {
                    val image=packet.images[draw.image]
                    if(images.add(draw.image))reserve(image.width.toLong()*image.height*4)
                    reserve(draw.vertices.size.toLong()*5*8)
                    draws.add(CanonicalScene.Draw.Raster(image,draw.vertices))
                }
            }
        }
        checkpoint()
        return CanonicalScene(draws,spent,packet.bounds)
    }

    /** Native fill conversion; owner must resolve source colour using its CAD
     * palette/by-layer/theme rules. Stroke glyphs are explicitly unsupported. */
    fun prepareNativeFills(packet: MtextDisplayPacket, byteBudget: Int = 32 * 1024 * 1024,
        cancellation: AtomicBoolean? = null, resolveColor: (Int) -> Int): RenderScene =
        assemble(packet,byteBudget,cancellation,true) { edges,remaining ->
            NativeGlyphTriangles.fill(edges,resolveColor(edges[4].toInt()),remaining,cancellation)
        }
    fun prepare(packet: MtextDisplayPacket, byteBudget: Int = 32 * 1024 * 1024,
        cancellation: AtomicBoolean? = null,
        triangles: (edges: FloatArray, remainingBytes: Int) -> ByteBuffer): RenderScene =
        assemble(packet,byteBudget,cancellation,false,triangles)

    private fun assemble(packet: MtextDisplayPacket, byteBudget: Int,
        cancellation: AtomicBoolean?, allowCertifiedEmpty: Boolean,
        triangles: (FloatArray,Int) -> ByteBuffer): RenderScene {
        require(byteBudget in 0..64 * 1024 * 1024)
        fun checkpoint() { if (cancellation?.get() == true) throw CancellationException("Text scene cancelled") }
        checkpoint()
        val contours = packet.copyContours()
        val chunks = ArrayList<ByteBuffer>()
        val fills = ArrayList<FillCommand>()
        val images = ArrayList<EmbeddedImage>()
        val boundaries = ArrayList<Int>()
        val pixels = HashMap<Int, ByteBuffer>()
        var spent = 0
        var fillBytes = 0
        fun reserve(bytes: Int) { require(bytes >= 0 && bytes <= byteBudget - spent) { "Text scene budget exceeded" }; spent += bytes }
        for (draw in packet.draws) {
            checkpoint()
            when (draw) {
                is MtextDisplayPacket.Draw.Contour -> {
                    val source = triangles(contours.copyOfRange(draw.offset, draw.offset + draw.count * 6), byteBudget - spent)
                    checkpoint()
                    require(source.order() == ByteOrder.nativeOrder()) { "Expected native-order triangles" }
                    require((source.limit() > 0 || allowCertifiedEmpty) && source.limit() % 36 == 0) { "Contour conversion must produce complete triangles" }
                    if(source.limit()==0)continue
                    reserve(source.limit())
                    val owned = ByteBuffer.allocateDirect(source.limit()).order(ByteOrder.nativeOrder())
                    owned.put(source.duplicate().apply { position(0) }); owned.flip()
                    var left = Float.POSITIVE_INFINITY; var bottom = left
                    var right = Float.NEGATIVE_INFINITY; var top = right
                    for (at in 0 until owned.limit() step 12) {
                        checkpoint()
                        val x = owned.getFloat(at); val y = owned.getFloat(at + 4)
                        require(x.isFinite() && y.isFinite())
                        left = minOf(left,x); right = maxOf(right,x); bottom = minOf(bottom,y); top = maxOf(top,y)
                    }
                    fills.add(FillCommand(-1,RenderTile(fillBytes / 12,owned.limit() / 12,left,bottom,right,top)))
                    fillBytes += owned.limit(); chunks.add(owned)
                }
                is MtextDisplayPacket.Draw.Raster -> {
                    val image = packet.images[draw.image]
                    val rgba = pixels.getOrPut(draw.image) {
                        reserve(image.width * image.height * 4)
                        ByteBuffer.allocateDirect(image.width * image.height * 4).apply { put(image.copyRgba()); flip() }
                    }
                    reserve(96)
                    val vertices = ByteBuffer.allocateDirect(96).order(ByteOrder.nativeOrder())
                    for (index in intArrayOf(0,1,2,0,2,3)) {
                        val v = draw.vertices[index]
                        require(v.position.z == 0.0) { "Nonplanar text requires explicit projection" }
                        val x = v.position.x.toFloat(); val y = v.position.y.toFloat()
                        require(x.isFinite() && y.isFinite())
                        vertices.putFloat(x).putFloat(y).putFloat(v.u.toFloat()).putFloat(v.v.toFloat())
                    }
                    vertices.flip()
                    images.add(EmbeddedImage(image.width,image.height,vertices,rgba))
                    boundaries.add(fills.size)
                }
            }
        }
        checkpoint()
        // Consolidation temporarily owns both copies; include it in the budget.
        reserve(fillBytes)
        val merged = ByteBuffer.allocateDirect(fillBytes).order(ByteOrder.nativeOrder())
        for (chunk in chunks) { checkpoint(); merged.put(chunk) }; merged.flip()
        checkpoint()
        return RenderScene(ByteBuffer.allocateDirect(0),List(3){emptyList()},fills=merged,
            providedFills=fills,images=images,imageFillBoundaries=boundaries)
    }
}
