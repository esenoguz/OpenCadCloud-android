package com.opencadcloud.bench

import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

/** GL-thread owner for one completely prepared viewport. Caller must publish a
 * render target only after draw succeeds; cancellation may leave that target partial. */
internal class ProjectedMtextBatch(private val scene: MtextSceneAdapter.ProjectedScene) {
    private val images=EmbeddedImageBatch(scene.images,filtered=true)
    private var closed=false
    fun draw(renderer: PacketRenderer,bounds: DoubleArray,width: Int,height: Int,
        light: Float,cancellation: AtomicBoolean? = null): Boolean {
        check(!closed)
        require(scene.matches(bounds,width,height)){"Projected text viewport changed"}
        fun checkpoint(){if(cancellation?.get()==true)throw CancellationException("Text draw cancelled")}
        checkpoint()
        for(draw in scene.draws){
            checkpoint()
            when(draw){
                is MtextSceneAdapter.ProjectedScene.Draw.Fill -> if(!renderer.drawProjectedFill(draw.vertices,light))return false
                is MtextSceneAdapter.ProjectedScene.Draw.Raster -> images.drawImage(draw.image,1f,1f,0f,0f)
            }
        }
        checkpoint();return true
    }
    fun close(delete: Boolean = true){if(!closed){images.close(delete);closed=true}}
}
