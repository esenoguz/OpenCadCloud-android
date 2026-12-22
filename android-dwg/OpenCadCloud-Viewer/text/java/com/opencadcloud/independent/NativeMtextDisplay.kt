package com.opencadcloud.independent
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.CancellationException

/** Prepared contour/raster transport; layout and mixed drawing order are calculated
 * in C++. Internally shares NativeMtextGeometry's input encoder; each raster uses
 * run, glyph, width, height and four XYZUV vertices, plus straight RGBA8 bytes.
 * Callers keep inputs stable during the synchronous copy. Returned packets own
 * their data. No Android framework types cross this boundary.
 */
object NativeMtextDisplay {
    data class PreciseGlyph(val stroke:Boolean,val edges:DoubleArray,val codePoint:Int,val advance:Double)
    data class PreciseRun(val height:Double,val width:Double,val color:Int,val glyphs:List<PreciseGlyph>)
    /** Input metrics and contours must originate in double precision. Callers
     * keep inputs stable during the synchronous copy; native code owns layout. */
    fun composePrecise(runs:List<PreciseRun>,wrap:Double,images:List<Raster>,
        edgeBudget:Int=1000000,pixelBudget:Int=4194304,cancellation:AtomicBoolean?=null):MtextDisplayPacket {
        fun checkpoint(){if(cancellation?.get()==true)throw CancellationException("MTEXT display cancelled")}
        checkpoint();require(runs.size<=8192&&edgeBudget in 0..1000000)
        var glyphs=0;var edges=0;var units=0;var size=1
        val snapshot=runs.map { run ->
            checkpoint();require(run.height.isFinite()&&run.height>0&&run.height<=100&&run.width in .01..100.0&&run.color in -16777216..256)
            require(run.glyphs.size<=8192-glyphs);glyphs+=run.glyphs.size
            val copied=run.glyphs.map { glyph ->
                checkpoint();require(glyph.codePoint in 0..0x10ffff&&glyph.advance.isFinite())
                units+=if(glyph.codePoint>0xffff)2 else 1;require(units<=8192)
                require(glyph.edges.size%4==0&&glyph.edges.size/4<=edgeBudget-edges)
                if(glyph.codePoint==9||glyph.codePoint==10)require(glyph.advance==0.0&&glyph.edges.isEmpty())
                edges+=glyph.edges.size/4
                val owned=glyph.edges.copyOf();for(v in owned){checkpoint();require(v.isFinite())}
                size+=4+owned.size;glyph.copy(edges=owned)
            }
            size+=4;run.copy(glyphs=copied)
        }
        val prepared=DoubleArray(size);var at=0
        prepared[at++]=snapshot.size.toDouble()
        for(run in snapshot){
            prepared[at++]=run.height;prepared[at++]=run.width;prepared[at++]=run.color.toDouble();prepared[at++]=run.glyphs.size.toDouble()
            for(glyph in run.glyphs){
                checkpoint();prepared[at++]=glyph.codePoint.toDouble();prepared[at++]=glyph.advance
                prepared[at++]=if(glyph.stroke)1.0 else 0.0;prepared[at++]=(glyph.edges.size/4).toDouble()
                glyph.edges.copyInto(prepared,at);at+=glyph.edges.size
            }
        }
        val raster=encodeRasters(images,pixelBudget,cancellation){image ->
            require(image.run in snapshot.indices&&image.glyph in snapshot[image.run].glyphs.indices)
            val glyph=snapshot[image.run].glyphs[image.glyph]
            require(!glyph.stroke&&glyph.edges.isEmpty()&&glyph.codePoint!=9&&glyph.codePoint!=10)
        }
        checkpoint();return composePrecise(prepared,wrap,raster.first,raster.second,edgeBudget,pixelBudget,cancellation)
    }
    /** Quad uses already styled cap-normalized coordinates, before layout offsets.
     * Inputs must remain stable until this synchronous call returns. */
    data class Raster(val run:Int,val glyph:Int,val width:Int,val height:Int,
        val rgba:ByteArray,val vertices:List<MtextDisplayPacket.Vertex>)
    fun compose(runs:List<NativeMtextGeometry.Run>,wrap:Double,images:List<Raster>,
        edgeBudget:Int=1000000,pixelBudget:Int=4194304,cancellation:AtomicBoolean?=null):MtextDisplayPacket {
        fun checkpoint(){if(cancellation?.get()==true)throw CancellationException("MTEXT display cancelled")}
        checkpoint();require(images.size<=8192&&pixelBudget in 0..4194304)
        val encoded=NativeMtextGeometry.encode(runs,emptyList(),wrap,edgeBudget,cancellation)
        val raster=encodeRasters(images,pixelBudget,cancellation){image ->
            require(image.run in runs.indices&&image.glyph in runs[image.run].glyphs.indices)
            val glyph=runs[image.run].glyphs[image.glyph]
            require(!glyph.stroke&&glyph.edges.isEmpty()&&glyph.codePoint!=9&&glyph.codePoint!=10)
        }
        checkpoint();return compose(encoded.packet,wrap,raster.first,raster.second,edgeBudget,pixelBudget,cancellation)
    }
    private fun encodeRasters(images:List<Raster>,pixelBudget:Int,cancellation:AtomicBoolean?,
        validateSlot:(Raster)->Unit):Pair<DoubleArray,ByteArray> {
        fun checkpoint(){if(cancellation?.get()==true)throw CancellationException("MTEXT display cancelled")}
        checkpoint();require(images.size<=8192&&pixelBudget in 0..4194304)
        var total=0
        val slots=HashSet<Pair<Int,Int>>()
        for(image in images){
            checkpoint();validateSlot(image)
            require(slots.add(image.run to image.glyph))
            require(image.width in 1..1024&&image.height in 1..1024)
            val count=image.width*image.height;require(count<=pixelBudget-total);total+=count
            require(image.rgba.size==count*4&&image.vertices.size==4)
            for(v in image.vertices)require(v.position.x.isFinite()&&v.position.y.isFinite()&&v.position.z.isFinite()&&v.u in 0.0..1.0&&v.v in 0.0..1.0)
        }
        val descriptors=DoubleArray(images.size*24);val pixels=ByteArray(total*4)
        var at=0;var pixelOffset=0
        for(image in images){
            checkpoint();descriptors[at++]=image.run.toDouble();descriptors[at++]=image.glyph.toDouble()
            descriptors[at++]=image.width.toDouble();descriptors[at++]=image.height.toDouble()
            for(v in image.vertices){descriptors[at++]=v.position.x;descriptors[at++]=v.position.y;descriptors[at++]=v.position.z;descriptors[at++]=v.u;descriptors[at++]=v.v}
            image.rgba.copyInto(pixels,pixelOffset);pixelOffset+=image.rgba.size
        }
        checkpoint();return descriptors to pixels
    }
    internal fun compose(prepared:DoubleArray,wrap:Double,rasters:DoubleArray,pixels:ByteArray,
        edgeBudget:Int=1000000,pixelBudget:Int=4194304,cancellation:AtomicBoolean?=null):MtextDisplayPacket =
        MtextDisplayPacket.decode(composeNative(prepared,wrap,rasters,pixels,edgeBudget,pixelBudget,cancellation),cancellation)
    @JvmStatic private external fun composeNative(prepared:DoubleArray,wrap:Double,
        rasters:DoubleArray,pixels:ByteArray,edgeBudget:Int,pixelBudget:Int,cancellation:AtomicBoolean?):ByteArray
    /** Binary64 prepared input with the same field order as the legacy transport.
     * Internal until the typed double font producer is connected. */
    internal fun composePrecise(prepared:DoubleArray,wrap:Double,rasters:DoubleArray,pixels:ByteArray,
        edgeBudget:Int=1000000,pixelBudget:Int=4194304,cancellation:AtomicBoolean?=null):MtextDisplayPacket =
        MtextDisplayPacket.decode(composePreciseNative(prepared,wrap,rasters,pixels,edgeBudget,pixelBudget,cancellation),cancellation)
    @JvmStatic private external fun composePreciseNative(prepared:DoubleArray,wrap:Double,
        rasters:DoubleArray,pixels:ByteArray,edgeBudget:Int,pixelBudget:Int,cancellation:AtomicBoolean?):ByteArray
}
