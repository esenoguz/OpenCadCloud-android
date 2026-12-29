package com.opencadcloud.bench

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.view.*
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlin.math.*

/** The renderer queue owns the scene and camera. Surface acquisition runs separately. */
internal class VulkanDrawingView(
    context: Context,
    private val firstFrame: (RenderScene) -> Unit,
    private val failed: (Throwable) -> Unit,
) : DrawingSurface(context), SurfaceHolder.Callback {
    private val thread = HandlerThread("CAD-Vulkan", android.os.Process.THREAD_PRIORITY_DISPLAY).apply { start() }
    private val worker = Handler(thread.looper)
    private val acquisition = java.util.concurrent.Executors.newSingleThreadExecutor { task ->
        Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY)
            task.run()
        }, "CAD-Acquire")
    }
    private var pending: java.util.concurrent.FutureTask<Int>? = null
    private var imageReady = false
    private var preparedDevice = 0L
    private var pendingLines = false

    // No window or drawing data is held while the CPU verifies the first file.
    private val expireDevice = Runnable { discardDevice() }

    fun prepareDevice(forLayer: Boolean = false) = enqueue {
        if (!paused && !broken && (forLayer || handle == 0L) && inactive == null && preparedDevice == 0L) {
            preparedDevice = VulkanNative.prepareDevice()
            if (forLayer) worker.postDelayed(expireDevice, 10000)
        }
    }

    private fun discardDevice() {
        worker.removeCallbacks(expireDevice)
        if (preparedDevice != 0L) VulkanNative.destroy(preparedDevice)
        preparedDevice = 0L
    }

    // Camera events continue on the renderer queue. Only the newest camera is
    // submitted after Android returns a buffer, with at most one request in flight.
    private fun acquireImage() {
        if (pending != null) return
        lastAcquireMs = android.os.SystemClock.uptimeMillis()
        val renderer = handle
        val token = renderToken
        // Wait only on the acquisition thread, outside the surface lock.
        // A completed fence can wake us before the next Handler retry.
        val allowWait = retryMs >= 2
        val task = java.util.concurrent.FutureTask {
            val waited = allowWait && VulkanNative.waitForSlot(renderer)
            val status = lifetime.use(token) { VulkanNative.acquire(renderer) } ?: 0
            if (waited && status == 0) 2 else status
        }
        pending = task
        acquisition.execute {
            task.run()
            enqueue {
                if (pending !== task) return@enqueue
                pending = null
                when (task.get()) {
                    1 -> {
                        imageReady = true
                        requestRender()
                    }
                    0 -> worker.postDelayed(retryFrame, retryMs)
                    2 -> worker.post(retryFrame) // Already waited for the slot.
                    else -> {
                        if (lifetime.use(token) { VulkanNative.resize(handle, nativeSurface) } == false) destroyNative()
                        requestRender()
                    }
                }
            }
        }
    }

    // Join only at a surface/renderer lifetime boundary. A stale callback
    // cannot submit a frame to a replacement surface.
    private fun joinAcquisition() {
        val task = pending
        pending = null
        imageReady = false
        if (task != null) {
            try {
                task.get()
            } catch (_: java.util.concurrent.ExecutionException) {
                // The renderer is being discarded or its swapchain replaced.
            }
        }
    }
    private var handle = 0L
    private var streaming = false
    private var useWindow = false
    private var framePending = false
    private val cadence = GestureCadence()
    private var gesturePending = false
    private var lastAcquireMs = 0L
    // Created and used only on CAD-Vulkan. A late vsync must not hold the
    // newest camera for a second refresh. Whichever callback fires first wins.
    private val frameClock by lazy { Choreographer.getInstance() }
    private val gestureTick = Runnable {
        cancelTick()
        requestRender()
    }
    private val vsync = Choreographer.FrameCallback { frameTime ->
        if (gesturePending) {
            cadence.observe((System.nanoTime() - frameTime) / 1_000_000L, frameMs)
            worker.removeCallbacks(gestureTick)
            gesturePending = false
            requestRender()
        }
    }

    private fun scheduleGesture() {
        if (gesturePending || pending != null || framePending || imageReady) return
        val deadline = cadence.watchdog(lastAcquireMs, frameMs)
        if (deadline <= android.os.SystemClock.uptimeMillis()) {
            requestRender()
            return
        }
        gesturePending = true
        if (cadence.waitForVsync) frameClock.postFrameCallback(vsync)
        worker.postAtTime(gestureTick, deadline)
    }

    private fun cancelTick() {
        if (gesturePending) {
            frameClock.removeFrameCallback(vsync)
            worker.removeCallbacks(gestureTick)
            gesturePending = false
        }
    }
    private val retryFrame = Runnable { requestRender() }
    private var retryMs = 2L
    private val traceFrames = !BuildConfig.PRODUCTION && android.util.Log.isLoggable("OccFrame", android.util.Log.VERBOSE)
    private var motionUntil = 0L
    private var frameMs = 1000f / 60f
    private var settleMs = 50L
    // The worker owns all gesture state. Each move queues its own draw,
    // so finger-up only needs to replace a previously submitted preview.
    private var needsRefinement = false
    // Keep at most one settle callback. Continuous input extends the deadline
    // without scanning the worker queue for every move and every rendered frame.
    private var refinePending = false
    private val refine = object : Runnable {
        override fun run() {
            refinePending = false
            if (!needsRefinement) return
            if (android.os.SystemClock.uptimeMillis() < motionUntil) scheduleRefine()
            else requestRender()
        }
    }

    private fun scheduleRefine() {
        if (!refinePending) refinePending = worker.postAtTime(refine, motionUntil)
    }

    private fun motion() {
        motionUntil = android.os.SystemClock.uptimeMillis() + settleMs
        if (needsRefinement) scheduleRefine()
    }
    private val pump = Runnable {
        enqueue {
            val s = loaded ?: return@enqueue
            if (android.os.SystemClock.uptimeMillis() < motionUntil) return@enqueue
            if (paused || broken || handle == 0L || !streaming || source !== s) return@enqueue
            val aspect = widthPx.toFloat() / heightPx
            val sx = camera.zoom / maxOf(1f, aspect)
            if (RenderScene.level(widthPx * sx / 2 * abs(s.rootMatrix[0])) != 2) return@enqueue
            when (VulkanNative.stream(handle, s.vertices, sx, sx * aspect, camera.x, camera.y, false)) {
                0 -> scheduleBatch()
                1, 2 -> {
                    s.releaseUploadedPages()
                    requestRender()
                }
                else -> if (android.os.SystemClock.uptimeMillis() >= motionUntil) fallbackWindow()
            }
        }
    }
    private fun scheduleBatch() {
        worker.removeCallbacks(pump)
        worker.post(pump)
    }
    private fun fallbackWindow() {
        useWindow = true
        prepared = null
        destroyNative()
        requestRender()
    }
    private var source: RenderScene? = null
    private var sceneRevision = 0L
    private var initial: VulkanScene? = null
    private var prepared: VulkanScene? = null
    private var loaded: RenderScene? = null
    private var sceneSource: PreviewSource? = null
    private var inactive: InactiveTab? = null
    private val expireTab = Runnable { discardInactive() }

    private fun discardInactive() {
        worker.removeCallbacks(expireTab)
        val previous = inactive ?: return
        inactive = null
        VulkanNative.destroy(previous.handle)
    }

    fun releaseInactiveTab() = enqueue { discardInactive() }

    private fun suspendTab() {
        val key = sceneSource ?: return
        val scene = loaded ?: return
        if (pendingLines || streaming || broken || paused || first || scene.volatileStorage ||
            loadedLevels != 0..2 || loadedArea != null || handle == 0L) return
        val geometry = scene.lineGpuBytes.toLong() + scene.fillGpuBytes
        if (geometry < InactiveTab.MIN_GEOMETRY) return
        val limit = InactiveTab.limit(memoryBudget(required = false).toLong())
        if (geometry > limit) return
        discardInactive()
        joinAcquisition()
        val bytes = VulkanNative.detachTab(handle, limit)
        if (bytes <= 0) return
        inactive = InactiveTab(key, handle, bytes)
        handle = 0L
        worker.postDelayed(expireTab, 60000)
    }

    private fun resumeTab(scene: RenderScene, surface: Surface, token: Any?) {
        val tab = inactive ?: return
        if (sceneSource != tab.source || scene.volatileStorage) return
        val budget = memoryBudget(required = false).toLong()
        val attached = tab.bytes <= InactiveTab.limit(budget) &&
            lifetime.use(token) { VulkanNative.attachTab(tab.handle, surface, budget) } == true
        if (!attached) {
            discardInactive()
            return
        }
        worker.removeCallbacks(expireTab)
        inactive = null
        handle = tab.handle
        uploadedPalette = null
        initial = null
        loaded = scene
        loadedLevels = 0..2
        loadedArea = null
        streaming = false
        hasWeightedPreview = VulkanNative.hasWeightedPreview(handle)
        styleDirty = true
        scene.releaseUploadedBlocks()
        scene.releaseUploadedPages()
        if (!BuildConfig.PRODUCTION) android.util.Log.i("OccUpload", "resumedTabBytes=${tab.bytes}")
    }
    private var loadedLevels = IntRange.EMPTY
    private var loadedArea: FrameCoverage? = null
    private var nativeSurface: Surface? = null
    private val lifetime = SurfaceLifetime()
    private var holderToken: Any? = null
    @Volatile private var lastResize: Any? = null
    private var surfaceFormat = 0
    private var openingCamera: Triple<Double, Double, Float>? = null
    private var renderToken: Any? = null
    private var paused = false
    @Volatile private var dead = false
    @Volatile private var broken = false
    @Volatile private var revision = 0L
    private var first = false
    private var pendingPipeline = 0L
    private var widthPx = 1
    private var heightPx = 1
    private var light = false
    private var background: Int? = null
    private var lineweights = true
    private var hasWeightedPreview = false
    fun setLineweights(value: Boolean) = enqueue {
        lineweights = value
        styleDirty = true
        requestRender()
    }

    private var styleDirty = true
    private val camera = Viewport()
    private var overlayEncoder: MarkupPacket? = null
    private var overlayBytes: ByteArray? = null
    private var hiddenSlot = 0
    private var editedHandle: String? = null
    private var layerFramePending = false
    private var uploadedPalette: IntArray? = null

    fun layerScene(next: RendererController.Prepared) {
        require(next.data.gpuLayers?.ordered != false) { "Layer display requires an ordered scene" }
        val generation = ++revision
        enqueue {
            if (generation != revision) return@enqueue
            sceneRevision = generation
            sceneSource = null
            if (source !== next.data) {
                source = next.data
                hiddenSlot = editedHandle?.let { next.data.markupSlots?.optInt(it, 0) } ?: 0
                initial = next.early
                prepared = null
                uploadedPalette = null
                useWindow = false
            }
            layerFramePending = true
            requestRender()
        }
    }

    private fun syncLayers(scene: RenderScene, draft: IntArray? = null) {
        val palette = draft ?: scene.gpuLayers?.palette ?: return
        if (uploadedPalette !== palette && !palette.contentEquals(uploadedPalette)) {
            VulkanNative.layers(handle, palette)
        }
        uploadedPalette = palette
    }

    // Only speculate on a settled, resident view. Never block the UI or
    // compete with a real acquisition, a pan or an incomplete upload.
    fun stageLayer(scene: RenderScene, palette: IntArray) = enqueue {
        if (source !== scene || loaded !== scene || handle == 0L || first || paused || broken ||
            pending != null || imageReady || framePending || pendingLines || layerFramePending ||
            styleDirty || needsRefinement || interpolated || loadedArea != null ||
            android.os.SystemClock.uptimeMillis() < motionUntil || sceneRevision != revision) return@enqueue
        draw(palette)
    }
    private var overlayVersion = 0L

    internal fun setMarkup(notes: List<MarkupDraft>, stroke: Float, hiddenHandle: String?) = enqueue {
        editedHandle = hiddenHandle?.uppercase()
        hiddenSlot = editedHandle?.let { source?.markupSlots?.optInt(it, 0) } ?: 0
        if (notes.isEmpty()) {
            overlayEncoder = null
            overlayBytes = null
        } else {
            val encoder = overlayEncoder ?: MarkupPacket(context.assets).also { overlayEncoder = it }
            overlayBytes = encoder.encode(notes, stroke)
        }
        overlayVersion++
        requestRender()
    }
    private var lastPresented: DrawingTransform? = null
    private var smoothNext = false
    private var interpolated = false
    private var gridInk = 0
    private var gridDensity = 0f

    fun grid(ink: Int, density: Float) = enqueue {
        gridInk = ink
        gridDensity = density
        requestRender()
    }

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

    private fun memoryBudget(required: Boolean = true, uploadBytes: Long = 0): Int {
        val am = context.getSystemService(android.app.ActivityManager::class.java)
        val info = android.app.ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        val limit = DecoderMemory.gpuBytes(info.totalMem, info.availMem, info.threshold,
            if (info.lowMemory || am.isLowRamDevice) 0 else uploadBytes).toInt()
        if (required && limit < 48 * 1024 * 1024) throw SceneMemoryException()
        if (!required && (info.lowMemory || am.isLowRamDevice)) return 0
        if (!BuildConfig.PRODUCTION) android.util.Log.i(
            "OpenCadCloudGpu",
            "budgetBytes=$limit availableBytes=${info.availMem} totalBytes=${info.totalMem}",
        )
        return limit
    }

    private fun enqueue(action: () -> Unit) {
        worker.post {
            if (!dead)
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
        discardDevice()
        discardInactive()
        if (broken) return
        broken = true
        val failedRevision = sceneRevision
        val hadScene = source != null
        prepared = null
        destroyNative()
        post {
            if (!dead && broken && hadScene && revision == failedRevision) failed(e)
        }
    }

    private fun destroyNative() {
        pendingLines = false
        cancelTick()
        cadence.reset()
        joinAcquisition()
        lastPresented = null
        smoothNext = false
        interpolated = false
        needsRefinement = false
        worker.removeCallbacks(pump)
        worker.removeCallbacks(retryFrame)
        worker.removeCallbacks(refine)
        refinePending = false
        streaming = false
        if (handle != 0L) {
            VulkanNative.destroy(handle)
            handle = 0
        }
        loaded = null
    }

    fun requestRender() {
        if (android.os.Looper.myLooper() !== thread.looper) {
            worker.post { requestRender() }
            return
        }
        if (dead || framePending) return
        worker.removeCallbacks(retryFrame)
        framePending = true
        // The surface already paces presentation. Coalesce the input
        // queue once instead of paying a second vsync on the worker looper.
        enqueue {
            framePending = false
            draw()
        }
    }

    private fun prepareScene(s: RenderScene, budget: Long, level: Int, view: FrameCoverage): VulkanScene {
        VulkanScene.streamingMode(s, budget, useWindow)?.let { return VulkanScene(s, streaming = it) }
        val fills = s.fillGpuBytes
        val target = budget * 9 / 10
        val previews = VulkanScene.previewBytes(s)
        val levels = if (level < 2 && previews + fills <= target) 0..1 else level..level
        // Prefetch a viewport on each side so short pans stay on the GPU.
        val area = if (level == 2) FrameCoverage(
            view.left - view.width, view.bottom - view.height,
            view.right + view.width, view.top + view.height,
        ) else null
        return VulkanScene(s, residentLevels = levels, coverage = area)
    }

    private fun draw(draft: IntArray? = null) {
        val generation = sceneRevision
        val s = source ?: return
        val surface = nativeSurface ?: return
        val token = renderToken ?: return
        if (broken || paused || lifetime.use(token) { surface.isValid } != true) return
        val aspect = widthPx.toFloat() / heightPx
        val sx = camera.zoom / maxOf(1f, aspect)
        val level = RenderScene.level(widthPx * sx / 2 * abs(s.rootMatrix[0]))
        fun currentViewport() = FrameCoverage.viewport(widthPx, heightPx, camera.zoom, camera.x, camera.y)
            .unrotate(s.viewTwist)
        if (draft != null && (level !in loadedLevels || (streaming && level == 2))) return
        if (handle == 0L && inactive != null) resumeTab(s, surface, token)
        // Memory callbacks can evict CPU packets while GPU data remains valid.
        val windowView = loadedArea?.let { currentViewport() }
        if (loaded !== s || handle == 0L || level !in loadedLevels ||
            (windowView != null && loadedArea?.contains(windowView) == false)) {
            val viewport = windowView ?: currentViewport()
            destroyNative()
            var budget = memoryBudget(required = inactive == null).toLong()
            inactive?.let { tab ->
                val remaining = InactiveTab.incomingBytes(s)?.let { tab.remaining(budget, it) }
                if (remaining == null) {
                    discardInactive()
                    budget = memoryBudget().toLong()
                } else budget = remaining
            }
            val prepareStart = android.os.SystemClock.elapsedRealtime()
            // Skip building a streaming renderer just to destroy it on its first
            // upload. Later camera changes still use the native fit/retry path.
            var mode = VulkanScene.streamingMode(s, budget, useWindow)
            if (level == 2 && mode == true && VulkanScene.exceedsDetailPool(s, viewport)) {
                useWindow = true
                mode = null
            }
            val reusable = prepared?.takeIf {
                it.scene === s && level in it.residentLevels && it.coverage?.contains(viewport) != false &&
                    (if (mode == null) it.residentLevels != 0..2 else it.streaming == mode)
            }
            val early = initial?.takeIf { it.scene === s && it.streaming == mode }
            initial = null
            val data = reusable ?: (early ?: prepareScene(s, budget, level, viewport)).also { prepared = it }
            val staticBytes = data.sizes.withIndex().sumOf { if (it.index == data.streamId) 0L else it.value.toLong() }
            // Select streaming/windowing first. A larger allowance must never
            // turn this bounded upload back into a full-scene allocation.
            if (staticBytes + 128L * 1024 * 1024 > budget) {
                discardInactive()
                budget = memoryBudget(uploadBytes = staticBytes).toLong()
            }
            if (!BuildConfig.PRODUCTION) android.util.Log.i("OpenCadCloudGpu", "level=$level staticBytes=$staticBytes")
            val createStart = android.os.SystemClock.elapsedRealtime()
            val pipeline = PipelineStore.read(context.cacheDir)
            handle = lifetime.use(token) {
                val device = preparedDevice
                worker.removeCallbacks(expireDevice)
                preparedDevice = 0L // begin takes ownership, including on error
                VulkanNative.begin(device, surface, data.records, budget)
            } ?: return
            check(handle != 0L) { "Vulkan initialization failed" }
            uploadedPalette = null
            syncLayers(s)
            // Upload only touches renderer-owned resources. Surface teardown can retire
            // the token immediately while this worker completes the transfer.
            val overview = level == 0 && !s.volatileStorage && s.images.isEmpty() && data.residentLevels == 0..2
            val mainLines = if (overview) data.buffers.indexOfFirst { it === s.vertices } else -1
            pendingLines = VulkanNative.upload(handle, data.buffers.toTypedArray(), data.uploadSizes, data.models,
                data.pixels, data.images, data.streamId, mainLines, pipeline, data.compactFillId)
            val created = android.os.SystemClock.elapsedRealtime()
            streaming = data.streamId >= 0
            // Driver cache persistence is independent of the first submission.
            pendingPipeline = if (s.volatileStorage) 0L else handle
            s.releaseUploadedBlocks()
            if (!pendingLines) s.releaseUploadedPages()
            if (!BuildConfig.PRODUCTION) android.util.Log.i("OccUpload", "earlyPack=${early != null} packMs=${createStart - prepareStart} createMs=${created - createStart} releaseMs=${android.os.SystemClock.elapsedRealtime() - created}")
            hasWeightedPreview = VulkanNative.hasWeightedPreview(handle)
            loadedLevels = data.residentLevels
            loadedArea = data.coverage
            loaded = s
            styleDirty = true
        }
        // Wait for a drawable image before scheduling tile work. Acquisition calls
        // draw again with the newest camera, so pre-acquire work would run twice.
        if (draft != null) {
            // Acquire only after checking surface and detail availability.
            // A miss must never queue a speculative retry.
            if (lifetime.use(token) { VulkanNative.acquire(handle) } != 1) return
            imageReady = true
        }
        if (!imageReady) return acquireImage()
        syncLayers(s, draft)
        if (overlayVersion != 0L) VulkanNative.markup(handle, overlayBytes, overlayVersion)
        var displayLevel = level
        worker.removeCallbacks(pump)
        val moving = android.os.SystemClock.uptimeMillis() < motionUntil
        // Avoid jumping from the intermediate grid to the coarse overview for
        // weighted drawings. Keep the existing residency and detail fences.
        val preview = if ((camera.zoom > 12f || (lineweights && hasWeightedPreview)) &&
            1 in loadedLevels) 1 else loadedLevels.first
        if (moving) {
            displayLevel = minOf(level, preview)
        }
        // Keep resident detail during motion. The settle frame resumes tile uploads.
        var detailResident = !streaming
        if (level == 2 && streaming) {
            when (VulkanNative.stream(handle, s.vertices, sx, sx * aspect, camera.x, camera.y, false, moving)) {
                -1 -> if (!moving) return fallbackWindow()
                1 -> detailResident = true
                2 -> {
                    detailResident = true
                    s.releaseUploadedPages()
                }
                0 -> {
                    if (!moving) {
                        displayLevel = 1
                        scheduleBatch()
                    }
                }
            }
        }
        // Never promote an incomplete tile window or bypass the detail fence.
        if (moving && level == 2 && detailResident && VulkanNative.motionDetail(handle, frameMs))
            displayLevel = level
        if (displayLevel != 0) completeLines(s)
        imageReady = false
        if (styleDirty) {
            val color = background ?: if (light) 0xfff3f6fa.toInt() else 0xff101720.toInt()
            VulkanNative.style(
                handle,
                color,
                if (background != null) android.graphics.Color.luminance(color) > .5f else light,
                lineweights,
            )
            styleDirty = false
        }
        cancelTick()
        val exact = DrawingTransform(widthPx, heightPx, camera.zoom, camera.x, camera.y, s.viewTwist)
        val next = if (smoothNext && moving && !streaming && loadedArea == null)
            navigationSample(lastPresented, exact) else exact
        val renderScale = next.zoom / maxOf(1f, aspect)
        val grid = DrawingDotGrid.from(next, 19f * gridDensity)
        val submitted = lifetime.use(token) {
            VulkanNative.draw(
                handle,
                renderScale,
                renderScale * aspect,
                next.panX,
                next.panY,
                displayLevel,
                grid.x, grid.y, grid.step, .6f * gridDensity, gridInk, moving, hiddenSlot, draft != null, next.rotation,
            )
        } ?: return
        if (submitted == 3) return // Held until Apply, superseded or discarded.
        if (submitted == 0) {
            worker.removeCallbacks(retryFrame)
            worker.postDelayed(retryFrame, retryMs)
            return
        }
        if (BuildConfig.READER_BENCH) frameSubmitted(displayLevel != level || submitted == 2)
        lastPresented = next
        if (moving) {
            val now = android.os.SystemClock.uptimeMillis()
            cadence.observe(now - lastAcquireMs, frameMs)
            cadence.submitted(now, frameMs)
        }
        smoothNext = false
        interpolated = next != exact
        if (interpolated) {
            // No more input? Present the exact endpoint on the next frame.
            scheduleGesture()
        }
        needsRefinement = displayLevel != level || submitted == 2
        if (moving && needsRefinement) scheduleRefine()
        if (!BuildConfig.PRODUCTION && traceFrames) android.util.Log.v("OccFrame", "level=$displayLevel target=$level t=" + android.os.SystemClock.elapsedRealtimeNanos())
        val notify = first
        val layerFrame = layerFramePending
        layerFramePending = false
        first = false
        post {
            if (!dead && !broken && generation == revision) {
                if (transform != next) {
                    transform = next
                    onCameraChanged?.invoke()
                }
                if (notify) firstFrame(s)
                if (layerFrame) {
                    if (!BuildConfig.PRODUCTION) android.util.Log.i("LayerFrame", "{\"vulkan\":true,\"exact\":${s.gpuLayers?.ordered != false}}")
                }
            }
        }
        if (pendingLines) enqueue {
            if (source === s && loaded === s) completeLines(s)
        }
        if (pendingPipeline != 0L && pendingPipeline == handle) {
            val submittedHandle = handle
            pendingPipeline = 0L
            enqueue {
                if (handle == submittedHandle && loaded === s && !dead && !broken) {
                    VulkanNative.pipelineCache(handle)?.let { PipelineStore.write(context.cacheDir, it) }
                }
            }
        }
    }

    private fun completeLines(scene: RenderScene) {
        if (!pendingLines) return
        VulkanNative.completeLines(handle, scene.vertices)
        pendingLines = false
        scene.releaseUploadedPages()
    }

    private fun fitAxes() {
        val angle = source?.viewTwist ?: 0.0
        if (angle == 0.0) return camera.fit()
        // The model envelope is normalized to a unit square. Its rotated
        // support bounds the initial viewport without changing model scale.
        val span = kotlin.math.abs(kotlin.math.cos(angle)) + kotlin.math.abs(kotlin.math.sin(angle))
        camera.set((.85 / span).toFloat(), 0f, 0f)
    }

    private fun restoreCamera(view: Triple<Double, Double, Float>) {
        val (x, y, zoom) = view
        val sx = zoom / maxOf(1f, widthPx.toFloat() / heightPx)
        val center = DrawingTransform(rotation = source?.viewTwist ?: 0.0).rotated(x, y)
        camera.set(zoom, (-center.x * sx).toFloat(), (-center.y * sx * widthPx / heightPx).toFloat())
    }

    fun scene(data: RenderScene, reset: Boolean, restore: Triple<Double, Double, Float>?,
              early: VulkanScene? = null, key: PreviewSource? = null) {
        val generation = ++revision
        visibility = VISIBLE
        enqueue {
            sceneRevision = generation
            sceneSource = key
            layerFramePending = false
            uploadedPalette = null
            broken = false
            useWindow = false
            editedHandle = null
            if (hiddenSlot != 0) {
                hiddenSlot = 0
                overlayBytes = null
                overlayVersion++
            }
            source = data
            initial = early?.takeIf { generation == revision && !paused && it.scene === data }
            prepared = null
            first = true
            openingCamera = restore
            if (restore != null) {
                focus = null
                restoreCamera(restore)
            } else if (reset) {
                focus = null
                fitAxes()
                openingCamera = Triple(0.0, 0.0, camera.zoom)
            }
            requestRender()
        }
    }

    fun retry() {
        enqueue {
            if (broken && source != null) {
                broken = false
                first = true
                requestRender()
            }
        }
    }

    fun clear(keepFrame: Boolean = false) {
        revision++
        enqueue {
            discardDevice()
            if (keepFrame) suspendTab() else discardInactive()
            sceneSource = null
            openingCamera = null
            broken = false
            initial = null
            source = null
            overlayEncoder = null
            overlayBytes = null
            prepared = null
            focus = null
            first = false
            destroyNative()
        }
        // Leave the last presented buffer on screen while releasing the old scene.
        // Hiding SurfaceView here would recreate the surface and flash the background.
        if (!keepFrame) visibility = INVISIBLE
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
            openingCamera = null
            focus = null
            smoothNext = false
            fitAxes()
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
        transformGesture(dx, dy, factor.toDouble(), px, py, twoFinger)
    }

    private fun transformGesture(dx: Float, dy: Float, factor: Double, px: Float, py: Float, twoFinger: Boolean, direct: Boolean = false) {
        val inputTime = System.nanoTime()
        enqueue {
            openingCamera = null
            focus = null
            motion()
            smoothNext = direct && cadence.smooth(dx, dy)
            camera.scale(factor.pow(1.5), px * 2 / widthPx - 1, 1 - py * 2 / heightPx)
            val gain = if (twoFinger) 1.5 else 1.0
            camera.pan(dx * gain * 2 / widthPx, -dy * gain * 2 / heightPx)
            // Apply every delta. Only coalesce draws when pointer events
            // repeatedly arrive faster than the display can present them.
            if (cadence.paced(inputTime, frameMs)) {
                scheduleGesture()
            } else {
                cancelTick()
                // Acquisition already requests a draw using the newest camera.
                if (pending == null) requestRender()
            }
        }
    }

    fun finishGesture() = enqueue {
        cadence.reset()
        smoothNext = false
        if (gesturePending || interpolated) {
            cancelTick()
            requestRender()
        }
        // Pinch-to-pan often sends UP immediately before the next DOWN.
        // Keep the existing settle deadline instead of forcing a detail frame.
        if (needsRefinement && android.os.SystemClock.uptimeMillis() >= motionUntil) requestRender()
    }

    fun markupCamera(center: MeasurePoint, x: Float, y: Float, pixelsPerUnit: Float) {
        enqueue {
            openingCamera = null
            focus = Focus(center, x, y, pixelsPerUnit)
            applyFocus()
            requestRender()
        }
    }

    fun releaseMarkupCamera() {
        enqueue { focus = null }
    }

    private fun applyFocus() {
        smoothNext = false
        val f = focus ?: return
        val center = DrawingTransform(rotation = source?.viewTwist ?: 0.0).rotated(f.center.x, f.center.y)
        camera.set(
            2 * f.scale / minOf(widthPx, heightPx),
            (2 * f.x / widthPx - 1 - center.x * 2 * f.scale / widthPx).toFloat(),
            (1 - 2 * f.y / heightPx - center.y * 2 * f.scale / heightPx).toFloat(),
        )
    }

    fun onPause() {
        enqueue {
            initial = null
            paused = true
            discardDevice()
            discardInactive()
            destroyNative()
        }
    }

    fun onResume() {
        enqueue {
            paused = false
            requestRender()
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        holderToken = lifetime.begin()
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        val token = holderToken ?: return
        val change = Any()
        lastResize = change
        val surface = holder.surface
        val hz = display?.refreshRate ?: 60f
        if (android.os.Build.VERSION.SDK_INT >= 30 && surface.isValid) {
            runCatching { surface.setFrameRate(hz, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT) }
        }
        enqueue {
            // Android can send a full inset animation while the worker is
            // uploading. Only the final queued extent still has a surface.
            if (change !== lastResize || width <= 0 || height <= 0) return@enqueue
            updateRefresh(hz)
            if (renderToken === token && format == surfaceFormat &&
                width == widthPx && height == heightPx && nativeSurface === surface) return@enqueue
            val old = DrawingTransform(widthPx, heightPx, camera.zoom, camera.x, camera.y, source?.viewTwist ?: 0.0)
            val anchor = old.screen(MeasurePoint(0.0, 0.0))
            val retained =
                if (!first && openingCamera == null && widthPx > 1 && heightPx > 1 && focus == null)
                    Focus(
                        MeasurePoint(0.0, 0.0),
                        anchor.x.toFloat(),
                        anchor.y.toFloat(),
                        camera.zoom * minOf(widthPx, heightPx) / 2,
                    )
                else null
            joinAcquisition()
            val resized = lifetime.use(token) { handle == 0L || VulkanNative.resize(handle, surface) } ?: return@enqueue
            if (!resized) destroyNative()
            // Allow one missed input vsync without briefly switching to full
            // detail. Finger-up still requests the final detail immediately.
            surfaceFormat = format
            renderToken = token
            nativeSurface = surface
            widthPx = width
            heightPx = height
            if (focus == null) openingCamera?.let(::restoreCamera)
            if (retained != null) focus = retained
            applyFocus()
            if (retained != null) focus = null
            requestRender()
        }
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        lastResize = null
        // Wait only for a window call already in flight. A retired token can
        // never acquire or present again. The native renderer owns its own
        // ANativeWindow reference until its queue is drained on the worker.
        lifetime.end()
        holderToken = null
        worker.postAtFrontOfQueue {
            renderToken = null
            nativeSurface = null
            discardInactive()
            destroyNative()
        }
    }

    private fun trimCache(critical: Boolean) {
        discardDevice()
        discardInactive()
        initial = null
        prepared = null
        if (paused || nativeSurface == null) {
            destroyNative()
            return
        }
        loaded?.releaseUploadedPages()
        if (critical && streaming) {
            // Release the allocation itself, keeping the last presented image until
            // the next interaction. Re-evaluate available memory before rebuilding.
            destroyNative()
            useWindow = true
        } else if (streaming) {
            val s = loaded ?: return
            worker.removeCallbacks(pump)
            val aspect = widthPx.toFloat() / heightPx
            val sx = camera.zoom / maxOf(1f, aspect)
            if (VulkanNative.stream(handle, s.vertices, sx, sx * aspect, camera.x, camera.y, true) == 0) {
                worker.postDelayed({ enqueue { if (loaded === s && streaming) trimCache(false) } }, retryMs)
            } else requestRender()
        }
        if (!BuildConfig.PRODUCTION) android.util.Log.i("OccTiles", "trim critical=$critical streaming=$streaming")
    }

    private val memoryCallbacks = object : android.content.ComponentCallbacks2 {
        override fun onConfigurationChanged(configuration: android.content.res.Configuration) {}
        override fun onLowMemory() = enqueue { trimCache(true) }
        override fun onTrimMemory(level: Int) {
            if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
                enqueue { trimCache(level == android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) }
            }
        }
    }

    private fun updateRefresh(hz: Float) {
        val refresh = hz.coerceIn(30f, 240f)
        if (frameMs == 1000f / refresh) return
        frameMs = 1000f / refresh
        settleMs = ceil(3000.0 / refresh).toLong().coerceAtLeast(32L)
        retryMs = (125f / refresh).toLong().coerceAtLeast(1)
        cadence.reset()
        if (gesturePending) {
            cancelTick()
            requestRender()
        }
    }

    private val displays = context.getSystemService(android.hardware.display.DisplayManager::class.java)
    private val refreshListener = object : android.hardware.display.DisplayManager.DisplayListener {
        override fun onDisplayAdded(id: Int) = Unit
        override fun onDisplayRemoved(id: Int) = Unit
        override fun onDisplayChanged(id: Int) {
            val current = display ?: return
            if (current.displayId != id) return
            val hz = current.refreshRate
            enqueue { updateRefresh(hz) }
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        displays?.registerDisplayListener(refreshListener, handler)
        context.applicationContext.registerComponentCallbacks(memoryCallbacks)
    }

    override fun onDetachedFromWindow() {
        displays?.unregisterDisplayListener(refreshListener)
        context.applicationContext.unregisterComponentCallbacks(memoryCallbacks)
        super.onDetachedFromWindow()
        worker.post {
            dead = true
            discardDevice()
            discardInactive()
            destroyNative()
            prepared = null
            initial = null
            source = null
            acquisition.shutdown()
            thread.quitSafely()
        }
    }

    private var x = 0f
    private var y = 0f
    private var singlePan = false
    private val pinchStart = PinchStart(max(1f, ViewConfiguration.get(context).scaledTouchSlop / 3f))
    private var startingPair = false
    private val initialScale = { dx: Float, dy: Float, ratio: Double, px: Float, py: Float ->
        transformGesture(dx, dy, ratio, px, py, true, direct = true)
    }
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
                    // The first detector sample has the same span as onScaleBegin.
                    if (startingPair) return true
                    transformGesture(
                        d.focusX - pinchX,
                        d.focusY - pinchY,
                        // Preserve stylus and quick-scale factors. For a standard
                        // pinch avoid rounding every span ratio to a float.
                        if (d.previousSpan > 0f && d.scaleFactor == d.currentSpan / d.previousSpan)
                            d.currentSpan.toDouble() / d.previousSpan
                        else d.scaleFactor.toDouble(),
                        pinchX,
                        pinchY,
                        true,
                        direct = true,
                    )
                    pinchX = d.focusX
                    pinchY = d.focusY
                    return true
                }
            },
        ).apply { isQuickScaleEnabled = false }
    var onTableDoubleTap: ((Float, Float) -> Unit)? = null
    var onPhotoTap: ((Float, Float) -> Boolean)? = null
    var onPinTap: ((Float, Float) -> Unit)? = null
    var onMarkupHold: ((Float, Float) -> Unit)? = null
    private val taps =
        GestureDetector(
            context,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onDown(e: MotionEvent) = true

                override fun onDoubleTap(e: MotionEvent): Boolean {
                    val table = onTableDoubleTap ?: return false
                    table(e.x, e.y)
                    return true
                }

                override fun onSingleTapUp(e: MotionEvent): Boolean {
                    if (onPhotoTap?.invoke(e.x, e.y) == true) return true
                    val tap = onPinTap ?: return false
                    tap(e.x, e.y)
                    return true
                }

                override fun onLongPress(e: MotionEvent) {
                    onMarkupHold?.invoke(e.x, e.y)
                }

            },
        )

    private fun scaleAt(factor: Float, x: Float, y: Float) {
        enqueue {
            openingCamera = null
            focus = null
            motion()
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
        // Android can batch two moves and leave the next refresh empty when
        // input and display run at the same frequency. Forward the raw samples
        // to the existing single-pending-frame queue during direct navigation.
        if (e.actionMasked == MotionEvent.ACTION_DOWN) requestUnbufferedDispatch(e)
        parent?.requestDisallowInterceptTouchEvent(true)
        taps.onTouchEvent(e)
        // Follow small deliberate span changes before the platform detector
        // crosses its larger threshold. Hand off on the same sample, once.
        startingPair = e.pointerCount == 2 && !pinch.isInProgress &&
            (e.actionMasked == MotionEvent.ACTION_POINTER_DOWN || e.actionMasked == MotionEvent.ACTION_MOVE)
        if (startingPair) {
            pinchStart.update(
                hypot(e.getX(1) - e.x, e.getY(1) - e.y),
                (e.x + e.getX(1)) * .5f,
                (e.y + e.getY(1)) * .5f,
                initialScale,
            )
        } else {
            pinchStart.reset()
        }
        pinch.onTouchEvent(e)
        startingPair = false
        if (pinch.isInProgress) pinchStart.reset()
        val movingPointer = e.actionMasked == MotionEvent.ACTION_MOVE
        // UP may be newer than the last MOVE. Consume the final delta only for
        // a pan, never for a tap, cancellation or the end of a pinch.
        val endingPan = e.actionMasked == MotionEvent.ACTION_UP && singlePan
        singlePan = movingPointer && !pinch.isInProgress && e.pointerCount == 1
        if ((singlePan || endingPan) && (e.x != x || e.y != y)) {
            transformGesture(e.x - x, e.y - y, 1.0, e.x, e.y, false, direct = !endingPan)
        }
        val at = if (e.actionMasked == MotionEvent.ACTION_POINTER_UP && e.actionIndex == 0) 1 else 0
        x = e.getX(at)
        y = e.getY(at)
        if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) finishGesture()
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
