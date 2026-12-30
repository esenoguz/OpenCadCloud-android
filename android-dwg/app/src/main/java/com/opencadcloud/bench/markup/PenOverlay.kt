package com.opencadcloud.bench

import android.view.MotionEvent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import java.util.Locale
import kotlinx.coroutines.delay
import kotlin.math.hypot

@Composable
private fun StraightPenGuide(
    view: DrawingView, camera: DrawingTransform, input: PenInput, modelScale: Double, unitCode: Int,
) {
    val language = AppLanguage.code
    val format = remember(view, unitCode, language) {
        val prefs = view.context.getSharedPreferences("measurement-display", 0)
        MeasurementUnits.Formatter(
            MeasurementUnits.resolve(unitCode, 0, 0),
            prefs.getInt("precision", MeasurementUnits.DEFAULT_PRECISION),
            Locale.forLanguageTag(language),
        )
    }
    val paint = remember {
        android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = android.graphics.Paint.Align.CENTER
            typeface = android.graphics.Typeface.DEFAULT_BOLD
        }
    }
    val colors = MaterialTheme.colorScheme
    Canvas(Modifier.fillMaxSize()) {
        val points = input.live.points
        if (points.size < 2) return@Canvas
        // Pressure adds interior samples. Only the final constrained endpoints define length.
        val a = points.first()
        val b = points.last()
        val length = hypot(b.x - a.x, b.y - a.y) * modelScale
        drawLineLength(camera.screen(a), camera.screen(b), format.distance(length),
            paint, colors.surface, colors.onSurface)
    }

    val density = androidx.compose.ui.platform.LocalDensity.current
    val size = minOf(with(density) { 148.dp.toPx() }, camera.width.toFloat())
    val lens = remember(view, size) { lazy { DetailLens(view, size.toInt()) } }
    val hit = input.snapped ?: return
    val point = camera.screen(hit.point)
    val target = Offset(point.x.toFloat(), point.y.toFloat())
    val detail = lens.value
    var frame by remember(detail, target) { mutableStateOf<DetailLens.Frame?>(null) }
    DisposableEffect(detail, target) { onDispose { detail.hide() } }
    LaunchedEffect(detail, target) {
        // A rapid jump between snaps can fall inside the lens capture throttle.
        detail.capture(target) { frame = it }
        delay(55)
        if (frame == null) detail.capture(target) { frame = it }
    }
    val bottom = with(density) { LocalAppLayout.current.contentBottom.roundToPx() }
    val start = input.live.points.firstOrNull()?.let(camera::screen)
    val avoid = start?.let {
        val middle = Offset((it.x.toFloat() + target.x) / 2, (it.y.toFloat() + target.y) / 2)
        androidx.compose.ui.geometry.Rect(middle, with(density) { 48.dp.toPx() })
    }
    PointLens(target, frame, IntSize(camera.width, (camera.height - bottom).coerceAtLeast(1)),
        size, snapped = true, avoid = avoid)
}

private val straightSnaps = SnapOptions(setOf(SnapMode.ENDPOINT, SnapMode.MIDPOINT))

internal class PenInput(private val view: DrawingView, private val straight: Boolean = false) {
    var hardwareEraser by mutableStateOf(false)
        private set
    private var activePointer = -1
    private var drawingWithFinger = false
    private var navigating = false
    private var camera = view.transform
    private var tolerance = 0.0
    private val points = ArrayList<MeasurePoint>()
    private val pressure = PenPressure()
    private var measurePressure = false
    private var lineStart: MeasurePoint? = null
    private var snapRadius = 0.0
    var snapped by mutableStateOf<SnapHit?>(null)
        private set

    private fun snap(point: MeasurePoint) =
        view.snapIndex?.nearest(point, snapRadius, straightSnaps)

    var live by mutableStateOf(PenPath(emptyList()))
        private set
    var eraserTip by mutableStateOf<Offset?>(null)
        private set

