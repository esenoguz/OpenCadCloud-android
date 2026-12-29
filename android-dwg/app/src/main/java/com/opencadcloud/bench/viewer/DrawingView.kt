package com.opencadcloud.bench

import android.content.Context
import android.view.SurfaceView
import android.widget.FrameLayout

/** Stable UI contract for the Vulkan drawing surface. */
class DrawingView(
    context: Context,
    failed: (Throwable) -> Unit,
    firstFrame: (RenderScene) -> Unit,
) : FrameLayout(context) {
    private val vk = VulkanDrawingView(context, firstFrame, failed)
    internal fun layerScene(prepared: RendererController.Prepared) = vk.layerScene(prepared)
    internal fun stageLayer(scene: RenderScene, palette: IntArray) = vk.stageLayer(scene, palette)
    private val tabCover = android.widget.ImageView(context).apply {
        scaleType = android.widget.ImageView.ScaleType.FIT_XY
        visibility = GONE
    }

    internal fun hideTabFrame() {
        tabCover.visibility = GONE
        tabCover.setImageDrawable(null)
    }

    internal fun showTabFrame(frame: TabFrame?, restore: Triple<Double, Double, Float>): Boolean {
        if (frame == null || frame.pose.width != width || frame.pose.height != height ||
            !frame.pose.matchesViewport(restore) ||
            frame.light != light || frame.background != clearColor() || frame.weights != lineweights) return false
        tabCover.setImageBitmap(frame.bitmap)
        tabCover.visibility = VISIBLE
        return true
    }

    // Restoring a viewport converts between world units and floats. A subpixel change
    // from that round trip does not require another GPU readback.
    private fun DrawingTransform.sameFrame(other: DrawingTransform): Boolean =
        width == other.width && height == other.height && rotation == other.rotation &&
            kotlin.math.abs(zoom / other.zoom - 1f) * maxOf(width,height) < .25f &&
            kotlin.math.abs(panX - other.panX) * width < .5f &&
            kotlin.math.abs(panY - other.panY) * height < .5f

    // Copy only the Vulkan surface, never menus, notifications or the rest of the screen.
    internal fun rememberTabFrame(entry: PreviewSlot) {
        val pose = transform
        if (!isShown || pose.width != width || pose.height != height || width < 2 || height < 2) return
        val old = entry.frame
        if (old != null && old.pose.sameFrame(pose) && old.background == clearColor() &&
            old.light == light && old.weights == lineweights) return
        entry.frame = null
        val scale = minOf(1.0, kotlin.math.sqrt(2_000_000.0 / (width.toDouble()*height)))
        try {
            val image = android.graphics.Bitmap.createBitmap((width*scale).toInt(), (height*scale).toInt(),
                android.graphics.Bitmap.Config.ARGB_8888)
            val frame = TabFrame(image,pose,clearColor(),light,lineweights)
            android.view.PixelCopy.request(vk, image, { result ->
                if (result == android.view.PixelCopy.SUCCESS) entry.frame = frame
            }, handler)
        } catch (_: IllegalArgumentException) {
            // The surface may have been detached by a configuration change.
        } catch (_: OutOfMemoryError) {
            // A preview is optional.
        }
    }

    private val weightState = androidx.compose.runtime.mutableStateOf(true)
    var lineweights: Boolean
        get() = weightState.value
        set(value) {
            weightState.value = value
            vk.setLineweights(value)
        }

    private var light = false
    private var background: Int? = null
    var snapIndex: SnapIndex? = null
    var onCameraChanged: (() -> Unit)? = null
    var onBackgroundCameraChanged: (() -> Unit)? = null

    private fun cameraChanged() {
        onCameraChanged?.invoke()
        onBackgroundCameraChanged?.invoke()
    }

    val transform: DrawingTransform
        get() = vk.transform

    internal var viewportBeforeNote: DrawingTransform? = null

    val renderSurface: SurfaceView
        get() = vk

    internal fun clearColor() = background ?: if (light) 0xfff3f6fa.toInt() else 0xff101720.toInt()

    init {
        setBackgroundColor(clearColor())
        vk.onCameraChanged = ::cameraChanged
        addView(vk, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(tabCover, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    internal fun grid(ink: Int, density: Float) = vk.grid(ink, density)

    fun retry() = vk.retry()
    internal fun prepareDevice(forLayer: Boolean = false) = vk.prepareDevice(forLayer)

    fun scene(
        data: RenderScene,
        resetCamera: Boolean = true,
        restore: Triple<Double, Double, Float>? = null,
    ) {
        vk.scene(data, resetCamera, restore)
    }

    internal fun scene(data: RenderScene, reset: Boolean, restore: Triple<Double, Double, Float>?,
                       early: VulkanScene?, source: PreviewSource?) =
        vk.scene(data, reset, restore, early, source)

    internal fun releaseInactiveTab() = vk.releaseInactiveTab()

    fun clear(keepFrame: Boolean = false) {
        hideTabFrame()
        snapIndex = null
        vk.clear(keepFrame)
    }

    fun setLight(value: Boolean) {
        light = value
        setBackgroundColor(clearColor())
        vk.setLight(value)
    }

    fun setDrawingBackground(value: Int?) {
        background = value
        setBackgroundColor(clearColor())
        vk.setDrawingBackground(value)
    }

    fun fit() {
        vk.fit()
    }

    fun requestRender() {
        vk.requestRender()
    }

    fun onPause() {
        vk.onPause()
    }

    fun onResume() {
        vk.onResume()
    }

    fun finishGesture() {
        vk.finishGesture()
    }

    fun releaseMarkupCamera() {
        vk.releaseMarkupCamera()
    }

    internal var onTableDoubleTap: ((Float, Float) -> Unit)?
        get() = vk.onTableDoubleTap
        set(value) { vk.onTableDoubleTap = value }

    internal var onPhotoTap: ((Float, Float) -> Boolean)?
        get() = vk.onPhotoTap
        set(value) { vk.onPhotoTap = value }

    internal var onPinTap: ((Float, Float) -> Unit)?
        get() = vk.onPinTap
        set(value) { vk.onPinTap = value }

    internal var onMarkupHold: ((Float, Float) -> Unit)?
        get() = vk.onMarkupHold
        set(value) { vk.onMarkupHold = value }

    internal fun setMarkup(notes: List<MarkupDraft>, stroke: Float, hiddenHandle: String? = null) =
        vk.setMarkup(notes, stroke, hiddenHandle)

    fun markupCamera(center: MeasurePoint, x: Float, y: Float, pixelsPerUnit: Float) {
        vk.markupCamera(center, x, y, pixelsPerUnit)
    }

    fun transformGesture(
        dx: Float,
        dy: Float,
        factor: Float,
        px: Float,
        py: Float,
        twoFinger: Boolean = false,
    ) {
        vk.transformGesture(dx, dy, factor, px, py, twoFinger)
    }
}
