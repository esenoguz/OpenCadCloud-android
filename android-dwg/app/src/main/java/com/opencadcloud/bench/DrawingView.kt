package com.opencadcloud.bench

import android.content.Context
import android.view.SurfaceView
import android.widget.FrameLayout

/** Stable UI contract; the retained renderer is preferred, GL preserves compatibility. */
class DrawingView(
    context: Context,
    val report: (String) -> Unit,
    val firstFrame: (RenderScene) -> Unit,
) : FrameLayout(context) {
    private var gl: GlDrawingView? = null
    private var vk: VulkanDrawingView? = null
    private var current: RenderScene? = null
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
        get() = gl?.transform ?: vk?.transform ?: DrawingTransform()

    val renderSurface: SurfaceView
        get() = gl ?: vk!!

    internal val rendererName: String
        get() = if (gl != null) "OpenGL" else "Vulkan"

    private fun clearColor() = background ?: if (light) 0xfff3f6fa.toInt() else 0xff101720.toInt()

    private fun fallback(reason: Throwable? = null) {
        if (gl != null) return
        val old = transform
        val center = old.model(old.width / 2f, old.height / 2f)
        val restore =
            if (old.width > 1 && old.height > 1) Triple(center.x, center.y, old.zoom) else null
        if (reason != null)
            android.util.Log.w(
                "OpenCadCloudRenderer",
                "Vulkan unavailable; preserving scene in OpenGL",
                reason,
            )
        vk?.let { removeView(it) }
        vk = null
        val replacement = GlDrawingView(context, report, firstFrame)
        gl = replacement
        replacement.onCameraChanged = ::cameraChanged
        replacement.setLight(light)
        replacement.setDrawingBackground(background)
        addView(replacement, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        current?.let { replacement.scene(it, false, restore) }
    }

    init {
        setBackgroundColor(clearColor())
        if (
            context.packageManager.hasSystemFeature("android.hardware.vulkan.version", 0x00401000)
        ) {
            vk = VulkanDrawingView(context, firstFrame) { fallback(it) }
            vk!!.onCameraChanged = ::cameraChanged
            addView(vk, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        } else fallback()
    }

    fun scene(
        data: RenderScene,
        resetCamera: Boolean = true,
        restore: Triple<Double, Double, Float>? = null,
    ) {
        current = data
        gl?.scene(data, resetCamera, restore) ?: vk!!.scene(data, resetCamera, restore)
    }

    fun clear() {
        current = null
        snapIndex = null
        gl?.clear() ?: vk!!.clear()
    }

    fun setLight(value: Boolean) {
        light = value
        setBackgroundColor(clearColor())
        gl?.setLight(value) ?: vk!!.setLight(value)
    }

    fun setDrawingBackground(value: Int?) {
        background = value
        setBackgroundColor(clearColor())
        gl?.setDrawingBackground(value) ?: vk!!.setDrawingBackground(value)
    }

    fun fit() {
        gl?.fit() ?: vk!!.fit()
    }

    fun requestRender() {
        gl?.requestRender() ?: vk!!.requestRender()
    }

    fun onPause() {
        gl?.onPause() ?: vk!!.onPause()
    }

    fun onResume() {
        gl?.onResume() ?: vk!!.onResume()
    }

    fun finishGesture() {
        gl?.finishGesture() ?: vk!!.finishGesture()
    }

    fun releaseMarkupCamera() {
        gl?.releaseMarkupCamera() ?: vk!!.releaseMarkupCamera()
    }

    fun markupCamera(center: MeasurePoint, x: Float, y: Float, pixelsPerUnit: Float) {
        gl?.markupCamera(center, x, y, pixelsPerUnit)
            ?: vk!!.markupCamera(center, x, y, pixelsPerUnit)
    }

    fun transformGesture(
        dx: Float,
        dy: Float,
        factor: Float,
        px: Float,
        py: Float,
        twoFinger: Boolean = false,
    ) {
        gl?.transformGesture(dx, dy, factor, px, py, twoFinger)
            ?: vk!!.transformGesture(dx, dy, factor, px, py, twoFinger)
    }
}
