package com.opencadcloud.independent
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.CancellationException
/** Development-only static COLR v1 RGBA bridge. No shaping or Android Bitmap.
 * Null means no COLR/CPAL or no color definition. Unsupported data throws.
 * Matrix maps font design coordinates to pixel coordinates (Y downward).
 */
object NativeColorFontBridge {
 @JvmStatic fun render(input: FontInput, glyph: Int, width: Int, height: Int,
  transform: DoubleArray, palette: Int=0, foreground: Int=0xff000000.toInt(),
  samples: Int=4, workBudget: Long=100_000_000, cancellation: AtomicBoolean?=null): ByteArray? {
  require(glyph in 0..65534 && width in 1..1024 && height in 1..1024)
  require(transform.size==12 && transform.all { it.isFinite() })
  require(palette>=0 && samples in 1..8 && workBudget in 0..1_000_000_000)
  if(cancellation?.get()==true)throw CancellationException("Color glyph cancelled")
  val result=renderNative(input.copyBytes(),glyph,palette,foreground,transform.clone(),width,height,samples,workBudget,cancellation)
  check(result==null || result.size==width*height*4) { "Invalid color glyph packet" }
  return result
 }
 @JvmStatic private external fun renderNative(input: ByteArray,glyph: Int,palette: Int,foreground: Int,
  transform: DoubleArray,width: Int,height: Int,samples: Int,workBudget: Long,cancellation: AtomicBoolean?): ByteArray?
}
