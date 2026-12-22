package com.opencadcloud.independent
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

/** Geometry transport only; host loads JNI and keeps caller data stable during copying. */
object NativeMtextGeometry {
    data class Glyph(val stroke:Boolean,val edges:FloatArray,val codePoint:Int=0,val advance:Float=0f)
    data class Run(val height:Float,val width:Float,val color:Int,val glyphs:List<Glyph>)
    class Result internal constructor(private val values:FloatArray,val strokeGlyphs:Int,val outlineGlyphs:Int) {
        fun packet():FloatArray=values.copyOf()
    }
    @JvmStatic fun assemble(runs:List<Run>,placements:List<NativeMtextLayout.Placement>,budget:Int=1000000,cancellation:AtomicBoolean?=null):Result {
        return transport(runs,placements,null,budget,cancellation)
    }
    /** Native wrap/layout and geometry assembly from matched prepared glyphs. */
    @JvmStatic fun compose(runs:List<Run>,wrap:Double,budget:Int=1000000,cancellation:AtomicBoolean?=null):Result {
        return transport(runs,emptyList(),wrap,budget,cancellation)
    }
    internal class Encoded(val packet:DoubleArray,val rendered:Int)
    internal fun encode(runs:List<Run>,placements:List<NativeMtextLayout.Placement>,wrap:Double?,budget:Int,cancellation:AtomicBoolean?):Encoded {
        fun checkpoint(){if(cancellation?.get()==true)throw CancellationException("Geometry cancelled")}
        checkpoint();require(runs.size<=8192&&placements.size<=8192&&budget in 0..1000000)
        var glyphCount=0;var edgeCount=0;var units=0;var rendered=0;var size=if(wrap==null)2+placements.size*4 else 1
        val snapshot=runs.map { run ->
            checkpoint();require(run.height.isFinite()&&run.height>0&&run.height<=100&&run.width.isFinite()&&run.width in .01f..100f&&run.color in -16777216..256)
            require(run.glyphs.size<=8192-glyphCount);glyphCount+=run.glyphs.size
            val glyphs=run.glyphs.map { glyph ->
                checkpoint();require(glyph.edges.size%4==0&&glyph.edges.size/4<=budget-edgeCount)
                if(wrap!=null){
                    require(glyph.codePoint in 0..0x10ffff&&glyph.advance.isFinite())
                    units+=if(glyph.codePoint>0xffff)2 else 1;require(units<=8192)
                    if(glyph.codePoint==9||glyph.codePoint==10)require(glyph.edges.isEmpty()&&glyph.advance==0f) else rendered++
                }
                edgeCount+=glyph.edges.size/4
                val edges=glyph.edges.copyOf();for(v in edges){checkpoint();require(v.isFinite())}
                size+=(if(wrap==null)2 else 4)+edges.size;Glyph(glyph.stroke,edges,glyph.codePoint,glyph.advance)
            }
            size+=4;Run(run.height,run.width,run.color,glyphs)
        }
        val positions=placements.toList()
        val packet=DoubleArray(size);var p=0
        packet[p++]=snapshot.size.toDouble()
        for(run in snapshot){packet[p++]=run.height.toDouble();packet[p++]=run.width.toDouble();packet[p++]=run.color.toDouble();packet[p++]=run.glyphs.size.toDouble()
            for(glyph in run.glyphs){checkpoint();if(wrap!=null){packet[p++]=glyph.codePoint.toDouble();packet[p++]=glyph.advance.toDouble()};packet[p++]=if(glyph.stroke)1.0 else 0.0;packet[p++]=(glyph.edges.size/4).toDouble();for(v in glyph.edges)packet[p++]=v.toDouble()}}
        if(wrap==null)packet[p++]=positions.size.toDouble()
        for(position in positions){checkpoint();require(position.run in snapshot.indices&&position.glyph in snapshot[position.run].glyphs.indices&&position.x.isFinite()&&position.y.isFinite())
            packet[p++]=position.run.toDouble();packet[p++]=position.glyph.toDouble();packet[p++]=position.x.toDouble();packet[p++]=position.y.toDouble()}
        checkpoint();return Encoded(packet,if(wrap==null)positions.size else rendered)
    }
    private fun transport(runs:List<Run>,placements:List<NativeMtextLayout.Placement>,wrap:Double?,budget:Int,cancellation:AtomicBoolean?):Result {
        fun checkpoint(){if(cancellation?.get()==true)throw CancellationException("Geometry cancelled")}
        val encoded=encode(runs,placements,wrap,budget,cancellation)
        val result=if(wrap==null)assembleNative(encoded.packet,budget,cancellation) else composeNative(encoded.packet,wrap,budget,cancellation)
        require(result.size>=7&&(result.size-7)%6==0&&(result.size-7)/6<=budget&&result[0]==1f)
        fun count(v:Float):Int{require(v.isFinite()&&v in 0f..8192f&&v==v.toInt().toFloat());return v.toInt()}
        val strokes=count(result[1]);val outlines=count(result[2]);require(strokes+outlines==encoded.rendered)
        for(v in result){checkpoint();require(v.isFinite())}
        checkpoint();return Result(result.copyOfRange(3,result.size),strokes,outlines)
    }
    @JvmStatic private external fun assembleNative(packet:DoubleArray,budget:Int,cancellation:AtomicBoolean?):FloatArray
    @JvmStatic private external fun composeNative(packet:DoubleArray,wrap:Double,budget:Int,cancellation:AtomicBoolean?):FloatArray
}
