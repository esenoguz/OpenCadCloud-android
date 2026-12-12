package com.opencadcloud.bench

import android.content.Context
import android.opengl.GLES20.*
import android.opengl.GLSurfaceView
import android.os.SystemClock
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.pow

class GlDrawingView(
    context: Context,
    val report: (String) -> Unit,
    val firstFrame: (RenderScene) -> Unit,
) : GLSurfaceView(context), GLSurfaceView.Renderer {
    var snapIndex: SnapIndex? = null
    private var lightTheme = 0f
    private var customBackground: Int? = null

    fun setDrawingBackground(color: Int?) {
        queueEvent {
            customBackground = color
            invalidateImages()
        }
        requestRender()
    }

    fun setLight(light: Boolean) {
        queueEvent {
            lightTheme = if (light) 1f else 0f
            invalidateImages()
        }
        requestRender()
    }

    private val gpuBudget = GpuPages.memoryBudget(context)
    private var embeddedImages: EmbeddedImageBatch? = null
    private val gpuPages = GpuPages(gpuBudget)
    private val gestureFrame = GestureFrame()
    private val packetRenderer = PacketRenderer(gpuPages)
    private val canonicalTextRenderer = CanonicalMtextRenderer(packetRenderer)
    private var canonicalText: MtextSceneAdapter.CanonicalScene? = null
    private var canonicalSourceCoordinates = false
    private var tileCache: SceneTileCache? = null
    private var preparedScene: ScenePackets? = null
    @Volatile private var preparationGeneration = 0
    private var preparationThread: Thread? = null
    internal var benchmarkBaselineRegions = false
        set(value) {
            check(BuildConfig.DEBUG)
            field = value
        }

    internal val benchmarkGpuUploading
        get() = gpuPages.uploading

    internal fun benchmarkReloadScene() {
        check(BuildConfig.DEBUG)
        queueEvent { pending = saved }
        requestRender()
    }

    internal val benchmarkDrawKinds
        get() = gpuPages.drawKinds

    internal val benchmarkAllocationMs
        get() = gpuPages.allocationNanos / 1e6

    internal var benchmarkCpuMs = 0.0
    internal var benchmarkGpuWaitMs = 0.0
    internal val benchmarkCameraState
        get() = Triple(camera.zoom, camera.x, camera.y)

    internal var benchmarkVectorOnly = false
        set(value) {
            check(BuildConfig.DEBUG)
            field = value
        }

    internal var benchmarkPreviousRender = false
        set(value) {
            check(BuildConfig.DEBUG)
            field = value
        }

    internal val benchmarkExactReady
        get() = tileCache?.exactReady ?: true

    internal fun benchmarkCamera(z: Float, x: Float, y: Float) {
        check(BuildConfig.DEBUG)
        queueEvent {
            camera.set(z, x, y)
            activeUntil = 0
        }
        requestRender()
    }

    internal val benchmarkCacheReady
        get() = tileCache?.cacheReady ?: false

    internal val benchmarkTilesReady
        get() = tileCache?.completedTiles ?: 0

    private fun invalidateImages() {
        gestureFrame.invalidate()
        tileCache?.invalidate()
    }

    private fun preparePackets(scene: RenderScene) {
        val generation = ++preparationGeneration
        preparationThread?.interrupt()
        preparedScene = null
        preparationThread =
            Thread(
                    {
                        try {
                            // A render accelerator is optional; never expand an unbounded instance
                            // set.
                            if (scene.blocks.placements.size > 250_000) return@Thread
                            val packets =
                                ScenePackets(scene) {
                                    generation != preparationGeneration ||
                                        Thread.currentThread().isInterrupted
                                }
                            queueEvent {
                                if (
                                    generation == preparationGeneration &&
                                        saved === scene &&
                                        cacheScene
                                ) {
                                    preparedScene = packets
                                    gpuPages.prepareShared(packets) { requestRender() }
                                    tileCache?.close()
                                    packetRenderer.close()
                                    tileCache = SceneTileCache(packetRenderer, packets)
                                    android.util.Log.i(
                                        "OpenCadCloudTiles",
                                        "batchBytes=${packets.batchBytes} commands=${packets.batchedCommands} packets=${packets.fills.size}",
                                    )
                                    requestRender()
                                }
                            }
                        } catch (_: InterruptedException) {} catch (_: OutOfMemoryError) {
                            android.util.Log.w(
                                "OpenCadCloudTiles",
                                "Packet budget unavailable; direct rendering retained",
                            )
                        }
                    },
                    "CAD-scene-packets",
                )
                .apply {
                    priority = Thread.MIN_PRIORITY
                    start()
                }
    }

    internal var benchmarkLegacyRender = false
        set(value) {
            check(BuildConfig.DEBUG)
            field = value
            gpuPages.protectTouched = !value
        }

    private var cacheScene = false
    private var sceneCoverage = FrameCoverage(0f, 0f, 0f, 0f)
    private var fillCount = 0
    private var positionAttribute = 0
    private var colorAttribute = 0
    private var lightUniform = 0
    private var scaleUniform = 0
    private var panUniform = 0
    private val instancing =
        context
            .getSystemService(android.app.ActivityManager::class.java)
            .deviceConfigurationInfo
            .reqGlEsVersion >= 0x30000
    private var instanceVbo = 0
    private var instanceUniform = 0
    private var instanceAttributes = IntArray(3)
    private val instanceData =
        ByteBuffer.allocateDirect(1024 * 24).order(ByteOrder.nativeOrder()).asFloatBuffer()
    private var modelUniform = 0
    private val identity = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
    private var program = 0
    private var count = 0
    @Volatile private var w = 1
    @Volatile private var h = 1
    private val camera = Viewport()
    @Volatile
    var transform = DrawingTransform()
        private set

    var onCameraChanged: (() -> Unit)? = null

    private data class PixelCamera(
        val center: MeasurePoint,
        val x: Float,
        val y: Float,
        val scale: Float,
    )

    private var markupCamera: PixelCamera? = null

    /** Absolute pixel mapping avoids cumulative gesture zoom during IME resize. */
    fun markupCamera(center: MeasurePoint, x: Float, y: Float, pixelsPerUnit: Float) {
        queueEvent {
            markupCamera = PixelCamera(center, x, y, pixelsPerUnit)
            applyMarkupCamera()
            activeUntil = SystemClock.elapsedRealtimeNanos() + 100_000_000
        }
        requestRender()
    }

    fun releaseMarkupCamera() {
        queueEvent { markupCamera = null }
    }

    private fun applyMarkupCamera() {
        val c = markupCamera ?: return
        val scale = c.scale.coerceIn(.01f * minOf(w, h), 10000f * minOf(w, h))
        camera.set(
            2f * scale / minOf(w, h),
            (2 * c.x / w - 1 - c.center.x * 2 * scale / w).toFloat(),
            (1 - 2 * c.y / h - c.center.y * 2 * scale / h).toFloat(),
        )
    }

    private var focusX = .5f
    private var focusY = .5f
    private var lastInputAt = 0L
    @Volatile private var rendererThread: Thread? = null
    private val renderPosted = java.util.concurrent.atomic.AtomicBoolean(false)
    private val renderCallback =
        android.view.Choreographer.FrameCallback {
            renderPosted.set(false)
            if (isAttachedToWindow) super.requestRender()
        }

    /** One frame request per display pulse, independent of input and cache-worker frequency. */
    override fun requestRender() {
        // eglSwapBuffers already paces the GL loop. Deferring its continuation to a UI
        // callback can miss the next deadline and unnecessarily halve frame delivery.
        if (Thread.currentThread() === rendererThread) {
            super.requestRender()
            return
        }
        if (renderPosted.compareAndSet(false, true))
            post {
                if (isAttachedToWindow)
                    android.view.Choreographer.getInstance().postFrameCallback(renderCallback)
                else renderPosted.set(false)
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
        val gain = if (twoFinger) 1.5f else 1f
        val inputAt = SystemClock.elapsedRealtimeNanos()
        // Keep input operations in the same queue as fit, restore and edit-camera commands.
        // Only render requests are coalesced; no motion or zoom-clamp boundary is discarded.
        queueEvent {
            android.os.Trace.beginSection("CG apply input")
            markupCamera = null
            camera.scale(factor.pow(1.5f), px * 2f / w - 1f, 1f - py * 2f / h)
            camera.pan(dx * gain * 2f / w, -dy * gain * 2f / h)
            focusX = px / w
            focusY = py / h
            lastInputAt = inputAt
            activeUntil = SystemClock.elapsedRealtimeNanos() + 150_000_000
            android.os.Trace.endSection()
        }
        requestRender()
    }

    fun finishGesture() {
        queueEvent { activeUntil = 0 }
        requestRender()
    }

    private val memoryCallbacks =
        object : android.content.ComponentCallbacks2 {
            override fun onConfigurationChanged(c: android.content.res.Configuration) {}

            override fun onLowMemory() {
                queueEvent {
                    canonicalTextRenderer.trim()
                    gpuPages.trimMemory()
                    gestureFrame.close()
                    tileCache?.close()
                    tileCache = null
                    packetRenderer.close()
                    preparationGeneration++
                    preparationThread?.interrupt()
                    preparedScene = null
                    cacheScene = false
                }
                requestRender()
            }

            override fun onTrimMemory(level: Int) {
                if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW)
                    onLowMemory()
            }
        }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        context.registerComponentCallbacks(memoryCallbacks)
    }

    override fun onDetachedFromWindow() {
        gpuPages.cancelBackground()
        preparationGeneration++
        preparationThread?.interrupt()
        context.unregisterComponentCallbacks(memoryCallbacks)
        android.view.Choreographer.getInstance().removeFrameCallback(renderCallback)
        renderPosted.set(false)
        super.onDetachedFromWindow()
    }

    private var x = 0f
    private var y = 0f
    private var first = false
    private var lastFrame = 0L
    private val intervals = ArrayList<Double>()
    private var activeUntil = 0L
    private var visibleSegments = 0
    private var renderLevel = 0
    private var gestureStart = 0L
    private var pending: RenderScene? = null
    private var saved: RenderScene? = null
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

    private fun scaleAt(factor: Float, px: Float, py: Float) {
        val ax = px * 2f / w - 1f
        val ay = 1f - py * 2f / h
        queueEvent { camera.scale(factor, ax, ay) }
        requestRender()
    }

    override fun onGenericMotionEvent(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_SCROLL) {
            val delta = e.getAxisValue(MotionEvent.AXIS_VSCROLL)
            if (delta != 0f) {
                scaleAt(kotlin.math.exp(delta.coerceIn(-10f, 10f) * .32f), e.x, e.y)
                return true
            }
        }
        return super.onGenericMotionEvent(e)
    }

    init {
        setEGLContextClientVersion(if (instancing) 3 else 2)
        setRenderer(this)
        renderMode = RENDERMODE_WHEN_DIRTY
        preserveEGLContextOnPause = true
    }

    fun scene(
        data: RenderScene,
        resetCamera: Boolean = true,
        restore: Triple<Double, Double, Float>? = null,
    ) = installScene(data, resetCamera, restore, null)

    /** Independent text-only entry. By default coordinates use the normalized
     * model frame; sourceCoordinates selects native fit from source bounds.
     * Full DWG ordering and inverse picking/editing transforms remain separate. */
    internal fun canonicalTextScene(text: MtextSceneAdapter.CanonicalScene, resetCamera: Boolean = true,
        sourceCoordinates: Boolean = false) {
        require(!sourceCoordinates||text.bounds!=null){"Source-coordinate text requires bounds"}
        snapIndex=null
        installScene(RenderScene(ByteBuffer.allocateDirect(0),List(3){emptyList()}),resetCamera,null,text,sourceCoordinates)
    }

    private fun installScene(data: RenderScene,resetCamera: Boolean,
        restore: Triple<Double,Double,Float>?,text: MtextSceneAdapter.CanonicalScene?,sourceCoordinates: Boolean = false) {
        queueEvent {
            canonicalTextRenderer.setScene(text)
            canonicalText=text
            canonicalSourceCoordinates=sourceCoordinates
            if(text!=null){
                preparationGeneration++
                preparationThread?.interrupt()
                preparedScene=null
            }
            pending = data
            saved = data
            if (restore != null) {
                markupCamera = null
                val (cx, cy, z) = restore
                val sx = z / kotlin.math.max(1f, w.toFloat() / h)
                camera.set(z, (-cx * sx).toFloat(), (-cy * sx * w / h).toFloat())
            } else if (resetCamera) camera.fit()
            first = true
        }
        requestRender()
    }

    fun clear() {
        snapIndex = null
        queueEvent {
            pending = null
            saved = null
            canonicalTextRenderer.clear()
            canonicalText=null
            canonicalSourceCoordinates=false
            count = 0
            fillCount = 0
            first = false
            embeddedImages?.close()
            embeddedImages = null
            gpuPages.reset()
            gestureFrame.close()
            tileCache?.close()
            tileCache = null
            packetRenderer.close()
            preparedScene = null
            preparationGeneration++
            preparationThread?.interrupt()
        }
        requestRender()
    }

    fun fit() {
        queueEvent { camera.fit() }
        requestRender()
    }

    private fun shader(type: Int, src: String): Int {
        val s = glCreateShader(type)
        glShaderSource(s, src)
        glCompileShader(s)
        return s
    }

    override fun onSurfaceCreated(g: GL10?, c: EGLConfig?) {
        val vs =
            shader(
                GL_VERTEX_SHADER,
                "attribute vec2 p; attribute vec4 color; varying vec4 tint; attribute vec2 ma; attribute vec2 mb; attribute vec2 mt; uniform float instanced; uniform mat3 model; uniform vec2 scale; uniform vec2 pan; uniform float light; void main(){ tint=vec4(mod(floor(color.a*255.0+0.5),2.0)<0.5?mix(vec3(1.0),vec3(0.12),light):color.rgb,1.0); gl_Position=vec4(mix((model*vec3(p,1.0)).xy,ma*p.x+mb*p.y+mt,instanced)*scale+pan,0.0,1.0); }",
            )
        val fs =
            shader(
                GL_FRAGMENT_SHADER,
                "precision mediump float; varying vec4 tint; void main(){gl_FragColor=tint;}",
            )
        program = glCreateProgram()
        glAttachShader(program, vs)
        glAttachShader(program, fs)
        glLinkProgram(program)
        glDeleteShader(vs)
        glDeleteShader(fs)
        positionAttribute = glGetAttribLocation(program, "p")
        colorAttribute = glGetAttribLocation(program, "color")
        instanceUniform = glGetUniformLocation(program, "instanced")
        instanceAttributes =
            intArrayOf(
                glGetAttribLocation(program, "ma"),
                glGetAttribLocation(program, "mb"),
                glGetAttribLocation(program, "mt"),
            )
        if (instancing) {
            val id = IntArray(1)
            glGenBuffers(1, id, 0)
            instanceVbo = id[0]
        }
        modelUniform = glGetUniformLocation(program, "model")
        lightUniform = glGetUniformLocation(program, "light")
        scaleUniform = glGetUniformLocation(program, "scale")
        panUniform = glGetUniformLocation(program, "pan")
        embeddedImages?.close(false)
        embeddedImages = null
        canonicalTextRenderer.releaseGpu(false)
        gpuPages.reset(false)
        gestureFrame.close(false)
        tileCache?.close(false)
        tileCache = null
        packetRenderer.close(false)
        pending = saved
    }

    override fun onSurfaceChanged(g: GL10?, width: Int, height: Int) {
        // Preserve the pixel mapping when the IME changes the surface size.
        val previous = transform
        val anchor = previous.screen(MeasurePoint(0.0, 0.0))
        val retained =
            if (w > 1 && h > 1 && markupCamera == null)
                PixelCamera(
                    MeasurePoint(0.0, 0.0),
                    anchor.x.toFloat(),
                    anchor.y.toFloat(),
                    previous.zoom * minOf(w, h) / 2,
                )
            else null
        w = width
        h = height
        invalidateImages()
        if (retained != null) markupCamera = retained
        applyMarkupCamera()
        if (retained != null) markupCamera = null
        glViewport(0, 0, w, h)
    }

    internal var frameProbe: ((Double, Int, Long, Long, Boolean) -> Unit)? = null

    private var lastRenderedZoom = Float.NaN

    override fun onDrawFrame(g: GL10?) {
        rendererThread = Thread.currentThread()
        android.os.Trace.beginSection("CG render")
        if (lastInputAt != 0L)
            android.os.Trace.setCounter(
                "CG input age us",
                (SystemClock.elapsedRealtimeNanos() - lastInputAt) / 1000,
            )
        val frameStarted = System.nanoTime()
        val frameObserver = frameProbe
        val probeStart = if (frameObserver != null) SystemClock.elapsedRealtimeNanos() else 0L
        gpuPages.beginFrame()
        pending?.let { scene ->
            gpuPages.reset()
            invalidateImages()
            sceneCoverage = FrameCoverage.scene(scene)
            cacheScene =
                scene.vertices.limit().toLong() + (scene.fills?.limit() ?: 0) > 16L * 1024 * 1024 ||
                    scene.blocks.placements.size > 1000
            tileCache?.close()
            tileCache = null
            if (instancing && cacheScene && !benchmarkLegacyRender && !benchmarkPreviousRender) {
                if (preparedScene?.scene === scene) {
                    tileCache = SceneTileCache(packetRenderer, preparedScene!!)
                    gpuPages.prepareShared(preparedScene!!) { requestRender() }
                } else preparePackets(scene)
            }
            count = scene.vertices.limit() / scene.stride
            fillCount = (scene.fills?.limit() ?: 0) / scene.stride
            pending = null
            embeddedImages?.close()
            embeddedImages = if (scene.images.isEmpty()) null else
                EmbeddedImageBatch(scene.images, filtered = scene.imageFillBoundaries != null)
            // Keep shared fills instanced, using the same vertex attributes as lines.
            // The texture-pulling path loses glyph interiors on the emulator GPU when
            // larger text caches move titles from root geometry into shared meshes.
        }
        val clear =
            customBackground ?: if (lightTheme > .5f) 0xfff3f6fa.toInt() else 0xff101720.toInt()
        glClearColor(
            (clear shr 16 and 255) / 255f,
            (clear shr 8 and 255) / 255f,
            (clear and 255) / 255f,
            1f,
        )
        glClear(GL_COLOR_BUFFER_BIT)
        val canonicalMode = canonicalText != null
        val moving = SystemClock.elapsedRealtimeNanos() < activeUntil
        val tileHandled =
            !canonicalMode && !benchmarkVectorOnly &&
                !benchmarkLegacyRender &&
                !benchmarkPreviousRender &&
                tileCache?.draw(
                    w,
                    h,
                    camera.zoom,
                    camera.x,
                    camera.y,
                    moving,
                    clear,
                    customBackground?.let {
                        if (android.graphics.Color.luminance(it) > .5f) 1f else 0f
                    } ?: lightTheme,
                    embeddedImages,
                    !benchmarkBaselineRegions,
                    {
                        saved != null &&
                            !first &&
                            (moving ||
                                gestureFrame.matchesExact(w, h, camera.zoom, camera.x, camera.y)) &&
                            gestureFrame.draw(w, h, camera.zoom, camera.x, camera.y, sceneCoverage)
                    },
                    focusX = focusX,
                    focusY = focusY,
                ) == true
        val reusedFrame =
            tileHandled ||
                !canonicalMode && !benchmarkVectorOnly &&
                    !benchmarkLegacyRender &&
                    saved != null &&
                    !first &&
                    (moving ||
                        (!benchmarkPreviousRender &&
                            gestureFrame.matchesExact(w, h, camera.zoom, camera.x, camera.y))) &&
                    gestureFrame.draw(w, h, camera.zoom, camera.x, camera.y, sceneCoverage)
        val overscan =
            if (
                !canonicalMode && !reusedFrame &&
                    !benchmarkVectorOnly &&
                    !benchmarkLegacyRender &&
                    saved != null &&
                    cacheScene
            )
                gestureFrame.begin(w, h)
            else 1f
        val overscanY = if (overscan > 1f) gestureFrame.verticalOverscan else 1f
        if (overscan > 1f) glClear(GL_COLOR_BUFFER_BIT)
        if (saved != null && !reusedFrame) {
            val packets =
                if (!benchmarkLegacyRender && !benchmarkPreviousRender) preparedScene else null
            if (canonicalMode) {
                val aspect=w.toDouble()/h
                val sx=camera.zoom.toDouble()/maxOf(1.0,aspect)
                val sy=sx*aspect
                val bounds=doubleArrayOf((-1-camera.x.toDouble())/sx,(-1-camera.y.toDouble())/sy,
                    (1-camera.x.toDouble())/sx,(1-camera.y.toDouble())/sy)
                val textLight=customBackground?.let {
                    if(android.graphics.Color.luminance(it)>.5f)1f else 0f
                } ?: lightTheme
                check(if(canonicalSourceCoordinates)canonicalTextRenderer.drawSource(bounds,w,h,textLight)
                    else canonicalTextRenderer.draw(bounds,w,h,textLight)){"Canonical text draw failed"}
            } else if (packets != null && packetRenderer.prepare()) {
                val aspect = w.toFloat() / h
                val sx = camera.zoom / maxOf(1f, aspect)
                val sy = sx * aspect
                val box =
                    FrameCoverage(
                        (-overscan - camera.x) / sx,
                        (-overscanY - camera.y) / sy,
                        (overscan - camera.x) / sx,
                        (overscanY - camera.y) / sy,
                    )
                val job =
                    packetRenderer.job(
                        packets,
                        box,
                        (w * overscan).toInt(),
                        (h * overscanY).toInt(),
                    )
                packetRenderer.advance(
                    job,
                    customBackground?.let {
                        if (android.graphics.Color.luminance(it) > .5f) 1f else 0f
                    } ?: lightTheme,
                    embeddedImages,
                    unlimited = true,
                )
            } else {
                val stride = saved?.stride ?: 16
                glUseProgram(program)
                glUniform1f(instanceUniform, 0f)
                glUniformMatrix3fv(modelUniform, 1, false, identity, 0)
                glUniform1f(
                    lightUniform,
                    customBackground?.let {
                        if (android.graphics.Color.luminance(it) > .5f) 1f else 0f
                    } ?: lightTheme,
                )
                val a = positionAttribute
                glEnableVertexAttribArray(a)
                val c = colorAttribute
                glEnableVertexAttribArray(c)
                val aspect = w.toFloat() / h
                val fit = camera.zoom / kotlin.math.max(1f, aspect)
                glUniform2f(scaleUniform, fit / overscan, fit * aspect / overscanY)
                glUniform2f(panUniform, camera.x / overscan, camera.y / overscanY)
                val sx = fit
                val sy = fit * aspect
                embeddedImages?.takeIf { saved?.imageFillBoundaries == null }?.let {
                    glDisableVertexAttribArray(a)
                    glDisableVertexAttribArray(c)
                    it.draw(
                        sx / overscan,
                        sy / overscanY,
                        camera.x / overscan,
                        camera.y / overscanY,
                    )
                    glUseProgram(program)
                    glEnableVertexAttribArray(a)
                    glEnableVertexAttribArray(c)
                }
                val left = (-overscan - camera.x) / sx
                val right = (overscan - camera.x) / sx
                val bottom = (-overscanY - camera.y) / sy
                val top = (overscanY - camera.y) / sy
                drawFills(left, bottom, right, top) { image ->
                    checkNotNull(embeddedImages).drawImage(image, sx / overscan,
                        sy / overscanY, camera.x / overscan, camera.y / overscanY)
                    glUseProgram(program)
                    glEnableVertexAttribArray(a)
                    glEnableVertexAttribArray(c)
                    glUniform1f(instanceUniform, 0f)
                    // Image drawing binds client arrays and a different VBO.
                    gpuPages.beginBatch()
                }
                glUniformMatrix3fv(modelUniform, 1, false, saved!!.rootMatrix, 0)
                val desired =
                    RenderScene.level(
                        sx * w * .5f * (saved?.rootMatrix?.get(0) ?: 1f) /
                            (if (SystemClock.elapsedRealtimeNanos() < activeUntil) 2f else 1f)
                    )
                val level = if (saved?.levels?.get(desired).isNullOrEmpty()) 0 else desired

                val submitted =
                    drawVisible(
                        saved?.levels?.get(level).orEmpty(),
                        GL_LINES,
                        left,
                        bottom,
                        right,
                        top,
                    )
                var blockSegments = 0
                saved?.blocks?.let { blocks ->
                    if (instancing) {
                        glUniform1f(instanceUniform, 1f)
                        instanceAttributes.forEach {
                            glEnableVertexAttribArray(it)
                            android.opengl.GLES30.glVertexAttribDivisor(it, 1)
                        }
                        for ((meshId, placements) in blocks.groups) {
                            val mesh = blocks.meshes[meshId]
                            var n = 0
                            instanceData.clear()
                            fun flush() {
                                if (n == 0) return
                                instanceData.flip()
                                glBindBuffer(GL_ARRAY_BUFFER, instanceVbo)
                                glBufferData(GL_ARRAY_BUFFER, n * 24, instanceData, GL_STREAM_DRAW)
                                instanceAttributes.forEachIndexed { i, attribute ->
                                    glVertexAttribPointer(attribute, 2, GL_FLOAT, false, 24, i * 8)
                                }
                                gpuPages.draw(
                                    mesh,
                                    GL_LINES,
                                    0,
                                    mesh.limit() / 12,
                                    12,
                                    a,
                                    c,
                                    meshId + 1,
                                    n,
                                )
                                blockSegments += mesh.limit() / 24 * n
                                n = 0
                                instanceData.clear()
                            }
                            for (instance in placements) {
                                if (!instance.bounds.intersects(left, bottom, right, top)) continue
                                val m = instance.matrix
                                instanceData
                                    .put(m[0])
                                    .put(m[1])
                                    .put(m[3])
                                    .put(m[4])
                                    .put(m[6])
                                    .put(m[7])
                                n++
                                if (n == 1024) flush()
                            }
                            flush()
                        }
                        instanceAttributes.forEach {
                            android.opengl.GLES30.glVertexAttribDivisor(it, 0)
                            glDisableVertexAttribArray(it)
                        }
                        glUniform1f(instanceUniform, 0f)
                    } else
                        for (instance in blocks.placements) {
                            if (
                                instance.flags and 1 == 0 ||
                                    !instance.bounds.intersects(left, bottom, right, top)
                            )
                                continue
                            val mesh = blocks.meshes[instance.mesh]
                            glUniformMatrix3fv(modelUniform, 1, false, instance.matrix, 0)
                            gpuPages.draw(
                                mesh,
                                GL_LINES,
                                0,
                                mesh.limit() / 12,
                                12,
                                a,
                                c,
                                instance.mesh + 1,
                            )
                            blockSegments += mesh.limit() / 24
                        }
                }
                glUniformMatrix3fv(modelUniform, 1, false, identity, 0)
                visibleSegments = submitted / 2 + blockSegments
                renderLevel = level
                glDisableVertexAttribArray(a)
                glDisableVertexAttribArray(c)
            }
        }
        if (overscan > 1f)
            gestureFrame.finish(
                camera.zoom,
                camera.x,
                camera.y,
                sceneCoverage,
                fullDetail = !moving,
            )
        if (first) {
            glFinish()
            first = false
            val rendered = saved
            if (rendered != null) post { firstFrame(rendered) }
        }
        if (
            !canonicalMode && !benchmarkVectorOnly &&
                !benchmarkLegacyRender &&
                !benchmarkPreviousRender &&
                tileCache != null
        ) {
            if (
                !tileHandled &&
                    TileLayout.captureFreshFrame(
                        moving,
                        camera.zoom > lastRenderedZoom,
                        reusedFrame,
                        gestureFrame.matchesExact(w, h, camera.zoom, camera.x, camera.y),
                    )
            )
                tileCache?.capture()
            if (tileCache?.advance(embeddedImages, frameStarted) == true) requestRender()
        }
        frameObserver?.let { probe ->
            val beforeFinish = SystemClock.elapsedRealtimeNanos()
            benchmarkCpuMs = (beforeFinish - probeStart) / 1e6
            glFinish()
            benchmarkGpuWaitMs = (SystemClock.elapsedRealtimeNanos() - beforeFinish) / 1e6
            probe(
                (SystemClock.elapsedRealtimeNanos() - probeStart) / 1e6,
                gpuPages.draws +
                    if (tileHandled) (tileCache?.compositedDraws ?: 0)
                    else if (reusedFrame || overscan > 1f) 1 else 0,
                gpuPages.uploads,
                gpuPages.evictions,
                reusedFrame,
            )
        }
        val next = DrawingTransform(w, h, camera.zoom, camera.x, camera.y)
        if (transform != next) {
            transform = next
            if (onCameraChanged != null) post { onCameraChanged?.invoke() }
        }
        val now = SystemClock.elapsedRealtimeNanos()
        if (now < activeUntil) {
            if (lastFrame != 0L) intervals.add((now - lastFrame) / 1e6)
            lastFrame = now
            requestRender()
        } else {
            lastFrame = 0L
            if (
                reusedFrame &&
                    !tileHandled &&
                    !gestureFrame.matchesExact(w, h, camera.zoom, camera.x, camera.y)
            )
                requestRender() // Settle on authoritative vectors even if the gesture times out.
        }
        lastRenderedZoom = camera.zoom
        gpuPages.endFrame()
        android.os.Trace.endSection()
    }

    private fun drawFills(left: Float, bottom: Float, right: Float, top: Float,
        drawImage: (Int) -> Unit) {
        val scene = saved ?: return
        val blocks = scene.blocks
        var meshId = -1
        var n = 0
        var start = 0
        var normalCount = 0
        fun flushNormal() {
            if (normalCount > 0) {
                glUniformMatrix3fv(modelUniform, 1, false, scene.rootMatrix, 0)
                scene.fills?.let {
                    gpuPages.draw(
                        it,
                        GL_TRIANGLES,
                        start,
                        normalCount,
                        scene.stride,
                        positionAttribute,
                        colorAttribute,
                    )
                }
            }
            normalCount = 0
        }
        fun flushShared() {
            if (n == 0) return
            val mesh = blocks.fillMeshes[meshId]
            if (instancing) {
                glUniform1f(instanceUniform, 1f)
                instanceData.flip()
                glBindBuffer(GL_ARRAY_BUFFER, instanceVbo)
                glBufferData(GL_ARRAY_BUFFER, n * 24, instanceData, GL_STREAM_DRAW)
                instanceAttributes.forEachIndexed { i, a ->
                    glEnableVertexAttribArray(a)
                    android.opengl.GLES30.glVertexAttribDivisor(a, 1)
                    glVertexAttribPointer(a, 2, GL_FLOAT, false, 24, i * 8)
                }
                gpuPages.draw(
                    mesh,
                    GL_TRIANGLES,
                    0,
                    mesh.limit() / 12,
                    12,
                    positionAttribute,
                    colorAttribute,
                    meshId + 1,
                    n,
                )
                instanceAttributes.forEach {
                    android.opengl.GLES30.glVertexAttribDivisor(it, 0)
                    glDisableVertexAttribArray(it)
                }
                glUniform1f(instanceUniform, 0f)
            }
            n = 0
            instanceData.clear()
        }
        instanceData.clear()
        fun drawCommand(command: FillCommand) {
            if (command.instance < 0) {
                val t = command.tile
                if (!t.intersects(left, bottom, right, top)) return
                flushShared()
                if (normalCount > 0 && start + normalCount != t.first) flushNormal()
                if (normalCount == 0) start = t.first
                normalCount += t.count
            } else {
                val placement = blocks.placements[command.instance]
                if (!placement.bounds.intersects(left, bottom, right, top)) return
                flushNormal()
                val m = placement.matrix
                if (instancing) {
                    if (meshId != placement.mesh) flushShared()
                    meshId = placement.mesh
                    instanceData.put(m[0]).put(m[1]).put(m[3]).put(m[4]).put(m[6]).put(m[7])
                    n++
                    if (n == 1024) flushShared()
                } else {
                    glUniformMatrix3fv(modelUniform, 1, false, m, 0)
                    val mesh = blocks.fillMeshes[placement.mesh]
                    gpuPages.draw(
                        mesh,
                        GL_TRIANGLES,
                        0,
                        mesh.limit() / 12,
                        12,
                        positionAttribute,
                        colorAttribute,
                        placement.mesh + 1,
                    )
                }
            }
        }
        if (scene.imageFillBoundaries != null) {
            scene.visitOrderedFills(::drawCommand) { image ->
                flushNormal()
                flushShared()
                drawImage(image)
            }
        } else {
            val index = scene.fillVisibility
            if (index == null) for (command in scene.renderFillCommands) drawCommand(command)
            else index.visit(left, bottom, right, top) { drawCommand(scene.renderFillCommands[it]) }
        }
        flushNormal()
        flushShared()
    }

    // Merge only adjacent visible ranges: keep identical geometry and culling.
    private fun drawVisible(
        tiles: List<RenderTile>,
        mode: Int,
        left: Float,
        bottom: Float,
        right: Float,
        top: Float,
        minimumDetail: Float = 0f,
    ): Int {
        var total = 0
        val scene = saved ?: return 0
        val data = if (mode == GL_TRIANGLES) scene.fills ?: return 0 else scene.vertices
        var start = 0
        var count = 0
        fun flush() {
            if (count > 0)
                gpuPages.draw(
                    data,
                    mode,
                    start,
                    count,
                    scene.stride,
                    positionAttribute,
                    colorAttribute,
                )
            count = 0
        }
        for (tile in tiles) {
            if (!tile.intersects(left, bottom, right, top)) continue
            if (count > 0 && start + count != tile.first) flush()
            if (count == 0) start = tile.first
            count += tile.count
            total += tile.count
        }
        flush()
        return total
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        parent?.requestDisallowInterceptTouchEvent(true)
        taps.onTouchEvent(e)
        pinch.onTouchEvent(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                x = e.x
                y = e.y
                gestureStart = SystemClock.elapsedRealtime()
                queueEvent {
                    intervals.clear()
                    lastFrame = 0
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                val idx = if (e.actionIndex == 0) 1 else 0
                x = e.getX(idx)
                y = e.getY(idx)
            }
            MotionEvent.ACTION_MOVE -> {
                if (!pinch.isInProgress && e.pointerCount == 1) {
                    val dx = (e.x - x) * 2 / w
                    val dy = -(e.y - y) * 2 / h
                    queueEvent { camera.pan(dx, dy) }
                }
                x = e.x
                y = e.y
                queueEvent { activeUntil = SystemClock.elapsedRealtimeNanos() + 150_000_000 }
                requestRender()
            }
            MotionEvent.ACTION_UP,
            MotionEvent.ACTION_CANCEL -> {
                if (
                    e.actionMasked == MotionEvent.ACTION_UP &&
                        SystemClock.elapsedRealtime() - gestureStart < 200
                )
                    performClick()
                queueEvent {
                    activeUntil = 0
                    val values = intervals.sorted()
                    if (values.size >= 10) {
                        val p95 = values[((values.size - 1) * .95).toInt()]
                        val avg = values.average()
                        val slow = values.count { it > 20.0 }
                        post {
                            report(
                                "Render: %.1f fps · p95 %.1f ms · >20 ms %d/%d · çizgi %d · detay %d"
                                    .format(
                                        1000 / avg,
                                        p95,
                                        slow,
                                        values.size,
                                        visibleSegments,
                                        renderLevel,
                                    )
                            )
                            android.util.Log.i(
                                "OpenCadCloudFrames",
                                "fps=${1000/avg} p95Ms=$p95 lines=$visibleSegments lod=$renderLevel samples=${values.size}",
                            )
                        }
                    }
                }
                requestRender()
            }
        }
        return true
    }
}
