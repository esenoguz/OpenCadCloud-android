package com.opencadcloud.independent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PointF
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
/** Prepared for one projection/resolution. Caller owns lifetime and thread confinement.
 * Contour callback must treat the packet as read-only and use the same projection.
 * Draws directly to the supplied Canvas: cancellation may leave a partial surface;
 * use an offscreen target if publication must be atomic. No default app route.
 */
class AndroidMtextDisplay private constructor(private val contours:FloatArray,
 private val commands:List<Command>,private val bitmaps:List<Bitmap>):AutoCloseable {
 private sealed class Command {
  class Contour(val offset:Int,val count:Int):Command()
  class Raster(val bitmap:Bitmap,val matrix:Matrix):Command()
 }
 private var closed=false
 fun draw(canvas:Canvas,cancellation:AtomicBoolean?=null,
  contour:(Canvas,FloatArray,Int,Int)->Unit){
  check(!closed){"Display is closed"}
  val paint=Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
  for(command in commands){
   if(cancellation?.get()==true)throw CancellationException("Mixed text draw cancelled")
   val saved=canvas.save()
   try {when(command){
    is Command.Contour->contour(canvas,contours,command.offset,command.count)
    is Command.Raster->canvas.drawBitmap(command.bitmap,command.matrix,paint)
   }}finally{canvas.restoreToCount(saved)}
  }
 }
 override fun close(){if(!closed){closed=true;bitmaps.forEach{it.recycle()}}}
 companion object {
  fun prepare(packet:MtextDisplayPacket,project:(MtextDisplayPacket.Point)->PointF,
   cancellation:AtomicBoolean?=null):AndroidMtextDisplay {
   fun checkpoint(){if(cancellation?.get()==true)throw CancellationException("Mixed text preparation cancelled")}
   checkpoint();val matrices=HashMap<Int,Matrix>()
   packet.draws.forEachIndexed { index,draw ->
    checkpoint()
    if(draw is MtextDisplayPacket.Draw.Raster){
     val image=packet.images[draw.image];val source=FloatArray(8);val target=FloatArray(8)
     draw.vertices.forEachIndexed { i,v ->
      val p=project(v.position);require(p.x.isFinite()&&p.y.isFinite())
      source[i*2]=(v.u*image.width).toFloat();source[i*2+1]=(v.v*image.height).toFloat()
      target[i*2]=p.x;target[i*2+1]=p.y
     }
     val matrix=Matrix();require(matrix.setPolyToPoly(source,0,target,0,4)){"Degenerate raster projection"}
     val values=FloatArray(9);matrix.getValues(values);require(values.all{it.isFinite()})
     matrices[index]=matrix
    }
   }
   val images=HashMap<Int,Bitmap>();val commands=ArrayList<Command>()
   try {
    packet.draws.forEachIndexed { index,draw ->
     checkpoint();when(draw){
      is MtextDisplayPacket.Draw.Contour->commands.add(Command.Contour(draw.offset,draw.count))
      is MtextDisplayPacket.Draw.Raster->{val image=packet.images[draw.image]
       val bitmap=images.getOrPut(draw.image){AndroidColorFontBitmap.fromRgba(image.copyRgba(),image.width,image.height,cancellation)}
       commands.add(Command.Raster(bitmap,matrices.getValue(index)))
      }
     }
    }
    checkpoint();return AndroidMtextDisplay(packet.copyContours(),commands,images.values.toList())
   }catch(t:Throwable){images.values.forEach{it.recycle()};throw t}
  }
 }
}