    private fun sample(x: Float, y: Float, force: Float, lifting: Boolean = false) {
        val p = camera.model(x,y)
        val last = points.lastOrNull()
        if (last == null || (straight && lifting) || hypot(p.x-last.x,p.y-last.y) > maxOf(1e-12,tolerance*.35)) {
            val capped = straight && points.size >= 4096
            if (capped) points[points.lastIndex] = p else points.add(p)
            pressure.add(force, lifting, replaceLast = capped)
        }
    }

    fun event(
        e: MotionEvent, penOnly: Boolean, maximumPixels: Float, erase: Boolean,
        onErase: (List<MeasurePoint>, Boolean) -> Unit,
        cancelErase: () -> Unit,
        finish: (PenPath) -> Unit,
    ): Boolean {
        val action = e.actionMasked
        val down = action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN
        val index = e.actionIndex
        val type = e.getToolType(index)
        val pen = type == MotionEvent.TOOL_TYPE_STYLUS || type == MotionEvent.TOOL_TYPE_ERASER
        val finger = type == MotionEvent.TOOL_TYPE_FINGER
        if (down && activePointer != -1 && drawingWithFinger && (pen || finger)) {
            // A second finger turns the unfinished stroke into a camera gesture.
            // Replay the first down so the viewer receives a complete pinch sequence.
            if (finger) {
                val first = e.findPointerIndex(activePointer)
                if (first >= 0) {
                    val start = MotionEvent.obtain(e.downTime, e.eventTime, MotionEvent.ACTION_DOWN,
                        e.getX(first), e.getY(first), e.metaState)
                    try {
                        view.dispatchTouchEvent(start)
                    } finally {
                        start.recycle()
                    }
                    navigating = true
                }
            }
            activePointer = -1
            eraserTip = null
            snapped = null
            cancelErase()
            points.clear()
            live = PenPath(emptyList())
        }
        val startFinger = action == MotionEvent.ACTION_DOWN && finger && !penOnly
        if (down && activePointer == -1 && (pen || startFinger)) {
            drawingWithFinger = finger
            hardwareEraser = e.getToolType(index) == MotionEvent.TOOL_TYPE_ERASER
            if (navigating) {
                val cancel = MotionEvent.obtain(e)
                cancel.action = MotionEvent.ACTION_CANCEL
                view.dispatchTouchEvent(cancel)
                cancel.recycle()
                navigating = false
            }
            activePointer = e.getPointerId(index)
            camera = view.transform
            if (straight && !erase && !hardwareEraser) {
                snapRadius = camera.modelLength(14.0 * view.resources.displayMetrics.density)
                val start = camera.model(e.getX(index), e.getY(index))
                snapped = snap(start)
                lineStart = snapped?.point ?: start
            }
            val stylus = if (type == MotionEvent.TOOL_TYPE_STYLUS && maximumPixels > 0) e.deviceId else null
            measurePressure = stylus != null
            pressure.begin(stylus, maximumPixels / camera.pixelsPerModelUnit)
            tolerance = 1.5 / (camera.zoom * minOf(camera.width,camera.height))
            points.clear()
        }
        if (activePointer == -1) {
            if (action == MotionEvent.ACTION_DOWN) navigating = e.getToolType(index) == MotionEvent.TOOL_TYPE_FINGER
            if (navigating) view.dispatchTouchEvent(e)
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) navigating = false
            return true
        }
        val i = e.findPointerIndex(activePointer)
        if (action == MotionEvent.ACTION_CANCEL || i < 0) {
            activePointer = -1
            eraserTip = null
            snapped = null
            cancelErase()
            live = PenPath(emptyList())
            return true
        }
        val up = index == i && (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_POINTER_UP)
        for (h in 0 until e.historySize) {
            sample(e.getHistoricalX(i,h), e.getHistoricalY(i,h),
                if (measurePressure) e.getHistoricalPressure(i,h) else 0f)
        }
        sample(e.getX(i), e.getY(i), if (measurePressure) e.getPressure(i) else 0f, up)
        if (hardwareEraser || erase) {
            // Only sweep the new samples. Keep one endpoint to bridge fast moves.
            if (e.flags and MotionEvent.FLAG_CANCELED != 0) {
                cancelErase()
                activePointer = -1
                eraserTip = null
                live = PenPath(emptyList())
                points.clear()
                return true
            }
            // Follow the active tip in canvas pixels, independent of path simplification.
            eraserTip = if (up) null else Offset(e.getX(i), e.getY(i))
            onErase(points, up)
            val cursor = points.last()
            points.clear()
            if (up) activePointer = -1 else points.add(cursor)
            return true
        }
        if (straight) {
            val end = points.last()
            if (!down || index != i) snapped = snap(end)
            val line = straightPenPath(lineStart ?: points.first(), snapped?.point ?: end,
                pressure.widths(), tolerance, snappedEnd = snapped != null)
            if (up) {
                if (e.flags and MotionEvent.FLAG_CANCELED == 0 && line.points.size >= 2) finish(line)
                activePointer = -1
                snapped = null
                points.clear()
                live = PenPath(emptyList())
            } else live = line
            return true
        }
        if (up || points.size >= 4096) {
            if (e.flags and MotionEvent.FLAG_CANCELED == 0) {
                val path = PenPath(points.toList(), pressure.widths()).simplify(tolerance)
                if (path.points.size > 2 || path.points.first() != path.points.last()) finish(path)
                else finish(PenPath(listOf(path.points.first())))
            }
            if (up) activePointer = -1
            val seam = points.last()
            points.clear()
            if (!up) {
                points.add(seam)
                pressure.continueFromLastPoint()
            }
        }
        live = if (up) PenPath(emptyList()) else PenPath(points.toList(), pressure.widths())
        return true
    }
}

