package com.opencadcloud.independent
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Collections
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
/** Owned CGTX v1/v2 snapshot; v2 contours retain binary64 coordinates. */
class MtextDisplayPacket private constructor(private val contourData:FloatArray?,private val preciseData:DoubleArray?,
 images:List<Image>,draws:List<Draw>,val bounds:Bounds?,val version:Int){
 data class Point(val x:Double,val y:Double,val z:Double)
 data class Bounds(val min:Point,val max:Point)
 data class Vertex(val position:Point,val u:Double,val v:Double)
 class Image internal constructor(val width:Int,val height:Int,private val rgba:ByteArray){fun copyRgba()=rgba.clone()}
 sealed class Draw {
  data class Contour(val offset:Int,val count:Int):Draw()
  class Raster internal constructor(val image:Int,vertices:List<Vertex>):Draw(){val vertices:List<Vertex> = Collections.unmodifiableList(vertices.toList())}
 }
 val images:List<Image> = Collections.unmodifiableList(images.toList())
 val draws:List<Draw> = Collections.unmodifiableList(draws.toList())
 fun copyContours():FloatArray=contourData?.clone() ?: FloatArray(preciseData!!.size){i->
  preciseData[i].toFloat().also{require(it.isFinite()&&it.toDouble()==preciseData[i]){"CGTX v2 contour loses precision in float transport"}}}
 fun copyPreciseContours():DoubleArray=preciseData?.clone() ?: DoubleArray(contourData!!.size){contourData[it].toDouble()}
 companion object {
  fun decode(input:ByteArray,cancellation:AtomicBoolean?=null):MtextDisplayPacket {
   fun checkpoint(){if(cancellation?.get()==true)throw CancellationException("MTEXT display cancelled")}
   checkpoint();require(input.size in 24..64*1024*1024)
   val b=ByteBuffer.wrap(input.clone()).order(ByteOrder.LITTLE_ENDIAN)
   fun need(n:Int){require(n>=0&&n<=b.remaining()){ "Truncated MTEXT display" }}
   fun integer():Int{need(4);return b.int.also{require(it>=0)}}
   fun real():Double{need(8);return b.double.also{require(it.isFinite())}}
   fun point()=Point(real(),real(),real())
   require(integer()==0x58544743);val version=integer();require(version==1||version==2)
   val floats=integer();val imageCount=integer();val drawCount=integer();val hasBounds=integer()
   require(floats in 4..6000004&&(floats-4)%6==0&&imageCount<=8192&&drawCount<=8192&&hasBounds<=1)
   val bounds=if(hasBounds==1)Bounds(point(),point()) else null
   need(floats*if(version==1)4 else 8)
   val contours=if(version==1)FloatArray(floats){checkpoint();b.float.also{require(it.isFinite())}}else null
   val precise=if(version==2)DoubleArray(floats){checkpoint();real()}else null
   fun contour(index:Int)=precise?.get(index) ?: contours!![index].toDouble()
   for(i in 4 until floats step 6){val color=contour(i+4);val flag=contour(i+5)
    require(color in -16777216.0..256.0&&color.toInt().toDouble()==color);require(flag==0.0||flag==1.0)}
   var pixelCount=0
   val images=ArrayList<Image>()
   repeat(imageCount){
    checkpoint();val w=integer();val h=integer();val bytes=integer()
    require(w in 1..1024&&h in 1..1024&&bytes==w*h*4&&w*h<=4194304-pixelCount)
    pixelCount+=w*h;need(bytes);val rgba=ByteArray(bytes);b.get(rgba);images.add(Image(w,h,rgba))
   }
   val draws=ArrayList<Draw>();var observed:Bounds?=null;var edges=0
   fun include(p:Point){val old=observed;observed=if(old==null)Bounds(p,p) else Bounds(
    Point(minOf(old.min.x,p.x),minOf(old.min.y,p.y),minOf(old.min.z,p.z)),
    Point(maxOf(old.max.x,p.x),maxOf(old.max.y,p.y),maxOf(old.max.z,p.z)))}
   repeat(drawCount){
    checkpoint();when(integer()){
     0->{val offset=integer();val count=integer()
      require(offset>=4&&(offset-4)%6==0&&offset<=floats&&count>0&&count<=(floats-offset)/6&&count<=1000000-edges);edges+=count
      repeat(count){checkpoint();val p=offset+it*6;include(Point(contour(p),contour(p+1),0.0));include(Point(contour(p+2),contour(p+3),0.0))}
      draws.add(Draw.Contour(offset,count))
     }
     1->{val image=integer();require(image<images.size);val vertices=ArrayList<Vertex>()
      repeat(4){checkpoint();val p=point();val u=real();val v=real();require(u in 0.0..1.0&&v in 0.0..1.0);include(p);vertices.add(Vertex(p,u,v))};draws.add(Draw.Raster(image,vertices))
     }
     else->throw IllegalArgumentException("Unknown MTEXT draw")
    }
   }
   fun same(a:Point,c:Point)=a.x==c.x&&a.y==c.y&&a.z==c.z
   require((bounds==null&&observed==null)||(bounds!=null&&observed!=null&&same(bounds.min,observed!!.min)&&same(bounds.max,observed!!.max)))
   require(!b.hasRemaining());checkpoint();return MtextDisplayPacket(contours,precise,images,draws,bounds,version)
  }
 }
}
