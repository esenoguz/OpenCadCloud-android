package com.opencadcloud.independent
import java.util.Collections
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

/** Premeasured placement only. Host loads JNI; caller keeps input stable while copied. */
object NativeMtextLayout {
    data class Glyph(val codePoint: Int, val advance: Float)
    data class Run(val height: Float, val glyphs: List<Glyph>)
    data class Placement(val run: Int, val glyph: Int, val x: Float, val y: Float)
    data class Result(val placements: List<Placement>, val x: Float, val y: Float, val lineHeight: Float)
    @JvmStatic fun layout(runs: List<Run>, wrap: Double, budget: Int = 8192, cancellation: AtomicBoolean? = null): Result {
        fun checkpoint(){if(cancellation?.get()==true)throw CancellationException("MTEXT layout cancelled")}
        checkpoint();require(runs.size<=8192 && budget in 0..8192)
        var units=0;var size=1
        val snapshot=runs.map { run ->
            checkpoint();require(run.height.isFinite()&&run.height>0&&run.height<=100&&run.glyphs.size<=8192)
            val glyphs=run.glyphs.toList()
            for(glyph in glyphs){checkpoint();require(glyph.codePoint in 0..0x10ffff&&glyph.advance.isFinite())
                units+=if(glyph.codePoint>0xffff)2 else 1;require(units<=8192)}
            size+=2+glyphs.size*2;Run(run.height,glyphs)
        }
        val packet=DoubleArray(size);var p=0;packet[p++]=snapshot.size.toDouble()
        for(run in snapshot){packet[p++]=run.height.toDouble();packet[p++]=run.glyphs.size.toDouble()
            for(glyph in run.glyphs){checkpoint();packet[p++]=glyph.codePoint.toDouble();packet[p++]=glyph.advance.toDouble()}}
        val result=placeNative(packet,wrap,budget,cancellation)
        require(result.size>=4&&(result.size-4)%4==0&&(result.size-4)/4<=budget&&result[0]==1.0)
        fun metric(value:Double):Float {require(value.isFinite());val f=value.toFloat();require(f.isFinite()&&f.toDouble()==value);return f}
        fun integer(value:Double,limit:Int):Int {require(value.isFinite()&&value>=0&&value<limit&&value==value.toInt().toDouble());return value.toInt()}
        val placements=ArrayList<Placement>((result.size-4)/4)
        for(i in 4 until result.size step 4){checkpoint();val r=integer(result[i],snapshot.size);val g=integer(result[i+1],snapshot[r].glyphs.size)
            placements+=Placement(r,g,metric(result[i+2]),metric(result[i+3]))}
        checkpoint();return Result(Collections.unmodifiableList(placements),metric(result[1]),metric(result[2]),metric(result[3]))
    }
    @JvmStatic private external fun placeNative(packet:DoubleArray,wrap:Double,budget:Int,cancellation:AtomicBoolean?):DoubleArray
}
