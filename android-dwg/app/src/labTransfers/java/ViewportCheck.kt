package com.opencadcloud.bench

import android.app.ActivityManager
import android.app.Instrumentation
import android.app.Presentation
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.media.ImageReader
import android.os.*
import android.view.*
import androidx.activity.setViewTreeOnBackPressedDispatcherOwner
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.semantics.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.opencadcloud.acadrust.CadEngine
import java.io.File
import java.util.concurrent.*
import kotlin.math.*

/** A generated plan on an app-private display. Touch only its own drawing view. */
internal fun Instrumentation.checkViewport(report: Bundle, motion: Boolean, coordinateUi: Boolean, survey: Boolean, recordPin: Boolean, photoPin: Boolean) {
    val app = targetContext
    val root = java.nio.file.Files.createTempDirectory(app.cacheDir.toPath(), "viewport-").toFile()
    val verifier = Executors.newSingleThreadExecutor()
    val sink = ImageReader.newInstance(900, 720, PixelFormat.RGBA_8888, 3)
    val deliveries = ConcurrentLinkedQueue<Long>()
    val drain = if (!motion) null else HandlerThread("motion-output").apply { start() }
    sink.setOnImageAvailableListener({ source ->
        if (drain == null) source.acquireLatestImage()?.close()
        else source.acquireNextImage()?.use { deliveries.add(System.nanoTime()) }
    }, Handler(drain?.looper ?: app.mainLooper))
    val display = app.getSystemService(DisplayManager::class.java).createVirtualDisplay(
        "ACadRust viewport", 900, 720, 160, sink.surface,
        DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION)
    var page: Presentation? = null
    var owner: PanelOwner? = null
    lateinit var drawing: DrawingView
    fun <T> main(action: () -> T): T {
        val job = FutureTask<T> { action() }
        runOnMainSync(job)
        return job.get()
    }
    try {
        val x = 500000.125
        val y = 4500000.25
        val data = if (motion) {
            check(BuildConfig.READER_BENCH)
            app.assets.open(if (survey) "synthetic/survey-view.dwg" else "synthetic/dense-budget.dwg").use { it.readBytes() }
        } else {
            val frame = CadEngine.draftLine(CadFixtures.blank(), doubleArrayOf(x-100, y-80, x+100, y+80), 7)
            val base = CadEngine.draftLine(frame, doubleArrayOf(x, y+10, x+25, y+10), 1)
            CadEngine.draftLine(base, doubleArrayOf(x-25, y+35, x+6, y+35), 7)
        }
        val input = File(root, "camera.dwg").apply { writeBytes(data) }
        val key = CadTextGlyphs.sha256(input)
        val output = File(root, "$key.scene")
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(data)
        val opener = if (survey) DrawingOpenCoordinator(app, RecentDrawings(File(root, "history")), LocalDrawings(File(root, "plans"))) else null
        val stagedInput = if (survey) File(root, "stage.dwg") else input
        val start = SystemClock.elapsedRealtime()
        val staged = opener?.stage(android.net.Uri.fromFile(input), null, stagedInput, input.length(), null, null) { true }
        if (survey) check(staged?.hash == key && staged.tryExternalReader)
        val decodeStart = SystemClock.elapsedRealtime()
        val info = decodeFixture(app, stagedInput, output, tryExternal = staged?.tryExternalReader ?: true,
            planKey = if (motion) null else android.util.Base64.encodeToString(digest, android.util.Base64.NO_WRAP))
        val decoded = SystemClock.elapsedRealtime()
        check(info.getString("dwgReader") == "ACadRust")
        val prepared = RendererController(app.getSystemService(ActivityManager::class.java),
            output, null, null, verifier) { true }.prepare(info, false, null, SceneDirectory(root, key), quiet = true)
        val ready = CompletableFuture<Long>()
        main {
            val window = Presentation(app, display.display)
            page = window
            drawing = DrawingView(window.context, { ready.completeExceptionally(it) }, { ready.complete(SystemClock.elapsedRealtime() - start) })
            drawing.snapIndex = prepared.snaps
            window.setContentView(drawing)
            window.show()
            drawing.scene(prepared.data, true, null, prepared.early, null)
        }
        val firstFrame = ready.get(15, TimeUnit.SECONDS)
        if (motion) {
            check(info.getInt("segments") == (if (survey) 171200 else 65280) && info.getLong("droppedSnaps") == 0L &&
                info.getLong("droppedCurves") == 0L)
            report.putString("reader", info.getString("dwgReader"))
            report.putString("sha", key)
            report.putLong("stageMs", decodeStart - start)
            report.putLong("serviceMs", decoded - decodeStart)
            report.putLong("planMs", info.getLong("planMs"))
            report.putLong("nativeMs", info.getLong("nativeCallWallMs"))
            report.putLong("firstFrameMs", firstFrame)
            report.putFloat("refresh", display.display.refreshRate)
        }
        val units = info.getInt("insunits")
        if (!motion) check(units == 0) { "A blank plan must remain unitless after editing" }
        val scale = info.getDouble("modelScale")
        val ox = info.getDouble("modelOriginX")
        val oy = info.getDouble("modelOriginY")
        val target = MeasurePoint((x-ox)/scale, (y+10-oy)/scale)
        if (coordinateUi) {
            main {
                val host = PanelOwner().also { owner = it }
                drawing.setViewTreeLifecycleOwner(host)
                drawing.setViewTreeSavedStateRegistryOwner(host)
                drawing.setViewTreeOnBackPressedDispatcherOwner(host)
            }
            checkCoordinateUi(drawing, data, DraftBinding(input.toURI().toString(), key, "$ox:$oy:$scale"), report)
            return
        }
        fun verify(pose: DrawingTransform) {
            val p = pose.screen(target)
            val sx = p.x.roundToInt()
            val sy = p.y.roundToInt()
            check(sx in 12 until pose.width-12 && sy in 12 until pose.height-12)
            val at = pose.model(sx+3f, sy+2f)
            val radius = abs(pose.model(sx+19f, sy+2f).x-at.x)
            val hit = checkNotNull(prepared.snaps.pick(at, radius, null, SnapOptions(setOf(SnapMode.ENDPOINT)), null))
            check(hypot(hit.point.x*scale+ox-x, hit.point.y*scale+oy-(y+10)) < 1e-6)
            val pixels = Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888)
            val copied = CompletableFuture<Int>()
            main {
                PixelCopy.request(drawing.renderSurface, Rect(sx-12, sy-12, sx+12, sy+12), pixels,
                    { copied.complete(it) }, Handler(app.mainLooper))
            }
            check(copied.get(3, TimeUnit.SECONDS) == PixelCopy.SUCCESS)
            val red = (0 until 24).filter { col -> (9..15).any { line ->
                val c = pixels.getPixel(col, line)
                Color.red(c) > Color.green(c)+40 && Color.red(c) > Color.blue(c)+40
            } }
            check(red.isNotEmpty() && red.first() in 9..15) { "Unexpected endpoint pixels $red" }
            pixels.recycle()
        }
        val initial = main { drawing.transform }
        if (!motion) verify(initial)
        var down = 0L
        fun touch(action: Int, px: Float, other: Float? = null, py: Float = 360f) {
            main {
                check(drawing.display.displayId == display.display.displayId &&
                    drawing.context.packageName == "com.opencadcloud.acadrust.lab")
                val now = SystemClock.uptimeMillis()
                if (action == MotionEvent.ACTION_DOWN) down = now
                val n = if (other == null) 1 else 2
                val props = Array(n) { i -> MotionEvent.PointerProperties().apply {
                    id = i
                    toolType = MotionEvent.TOOL_TYPE_FINGER
                } }
                val coords = Array(n) { i -> MotionEvent.PointerCoords().apply {
                    this.x = if (i == 0) px else checkNotNull(other)
                    this.y = py
                    pressure = 1f
                } }
                val event = MotionEvent.obtain(down, now, action, n, props, coords, 0, 0,
                    1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
                try { check(drawing.dispatchTouchEvent(event)) } finally { event.recycle() }
            }
            if (!motion) SystemClock.sleep(45)
        }
        if (motion) {
            val surface = main { drawing.renderSurface as VulkanDrawingView }
            val second = 1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT
            fun surveyPick(pose: DrawingTransform) {
                val center = pose.model(pose.width / 2f, pose.height / 2f)
                fun grid(value: Double) = round(value / 4).coerceIn(0.0, 39.0) * 4
                val px = grid(center.x * scale + ox)
                val py = grid(center.y * scale + oy)
                val screen = pose.screen(MeasurePoint((px - ox) / scale, (py - oy) / scale))
                check(screen.x in 0.0..pose.width.toDouble() && screen.y in 0.0..pose.height.toDouble())
                val query = pose.model(screen.x.toFloat(), screen.y.toFloat())
                val hit = checkNotNull(prepared.snaps.nearest(query, .001 / scale, SnapOptions(setOf(SnapMode.ENDPOINT))))
                check(hypot(hit.point.x * scale + ox - px, hit.point.y * scale + oy - py) < 1e-6)
            }
            if (survey) surveyPick(initial)
            fun motion(zoom: Boolean) {
                SystemClock.sleep(350)
                val before = main { drawing.transform }
                val frames = ConcurrentLinkedQueue<Pair<Long, Boolean>>()
                surface.benchmarkFrame = { coarse -> frames.add(System.nanoTime() to coarse) }
                touch(MotionEvent.ACTION_DOWN, 350f)
                if (zoom) touch(MotionEvent.ACTION_POINTER_DOWN or second, 350f, 550f)
                val begin = System.nanoTime()
                // Fixed 120 Hz input, independent of the render worker. Skip missed deadlines.
                var step = 1L
                while (true) {
                    val wait = begin + step * 1_000_000_000L / 120 - System.nanoTime()
                    if (wait > 0) TimeUnit.NANOSECONDS.sleep(wait)
                    val elapsed = System.nanoTime() - begin
                    val dx = 120f * (elapsed / 3e9).coerceAtMost(1.0).toFloat()
                    if (zoom) touch(MotionEvent.ACTION_MOVE, 350f-dx, 550f+dx)
                    else touch(MotionEvent.ACTION_MOVE, 350f+dx)
                    if (elapsed >= 3_000_000_000L) break
                    step = max(step + 1, (System.nanoTime()-begin)*120/1_000_000_000L + 1)
                }
                surface.benchmarkFrame = null
                if (zoom) touch(MotionEvent.ACTION_POINTER_UP or second, 230f, 670f)
                touch(MotionEvent.ACTION_UP, if (zoom) 230f else 470f)
                SystemClock.sleep(350)
                val after = main { drawing.transform }
                if (survey) surveyPick(after)
                val delta = if (zoom) after.zoom/before.zoom else (after.panX-before.panX)*after.width/2
                check(if (zoom) abs(delta-2.2.pow(1.5)) < .01 else abs(delta-120f) < 1f) { "Motion delta $delta" }
                val delivered = deliveries.filter { it - begin in 250_000_000L until 3_000_000_000L }
                check(delivered.size > 1)
                val gaps = delivered.zipWithNext { a,b -> (b-a)/1e6 }.sorted()
                val tail = gaps[ceil(gaps.size * .95).toInt()-1]
                report.putString(if (zoom) "zoomOutput" else "panOutput",
                    "images=${delivered.size} p95Ms=$tail slow=${gaps.count { it > 25 }}")
                val times = frames.filter { it.first - begin in 250_000_000L until 3_000_000_000L }
                check(times.size >= 2)
                val intervals = times.zipWithNext { a,b -> (b.first-a.first)/1e6 }.sorted()
                val p95 = intervals[ceil(intervals.size * .95).toInt()-1]
                report.putString(if (zoom) "zoom" else "pan",
                    "frames=${times.size} p95Ms=$p95 slow=${intervals.count { it > 25 }} coarse=${times.count { it.second }} delta=$delta")
            }
            motion(false)
            motion(true)
            return
        }
        val pin = androidx.compose.runtime.mutableStateOf<PinPlacement?>(null)
        var tapped: PinPlacement? = null
        val photo = androidx.compose.runtime.mutableStateOf<MeasurePoint?>(null)
        var heading: Double? = null
        val photoBinding = DraftBinding(input.toURI().toString(), key, "$ox:$oy:$scale")
        if (recordPin || photoPin) {
            main {
                val host = PanelOwner().also { owner = it }
                drawing.setViewTreeLifecycleOwner(host)
                drawing.setViewTreeSavedStateRegistryOwner(host)
                drawing.setViewTreeOnBackPressedDispatcherOwner(host)
                val layer = ComposeView(drawing.context).apply {
                    setContent {
                        MaterialTheme {
                            if (photoPin) AdaptiveAppLayout {
                                androidx.compose.foundation.layout.Box {
                                    val anchor = photo.value
                                    if (anchor == null) DrawingPlacementTap(drawing) { pose, px, py ->
                                        photo.value = drawingPhotoPoint(pose, photoBinding.frame, px, py)
                                    } else PhotoDirection(drawing, photoBinding, anchor, { error("Cancelled") }) {
                                        heading = it
                                    }
                                }
                            } else PinPlacementOverlay(drawing, pin.value) { pin.value = it }
                        }
                    }
                }
                drawing.addView(layer, ViewGroup.LayoutParams(-1, -1))
            }
            val deadline = SystemClock.uptimeMillis() + 4000
            while (!main { drawing.onPinTap != null }) {
                check(SystemClock.uptimeMillis() < deadline)
                SystemClock.sleep(30)
            }
        }
        if (recordPin) {
            val at = initial.screen(target)
            touch(MotionEvent.ACTION_DOWN, at.x.toFloat(), py = at.y.toFloat())
            touch(MotionEvent.ACTION_UP, at.x.toFloat(), py = at.y.toFloat())
            tapped = main { checkNotNull(pin.value) }
            check(tapped.camera == initial)
            // MotionEvent quantizes fractional pixel coordinates. Compare the received
            // tap to the intended screen pixel, then demand exact stability across gestures.
            val pixel = initial.screen(tapped.point)
            check(hypot(pixel.x - at.x, pixel.y - at.y) < .001)
        }
        touch(MotionEvent.ACTION_DOWN, 350f)
        touch(MotionEvent.ACTION_MOVE, 380f)
        touch(MotionEvent.ACTION_UP, 390f)
        SystemClock.sleep(250)
        val panned = main { drawing.transform }
        check(abs(panned.screen(target).x - initial.screen(target).x - 40) < 1.0)
        verify(panned)
        if (photoPin) {
            check(main { photo.value } == null)
            var hit = false
            main { drawing.onPhotoTap = { _, _ -> hit = true; true } }
            touch(MotionEvent.ACTION_DOWN, 190f)
            touch(MotionEvent.ACTION_UP, 190f)
            main { check(hit && photo.value == null); drawing.onPhotoTap = null }
            val at = panned.screen(target)
            val px = at.x.toFloat()
            val py = at.y.toFloat()
            touch(MotionEvent.ACTION_DOWN, px, py = py)
            touch(MotionEvent.ACTION_UP, px, py = py)
            val deadline = SystemClock.uptimeMillis() + 4000
            while (!main { photo.value != null && drawing.onPinTap == null }) {
                check(SystemClock.uptimeMillis() < deadline) { "Missing photo anchor" }
                SystemClock.sleep(30)
            }
            // Aim north, then release east. A pinch must preserve the release direction.
            touch(MotionEvent.ACTION_DOWN, px, py = py - 80f)
            touch(MotionEvent.ACTION_UP, px + 80f, py = py)
        }
        val second = 1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT
        touch(MotionEvent.ACTION_DOWN, 340f)
        touch(MotionEvent.ACTION_POINTER_DOWN or second, 340f, 560f)
        touch(MotionEvent.ACTION_MOVE, 315f, 585f)
        touch(MotionEvent.ACTION_MOVE, 280f, 620f)
        touch(MotionEvent.ACTION_POINTER_UP or second, 280f, 620f)
        touch(MotionEvent.ACTION_UP, 280f)
        SystemClock.sleep(250)
        val zoomed = main { drawing.transform }
        check(zoomed.zoom > panned.zoom * 1.1f)
        verify(zoomed)
        if (photoPin) {
            fun confirm(node: SemanticsNode): Boolean {
                if (node.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(ui("Fotoğraf ekle")) == true)
                    return node.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke() == true
                return node.children.any(::confirm)
            }
            main {
                val anchor = checkNotNull(photo.value)
                check(hypot(anchor.x - x, anchor.y - (y + 10)) < .001)
                check(confirm(checkNotNull(drawing.panelRoot()).semanticsOwner.rootSemanticsNode))
                val angle = checkNotNull(heading)
                check(minOf(angle, 360.0 - angle) < .01) { "Unexpected heading $angle" }
            }
            report.putString("photo", "Pan, marker priority, DWG position and final bearing after pinch")
            return
        }
        if (recordPin) {
            val selected = main { checkNotNull(pin.value) }
            val binding = DraftBinding(input.toURI().toString(), key, "$ox:$oy:$scale")
            val fields = mutableMapOf<String, String>()
            selected.capture(fields, binding, input.name)
            val world = checkNotNull(worldPin(fields))
            val picked = checkNotNull(tapped)
            check(selected == picked)
            check(world == MeasurePoint(ox + picked.point.x * scale, oy + picked.point.y * scale))
            check(selected.camera == initial && fields["_sourceHash"] == key && "_camera" in fields)
            val portrait = zoomed.copy(width = zoomed.height, height = zoomed.width)
            val restored = checkNotNull(pinPose(PinTarget(binding.uri, input.name, world, fields), binding.frame, portrait))
            check(hypot(restored.point.x - picked.point.x, restored.point.y - picked.point.y) < 1e-10)
            check(abs(zoomed.screen(selected.point).x - zoomed.screen(target).x) < .01)
            report.putString("pin", "World XY and tap camera retained after pan, pinch and portrait pose restore")
            return
        }
        val registry = panelRegistry()
        val ramCoordinates = RamCoordinates()
        val mode = androidx.compose.runtime.mutableStateOf("measure")
        val overlay = main {
            val lifecycleOwner = PanelOwner().also { owner = it }
            drawing.setViewTreeLifecycleOwner(lifecycleOwner)
            drawing.setViewTreeSavedStateRegistryOwner(lifecycleOwner)
            drawing.setViewTreeOnBackPressedDispatcherOwner(lifecycleOwner)
            ComposeView(drawing.context).apply {
                setContent {
                    androidx.compose.runtime.CompositionLocalProvider(
                        androidx.activity.compose.LocalActivityResultRegistryOwner provides registry
                    ) {
                        MaterialTheme {
                            AdaptiveAppLayout {
                                MeasurementOverlay(drawing, null, "$ox:$oy:$scale", scale, units,
                                    mode.value, "camera.dwg", false, { _, _ -> error("Unexpected write") },
                                    null, {}, {}, {}, {}, ramCoordinates)
                            }
                        }
                    }
                }
                drawing.addView(this, ViewGroup.LayoutParams(-1, -1))
            }
        }
        fun labels(node: SemanticsNode): List<String> =
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } +
                node.children.flatMap { labels(it) }
        fun awaitLabels(predicate: (List<String>) -> Boolean) {
            val deadline = SystemClock.uptimeMillis() + 4000
            do {
                val values = main { overlay.panelRoot()?.semanticsOwner?.rootSemanticsNode?.let(::labels).orEmpty() }
                if (predicate(values)) return
                check(SystemClock.uptimeMillis() < deadline) { "Unexpected measurement panel: $values" }
                SystemClock.sleep(40)
            } while (true)
        }
        awaitLabels { values -> values.count { it == "—" } == 2 }
        fun tap(point: MeasurePoint, offset: Float) {
            val p = zoomed.screen(point)
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                touch(action, p.x.toFloat()+offset, py = p.y.toFloat()+offset)
            }
        }
        tap(target, 4f)
        tap(MeasurePoint(target.x + 25.0/scale, target.y), -4f)
        val precision = app.getSharedPreferences("measurement-display", 0)
            .getInt("precision", MeasurementUnits.DEFAULT_PRECISION)
        val format = MeasurementUnits.Formatter(MeasurementUnits.resolve(units, 0, 0), precision,
            java.util.Locale.forLanguageTag(AppLanguage.code))
        val length = format.distance(25.0)
        check(length.none { it.isLetter() })
        val angle = format.angle(0.0)
        awaitLabels { length in it && angle in it }
        report.putString("measurement", "$length / $angle after two offset taps")
        main { mode.value = "coordinates" }
        awaitLabels { values -> values.any { it.endsWith(" 0/255") } }
        // Keep the touch clear of the top-right coordinate panel.
        touch(MotionEvent.ACTION_DOWN, 180f, py = 480f)
        touch(MotionEvent.ACTION_UP, 180f, py = 480f)
        awaitLabels { values -> values.any { it.endsWith(" 1/255") } }
        main { mode.value = "measure" }
        awaitLabels { values -> values.count { it == "—" } == 2 }
        main { mode.value = "coordinates" }
        awaitLabels { values -> values.any { it.endsWith(" 1/255") } }
        report.putString("ramCoordinates", "point retained across tool change")
        main { mode.value = "area" }
        awaitLabels { values -> values.count { it == "—" } == 2 }
        fun point(dx: Double, dy: Double) = MeasurePoint(target.x + dx/scale, target.y + dy/scale)
        tap(point(-25.0, 25.0), 2f)
        tap(point(6.0, 25.0), -2f)
        // Offset the third tap along the lower segment. Only the normal from B yields this perimeter.
        val foot = point(6.0, 0.0)
        tap(foot, 4f)
        val area = format.area(31.0 * 25 / 2)
        val perimeter = format.length(31.0 + 25 + hypot(31.0, 25.0))
        awaitLabels { area in it && perimeter in it }
        fun drag(from: MeasurePoint, to: MeasurePoint) {
            touch(MotionEvent.ACTION_DOWN, from.x.toFloat(), py = from.y.toFloat())
            touch(MotionEvent.ACTION_MOVE, to.x.toFloat(), py = to.y.toFloat())
            touch(MotionEvent.ACTION_UP, to.x.toFloat(), py = to.y.toFloat())
        }
        val corner = zoomed.screen(point(25.0, 0.0))
        drag(zoomed.screen(foot), corner)
        val moved = format.length(31.0 + hypot(19.0, 25.0) + hypot(50.0, 25.0))
        awaitLabels { area in it && moved in it }
        drag(corner.copy(x = corner.x + 70), corner.copy(x = corner.x + 110))
        check(abs(main { drawing.transform.screen(target).x } - zoomed.screen(target).x - 40) < 1.0)
        awaitLabels { area in it && moved in it }
        report.putString("area", "$area / $perimeter to $moved after drag, unchanged by pan")
        main { mode.value = "measure" }
        awaitLabels { values -> values.count { it == "—" } == 2 }
        val pose = main { drawing.transform }
        val startPoint = pose.screen(target)
        val middle = pose.screen(point(12.5, 0.0))
        val endPoint = pose.screen(point(25.0, 0.0))
        val half = format.distance(12.5)
        touch(MotionEvent.ACTION_DOWN, startPoint.x.toFloat(), py = startPoint.y.toFloat())
        touch(MotionEvent.ACTION_UP, startPoint.x.toFloat(), py = startPoint.y.toFloat())
        touch(MotionEvent.ACTION_DOWN, middle.x.toFloat(), py = middle.y.toFloat())
        awaitLabels { half in it && angle in it }
        touch(MotionEvent.ACTION_MOVE, endPoint.x.toFloat(), py = endPoint.y.toFloat())
        awaitLabels { length in it && angle in it }
        touch(MotionEvent.ACTION_UP, endPoint.x.toFloat(), py = endPoint.y.toFloat())
        drag(endPoint, middle)
        awaitLabels { half in it && angle in it }
        drag(startPoint.copy(x = startPoint.x - 70), startPoint.copy(x = startPoint.x - 110))
        check(abs(main { drawing.transform.screen(target).x } - startPoint.x + 40) < 1.0)
        awaitLabels { half in it && angle in it }
        report.putString("distanceDrag", "$half preview to $length, endpoint back to $half, unchanged by pan")
        report.putString("viewport", "ACadRust Vulkan, 40 px pan, zoom ${zoomed.zoom/panned.zoom}, 3 endpoint pixels and picks")
    } finally {
        main { page?.dismiss(); owner?.lifecycle?.currentState = Lifecycle.State.DESTROYED }
        display.release()
        sink.setOnImageAvailableListener(null, null)
        drain?.quitSafely()
        drain?.join()
        sink.close()
        verifier.shutdownNow()
        root.deleteRecursively()
    }
}
