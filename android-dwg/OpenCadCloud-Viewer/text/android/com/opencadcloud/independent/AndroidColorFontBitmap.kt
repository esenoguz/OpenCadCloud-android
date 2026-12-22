package com.opencadcloud.independent
import android.graphics.Bitmap
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
/** Straight RGBA8 to sRGB Android bitmap. Caller owns/recycles the result.
 * Density is disabled so raster pixels are not implicitly rescaled by Canvas.
 * Input must remain stable during conversion. No caching or view ownership.
 */
object AndroidColorFontBitmap {
 fun fromRgba(rgba: ByteArray,width: Int,height: Int,cancellation: AtomicBoolean?=null): Bitmap {
  require(width in 1..1024 && height in 1..1024 && rgba.size==width*height*4)
  fun checkpoint(){if(cancellation?.get()==true)throw CancellationException("Color bitmap cancelled")}
  checkpoint()
  val colors=IntArray(width*height)
  for(i in colors.indices){
   if(i%width==0)checkpoint()
   val p=i*4;val a=rgba[p+3].toInt() and 255
   colors[i]=if(a==0)0 else (a shl 24) or ((rgba[p].toInt() and 255) shl 16) or
    ((rgba[p+1].toInt() and 255) shl 8) or (rgba[p+2].toInt() and 255)
  }
  checkpoint()
  val bitmap=Bitmap.createBitmap(colors,width,height,Bitmap.Config.ARGB_8888)
  try {bitmap.density=Bitmap.DENSITY_NONE;checkpoint();return bitmap}
  catch(t:Throwable){bitmap.recycle();throw t}
 }
 fun render(input: FontInput,glyph: Int,width: Int,height: Int,transform: DoubleArray,
  palette: Int=0,foreground: Int=0xff000000.toInt(),samples: Int=4,
  workBudget: Long=100_000_000,cancellation: AtomicBoolean?=null): Bitmap? {
  val rgba=NativeColorFontBridge.render(input,glyph,width,height,transform,palette,foreground,samples,workBudget,cancellation)?:return null
  return fromRgba(rgba,width,height,cancellation)
 }
}
