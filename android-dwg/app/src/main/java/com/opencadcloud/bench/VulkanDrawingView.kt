package com.opencadcloud.bench

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.view.*
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.util.concurrent.CountDownLatch
import kotlin.math.*

/** All native resources and camera operations belong to one renderer queue. */
internal class VulkanDrawingView(
    context: Context,
    private val firstFrame: (RenderScene) -> Unit,
    private val failed: (Throwable) -> Unit,
) : SurfaceView(context), SurfaceHolder.Callback {
    private val thread = HandlerThread("CAD-Vulkan").apply { start() }
    private val worker = Handler(thread.looper)
    private var handle = 0L
    private var source: RenderScene? = null
    private var prepared: VulkanScene? = null
    private var loaded: RenderScene? = null
    private var nativeSurface: Surface? = null
    private var paused = false
    @Volatile private var dead = false
    @Volatile private var broken = false
    @Volatile private var revision = 0L
    private var first = false
    private var widthPx = 1
    private var heightPx = 1
    private var light = false
    private var background: Int? = null
    private var styleDirty = true
    private val camera = Viewport()

    private data class Focus(
        val center: MeasurePoint,
        val x: Float,
        val y: Float,
        val scale: Float,
    )

    private var focus: Focus? = null
    var transform by mutableStateOf(DrawingTransform())
        private set

    var onCameraChanged: (() -> Unit)? = null

    private fun enqueue(action: () -> Unit) {
        worker.post {
            if (!dead && !broken)
                try {
                    action()
                } catch (e: Exception) {
                    fail(e)
                } catch (e: LinkageError) {
                    fail(e)
                } catch (e: OutOfMemoryError) {
                    fail(e)
                }
        }
    }

    private fun fail(e: Throwable) {
        if (broken) return
        broken = true
        destroyNative()
        post { failed(e) }
    }

    private fun destroyNative() {
        if (handle != 0L) {
            VulkanNative.destroy(handle)
            handle = 0
        }
        loaded = null
    }

    private val render = Runnable { enqueue { draw() } }

    fun requestRender() {
        worker.removeCallbacks(render)
        worker.post(render)
    }

    private fun draw() {
        val generation = revision
        val s = source ?: return
        val surface = nativeSurface ?: return
        if (paused || !surface.isValid) return
        if (loaded !== s || handle == 0L) {
            destroyNative()
            val data = prepared ?: VulkanScene(s).also { prepared = it }
            handle =
                VulkanNative.create(
                    surface,
                    data.buffers.toTypedArray(),
                    data.sizes,
                    data.records,
                    data.models,
                    data.pixels,
                    data.images,
                    GpuPages.memoryBudget(context).toLong(),
                )
            loaded = s
            styleDirty = true
        }
        if (styleDirty) {
            val color = background ?: if (light) 0xfff3f6fa.toInt() else 0xff101720.toInt()
            VulkanNative.style(
                handle,
                color,
                if (background != null) android.graphics.Color.luminance(color) > .5f else light,
            )
            styleDirty = false
        }
        val aspect = widthPx.toFloat() / heightPx
        val sx = camera.zoom / maxOf(1f, aspect)
        if (
            !VulkanNative.draw(
                handle,
                sx,
                sx * aspect,
                camera.x,
                camera.y,
                RenderScene.level(widthPx * sx / 2 * abs(s.rootMatrix[0])),
            )
        ) {
            worker.removeCallbacks(render)
            worker.postDelayed(render, 4)
            return
        }
        val next = DrawingTransform(widthPx, heightPx, camera.zoom, camera.x, camera.y)
        val notify = first
        first = false
        post {
            if (!dead && !broken && generation == revision) {
                if (transform != next) {
                    transform = next
                    onCameraChanged?.invoke()
                }
                if (notify) firstFrame(s)
            }
        }
    }

    fun scene(data: RenderScene, reset: Boolean, restore: Triple<Double, Double, Float>?) {
        revision++
        visibility = VISIBLE
        enqueue {
            source = data
            prepared = null
            first = true
            if (restore != null) {
                focus = null
                val (x, y, z) = restore
                val sx = z / maxOf(1f, widthPx.toFloat() / heightPx)
                camera.set(z, (-x * sx).toFloat(), (-y * sx * widthPx / heightPx).toFloat())
            } else if (reset) {
                focus = null
                camera.fit()
            }
            requestRender()
        }
    }

    fun clear() {
        revision++
        enqueue {
            source = null
            prepared = null
            focus = null
            first = false
            destroyNative()
        }
        visibility = INVISIBLE
    }

    fun setLight(value: Boolean) {
        enqueue {
            light = value
            styleDirty = true
            requestRender()
        }
    }

    fun setDrawingBackground(value: Int?) {
        enqueue {
            background = value
            styleDirty = true
            requestRender()
        }
    }

    fun fit() {
        enqueue {
            focus = null
            camera.fit()
            requestRender()
        }
    }

    fun transformGesture(
        dx: Float,
        dy: Float,
        factor: Float,
        px: Float,
        py: Float,
        twoFinger: Boolean = false,
    ) {
        enqueue {
            focus = null
            camera.scale(factor.pow(1.5f), px * 2 / widthPx - 1, 1 - py * 2 / heightPx)
            val gain = if (twoFinger) 1.5f else 1f
            camera.pan(dx * gain * 2 / widthPx, -dy * gain * 2 / heightPx)
            requestRender()
        }
    }

    fun finishGesture() = requestRender()

    fun markupCamera(center: MeasurePoint, x: Float, y: Float, pixelsPerUnit: Float) {
        enqueue {
            focus = Focus(center, x, y, pixelsPerUnit)
            applyFocus()
            requestRender()
        }
    }

    fun releaseMarkupCamera() {
        enqueue { focus = null }
    }

    private fun applyFocus() {
        val f = focus ?: return
        camera.set(
            2 * f.scale / minOf(widthPx, heightPx),
            (2 * f.x / widthPx - 1 - f.center.x * 2 * f.scale / widthPx).toFloat(),
            (1 - 2 * f.y / heightPx - f.center.y * 2 * f.scale / heightPx).toFloat(),
        )
    }

    fun onPause() {
        enqueue {
            paused = true
            destroyNative()
        }
    }

    fun onResume() {
        enqueue {
            paused = false
            requestRender()
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {}

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        enqueue {
            val old = DrawingTransform(widthPx, heightPx, camera.zoom, camera.x, camera.y)
            val anchor = old.screen(MeasurePoint(0.0, 0.0))
            val retained =
                if (widthPx > 1 && heightPx > 1 && focus == null)
                    Focus(
                        MeasurePoint(0.0, 0.0),
                        anchor.x.toFloat(),
                        anchor.y.toFloat(),
                        camera.zoom * minOf(widthPx, heightPx) / 2,
                    )
                else null
            if (handle != 0L && !VulkanNative.resize(handle)) destroyNative()
            nativeSurface = holder.surface
            widthPx = width
            heightPx = height
            if (retained != null) focus = retained
            applyFocus()
            if (retained != null) focus = null
            requestRender()
        }
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        // Android owns the surface after this callback; release its swapchain first.
        val done = CountDownLatch(1)
        if (
            worker.post {
                try {
                    nativeSurface = null
                    destroyNative()
                } finally {
                    done.countDown()
                }
            }
        ) {
            done.await()
        }
    }

    private val memoryCallbacks = object : android.content.ComponentCallbacks2 {
        override fun onConfigurationChanged(configuration: android.content.res.Configuration) {}
        override fun onLowMemory() = enqueue {
            prepared = null
            if (paused || nativeSurface == null) destroyNative()
            else fail(IllegalStateException("Memory pressure: use bounded paged renderer"))
        }
        override fun onTrimMemory(level: Int) {
            if (level == android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) onLowMemory()
            else if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) enqueue {
                // CPU preparation can be reconstructed from the immutable scene; keep visible GPU geometry.
                prepared = null
                if (paused) destroyNative()
            }
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        context.applicationContext.registerComponentCallbacks(memoryCallbacks)
    }

    override fun onDetachedFromWindow() {
        context.applicationContext.unregisterComponentCallbacks(memoryCallbacks)
        super.onDetachedFromWindow()
        worker.post {
            dead = true
            destroyNative()
            prepared = null
            source = null
            thread.quitSafely()
        }
    }

    private var x = 0f
    private var y = 0f
    private var pinchX = 0f
    private var pinchY = 0f
    private val pinch =
        ScaleGestureDetector(
            context,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScaleBegin(d: ScaleGestureDetector): Boolean {
                    pinchX = d.focusX
                    pinchY = d.focusY
                    return true
                }

                override fun onScale(d: ScaleGestureDetector): Boolean {
                    transformGesture(
                        d.focusX - pinchX,
                        d.focusY - pinchY,
                        d.scaleFactor,
                        pinchX,
                        pinchY,
                        true,
                    )
                    pinchX = d.focusX
                    pinchY = d.focusY
                    return true
                }
            },
        )
    private val taps =
        GestureDetector(
            context,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onDown(e: MotionEvent) = true

                override fun onDoubleTap(e: MotionEvent): Boolean {
                    scaleAt(2f, e.x, e.y)
                    return true
                }
            },
        )

    private fun scaleAt(factor: Float, x: Float, y: Float) {
        enqueue {
            focus = null
            camera.scale(factor, x * 2 / widthPx - 1, 1 - y * 2 / heightPx)
            requestRender()
        }
    }

    override fun onGenericMotionEvent(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_SCROLL) {
            scaleAt(
                exp(e.getAxisValue(MotionEvent.AXIS_VSCROLL).coerceIn(-10f, 10f) * .32f),
                e.x,
                e.y,
            )
            return true
        }
        return super.onGenericMotionEvent(e)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        parent?.requestDisallowInterceptTouchEvent(true)
        taps.onTouchEvent(e)
        pinch.onTouchEvent(e)
        if (e.actionMasked == MotionEvent.ACTION_MOVE && !pinch.isInProgress && e.pointerCount == 1)
            transformGesture(e.x - x, e.y - y, 1f, e.x, e.y)
        val at = if (e.actionMasked == MotionEvent.ACTION_POINTER_UP && e.actionIndex == 0) 1 else 0
        x = e.getX(at)
        y = e.getY(at)
        if (e.actionMasked == MotionEvent.ACTION_UP) performClick()
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    init {
        visibility = INVISIBLE
        holder.addCallback(this)
    }
}