// Follow the same full-width trapezoids and bevels as the DWG reader.
private fun DrawScope.drawPressureInk(
    camera: DrawingTransform, points: List<MeasurePoint>, widths: List<Double>, color: Color,
) {
    val shape = Path()
    val halfScale = camera.pixelsPerModelUnit / 2
    var previousNormal: Offset? = null
    var a = camera.screen(points.first())
    for (i in 1 until points.size) {
        val b = camera.screen(points[i])
        val length = hypot(b.x - a.x, b.y - a.y)
        if (length <= 0.0) continue
        val normal = Offset(((a.y - b.y) / length).toFloat(), ((b.x - a.x) / length).toFloat())
        val start = Offset(a.x.toFloat(), a.y.toFloat())
        val end = Offset(b.x.toFloat(), b.y.toFloat())
        val radius = (widths[i - 1] * halfScale).toFloat()
        val left = normal * radius
        val right = normal * (widths[i] * halfScale).toFloat()
        shape.moveTo(start.x + left.x, start.y + left.y)
        shape.lineTo(start.x - left.x, start.y - left.y)
        shape.lineTo(end.x - right.x, end.y - right.y)
        shape.lineTo(end.x + right.x, end.y + right.y)
        shape.close()
        previousNormal?.let { previous ->
            val before = previous * radius
            shape.moveTo(start.x, start.y)
            if (previous.x * normal.y > previous.y * normal.x) {
                shape.lineTo(start.x - before.x, start.y - before.y)
                shape.lineTo(start.x - left.x, start.y - left.y)
            } else {
                shape.lineTo(start.x + left.x, start.y + left.y)
                shape.lineTo(start.x + before.x, start.y + before.y)
            }
            shape.close()
        }
        previousNormal = normal
        a = b
    }
    drawPath(shape, color)
}

private data class PenHover(val position: Offset, val erasing: Boolean)

