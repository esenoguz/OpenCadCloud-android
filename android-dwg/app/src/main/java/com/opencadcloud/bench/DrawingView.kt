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

    val renderSurface: SurfaceView
        get() = vk

    internal fun clearColor() = background ?: if (light) 0xfff3f6fa.toInt() else 0xff101720.toInt()

    init {
        setBackgroundColor(clearColor())
        vk.onCameraChanged = ::cameraChanged
        addView(vk, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    internal fun grid(ink: Int, density: Float) = vk.grid(ink, density)

    fun retry() = vk.retry()

    fun scene(
        data: RenderScene,
        resetCamera: Boolean = true,
        restore: Triple<Double, Double, Float>? = null,
    ) {
        vk.scene(data, resetCamera, restore)
    }

    internal fun scene(data: RenderScene, reset: Boolean, restore: Triple<Double, Double, Float>?, early: VulkanScene?) =
        vk.scene(data, reset, restore, early)

    fun clear() {
        snapIndex = null
        vk.clear()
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