private fun DrawScope.drawPenHover(tip: Offset, ink: Color, diameter: Float) {
    // Keep hairlines easy to locate without enlarging the actual ink sample.
    val guide = maxOf(6.dp.toPx(), diameter / 2 + 3.dp.toPx())
    drawCircle(Color.Black.copy(alpha = .65f), guide, tip, style = Stroke(1.6.dp.toPx()))
    drawCircle(Color.White, guide, tip, style = Stroke(.7.dp.toPx()))
    drawCircle(ink, diameter / 2, tip)
}

// Visibility may change before a replacement frame is presented. Wait for
// readiness and keep the same callback while listCatalog owns the save lock.
@Composable
internal fun rememberPenCatalog(
    binding: DraftBinding, hiddenLayers: Set<String>, busy: Boolean, erased: Set<Long>,
    load: (DraftBinding, Set<Long>, (Result<PenCatalog>) -> Unit) -> Unit,
    onFailure: () -> Unit,
): Result<PenCatalog>? {
    var result by remember(binding, hiddenLayers) { mutableStateOf<Result<PenCatalog>?>(null) }
    var started by remember(binding, hiddenLayers) { mutableStateOf(false) }
    LaunchedEffect(binding, hiddenLayers, busy) {
        if (!busy && !started) {
            started = true
            load(binding, erased) {
                result = it
                if (it.isFailure) onFailure()
            }
        }
    }
    return result
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun PenOverlay(
    view: DrawingView, binding: DraftBinding, modelScale: Double, unitCode: Int, saving: Boolean, close: () -> Unit,
    load: (DraftBinding, Set<Long>, (Result<PenCatalog>) -> Unit) -> Unit,
    save: (DraftBinding, PenEdits, List<SavedPen>, (String?) -> Unit) -> Unit,
    pen: PenPreferences,
    hiddenLayers: Set<String>,
    hiddenDraftDialog: @Composable (Set<String>) -> Unit,
) {
    val layout = LocalAppLayout.current
    val journal = rememberDraftJournal(binding,"pen")
    val restored = remember(journal) { runCatching { PenHistory.restore(journal?.restore()) }.getOrNull() }
    if (restored == null) {
        UnreadableDraftDialog(close)
        return
    }
    var history by remember(journal) { mutableStateOf<PenHistory>(restored) }
    val edits = history.current
    var error by remember(binding, hiddenLayers) { mutableStateOf<String?>(null) }
    val catalog = rememberPenCatalog(binding, hiddenLayers, saving, edits.erased, load) {
        error = ui("Kayıtlı kalem çizgileri yüklenemedi.")
    }
    if (edits.erased.isNotEmpty()) {
        if (catalog == null) {
            BackHandler { if (!saving) close() }
            return
        }
        val loaded = catalog.getOrNull()
        if (loaded == null) {
            UnreadableDraftDialog(close)
            return
        }
        if (loaded.hiddenTargets.isNotEmpty()) {
            if (!saving) hiddenDraftDialog(loaded.hiddenTargets)
            return
        }
    }
    val saved = catalog?.getOrNull()?.strokes.orEmpty()
    // The shared lock also covers reading saved strokes when entering the pen tool.
    var writing by remember(binding) { mutableStateOf(false) }
    var preview by remember(view, binding) { mutableStateOf<PenEdits?>(null) }
    var straight by remember(binding) { mutableStateOf(false) }
    val input = remember(view, binding, straight) { PenInput(view, straight) }
    val color = pen.color
    val width = pen.width
    var erase by remember { mutableStateOf(false) }
    var paletteOpen by remember { mutableStateOf(true) }
    var confirm by remember { mutableStateOf(false) }
    var camera by remember(view) { mutableStateOf(view.transform) }
    DisposableEffect(view) {
        view.onCameraChanged = { camera = view.transform }
        onDispose { view.onCameraChanged = null }
    }
    val editable = remember(saved) {
        buildMap { for (record in saved) record.removal?.let { put(it.erasePenHandle, it) } }
    }
    val previewCuts = editable.isNotEmpty() && (erase || input.hardwareEraser ||
        (edits.erased.isNotEmpty() && editable.keys.containsAll(edits.erased)))
    if (previewCuts) DisposableEffect(view, binding) {
        view.setMarkup(emptyList(), 0f, "PEN")
        onDispose { view.setMarkup(emptyList(), 0f) }
    }
    fun update(next: PenHistory) {
        if (next === history) return
        if (!next.current.fitsBatch(binding, editable) || journal?.write(next.state()) == false) {
            error = ui("Taslak kurtarma sınırına ulaşıldı. Değişiklikleri DWG’ye kaydedin.")
            return
        }
        history = next
        error = null
    }
    fun change(next: PenEdits) = update(history.change(next))
    fun back() {
        if (!saving) {
            if (!history.current.dirty) close() else confirm = true
        }
    }
    val density = androidx.compose.ui.platform.LocalDensity.current
    val eraseRadius = with(density) { pen.eraserDiameter.dp.toPx() / 2f }
    val maximumPixels = if (erase || !pen.pressureEnabled) 0f else with(density) { (width * .08f).dp.toPx() }
    BackHandler { back() }
    var hoverTip by remember(input, erase, saving) { mutableStateOf<PenHover?>(null) }
    val hover = Modifier.pointerInput(input, erase, saving) {
        if (saving) return@pointerInput
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val hovering = event.type == PointerEventType.Enter || event.type == PointerEventType.Move
                hoverTip = if (!hovering) null else event.changes.firstOrNull {
                    !it.pressed && (it.type == PointerType.Eraser || it.type == PointerType.Stylus)
                }?.let { PenHover(it.position, erase || it.type == PointerType.Eraser) }
            }
        }
    }
    Box(Modifier.fillMaxSize()) {
        Canvas(Modifier.fillMaxSize().then(hover).pointerInteropFilter { event ->
            if (!saving && event.actionMasked == MotionEvent.ACTION_DOWN) paletteOpen = false
            if (saving) true else input.event(event, pen.penOnly, maximumPixels, erase,
                onErase = { samples, released ->
                    val radius = eraseRadius / view.transform.pixelsPerModelUnit
                    val next = (preview ?: history.current).erase(saved, samples, radius)
                    // A gesture has one undo step and a single draft write.
                    if (released) {
                        change(next)
                        preview = null
                    } else preview = next
                },
                cancelErase = { preview = null },
            ) { path ->
                if (path.points.size >= 2) {
                    update(history.append(PenStroke(color, path.points, width, path.widths)))
                }
            }
        }) {
            val t = camera
            fun drawInk(points: List<MeasurePoint>, ink: Int, weight: Int, widths: List<Double>?) {
                if (points.size < 2) return
                if (widths != null) {
                    drawPressureInk(t, points, widths, markupColor(ink))
                    return
                }
                val style = Stroke(width = penLinePixels(weight, view.lineweights), cap = StrokeCap.Butt, join = StrokeJoin.Bevel)
                val path = Path()
                points.forEachIndexed { index, point ->
                    val p = t.screen(point)
                    if (index == 0) path.moveTo(p.x.toFloat(),p.y.toFloat())
                    else path.lineTo(p.x.toFloat(),p.y.toFloat())
                }
                drawPath(path,markupColor(ink),style = style)
            }
            val displayed = preview ?: history.current
            if (previewCuts) for (record in saved) {
                if (record.handle !in displayed.erased) {
                    val ink = record.ink
                    drawInk(ink.points, ink.color, ink.width, ink.widths)
                }
            }
            displayed.strokes.forEach { drawInk(it.points,it.color,it.width,it.widths) }
            if (!erase && !input.hardwareEraser) {
                drawInk(input.live.points, color, width, input.live.widths)
            }
        }
        if (straight && !erase && !input.hardwareEraser && !saving) {
            StraightPenGuide(view, camera, input, modelScale, unitCode)
        }
        val eraserTint = MaterialTheme.colorScheme.error.copy(alpha = .22f)
        Canvas(Modifier.fillMaxSize()) {
            input.snapped?.let { hit ->
                val point = camera.screen(hit.point)
                val at = Offset(point.x.toFloat(), point.y.toFloat())
                val radius = 6.dp.toPx()
                val ink = Color(0xffffb347)
                val outline = Stroke(1.5.dp.toPx())
                if (hit.kind == 1) {
                    val triangle = Path().apply {
                        moveTo(at.x, at.y - radius)
                        lineTo(at.x + radius, at.y + radius)
                        lineTo(at.x - radius, at.y + radius)
                        this.close()
                    }
                    drawPath(triangle, ink, style = outline)
                } else {
                    drawRect(ink, at - Offset(radius, radius),
                        androidx.compose.ui.geometry.Size(radius * 2, radius * 2), style = outline)
                }
                snapCross(at)
            }
            val cursor = hoverTip
            if (cursor != null && !cursor.erasing && input.eraserTip == null) {
                drawPenHover(cursor.position, markupColor(color), penLinePixels(width, view.lineweights))
            }
            (input.eraserTip ?: cursor?.takeIf { it.erasing }?.position)?.let { tip ->
                // Keep both contrast rings inside the actual erasing diameter.
                val rim = minOf(1.dp.toPx(), eraseRadius / 4f)
                drawCircle(eraserTint, eraseRadius, tip)
                drawCircle(Color.Black, eraseRadius - rim / 2, tip, style = Stroke(rim))
                drawCircle(Color.White, eraseRadius - 1.5f * rim, tip, style = Stroke(rim))
            }
        }
        val erasingNow by remember(input) { derivedStateOf { input.eraserTip != null } }
        val ready = !saving && input.live.points.isEmpty() && !erasingNow
        PenPalette(pen, ready, erase, paletteOpen, onExpand = { paletteOpen = true },
            canUndo = history.canUndo, onUndo = { update(history.undo()) })
        Glass(Modifier.align(Alignment.BottomCenter).widthIn(max = layout.dockWidth)
            .padding(horizontal = layout.edge, vertical = layout.dockBottom).fillMaxWidth()) {
            Column(Modifier.padding(horizontal = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                error?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                Row(Modifier.fillMaxWidth().height(layout.dockHeight), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(enabled=ready,onClick=::back,modifier=Modifier.weight(1f)) { DockLabel("back",ui("Geri")) }
                    DockButton(
                        "edit", ui("Sadece Kalem"), selected = pen.penOnly,
                        modifier = Modifier.weight(1f), enabled = ready,
                    ) { pen.togglePenOnly() }
                    DockButton(
                        "line", ui("Linear"), selected = straight,
                        modifier = Modifier.weight(1f), enabled = ready && !erase,
                    ) { straight = !straight }
                    TextButton(enabled=ready,onClick={
                        erase = !erase
                        paletteOpen = true
                    },modifier=Modifier.weight(1f),
                        contentPadding=PaddingValues(0.dp)) {
                        DockLabel("eraser",ui("Silgi"),
                            if (erase) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onBackground)
                    }
                    TextButton(enabled=ready && edits.dirty,modifier=Modifier.weight(1f),onClick={
                        error = null
                        writing = true
                        save(binding,history.current,saved) { problem ->
                            writing = false
                            if (problem != null) error = problem
                        }
                    }) { DockLabel("save", if (writing) ui("Kaydediliyor…") else ui("Kaydet")) }
                }
            }
        }
    }
    if (confirm) AlertDialog(onDismissRequest={ confirm=false },
        text={ Text(ui("Kaydedilmemiş kalem çizimleri silinsin mi?")) },
        confirmButton={ TextButton(onClick={ update(PenHistory.restore(null)); close() }) { Text(ui("Değişiklikleri bırak")) } },
        dismissButton={ TextButton(onClick={ confirm=false }) { Text(ui("İptal")) } })
}
