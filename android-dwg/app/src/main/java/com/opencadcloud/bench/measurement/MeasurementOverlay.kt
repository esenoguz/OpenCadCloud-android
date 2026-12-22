package com.opencadcloud.bench

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.hypot

/** Points stay in drawing coordinates while the camera moves independently. */
@Composable
internal fun MeasurementOverlay(
    view: DrawingView,
    binding: DraftBinding?,
    scale: Double,
    unitCode: Int,
    mode: String,
    scene: String,
    saving: Boolean,
    saveTable: (CoordinateTable, (String?) -> Unit) -> Unit,
    table: CoordinateTable?,
    catalog: ((List<CoordinateTable>) -> Unit) -> Unit,
    selectTable: (CoordinateTable?) -> Unit,
    onMode: (String) -> Unit,
    onClose: () -> Unit,
) {
    val cancellation = remember { GestureCancellation() }
    var snapOptions by rememberSnapOptions()
    var snapSettings by remember { mutableStateOf(false) }
    var movingIndex by remember { mutableIntStateOf(-1) }
    if (snapSettings) SnapSettings(snapOptions, { snapOptions = it }, { snapSettings = false })
    val journal = rememberDraftJournal(if (table == null) binding else null, mode)
    var travelJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    val edits = remember(binding) { mutableMapOf<Long, List<MeasurePoint>>() }
    val restored = remember(journal) { journal?.restore() }
    var points by remember(mode, scene, table, binding?.uri, binding?.frame, if(mode == "coordinates") binding?.revision else null) {
        mutableStateOf(table?.let { edits[it.handle] ?: it.rows } ?: runCatching { DraftSession.points(restored?.optJSONArray("points")) }.getOrDefault(emptyList()))
    }
    var completed by remember(mode, scene, binding?.uri, binding?.frame) { mutableStateOf(restored?.optBoolean("completed") ?: false) }
    SideEffect {
        // During a save the new revision arrives before the decoder publishes its new frame.
        // Keep the committed journal intact until both refer to the same drawing.
        if (!saving) journal?.write(org.json.JSONObject().put("points", DraftSession.points(points)).put("completed", completed))
    }
    var measurementSession by remember(mode, scene) { mutableIntStateOf(0) }
    var revision by remember { mutableIntStateOf(0) }
    DisposableEffect(view) {
        view.onCameraChanged = { revision++ }
        onDispose { view.onCameraChanged = null }
    }
    val accent = Color(0xff008be8)
    val labelBackground = MaterialTheme.colorScheme.background
    val labelPaint = remember {
        android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = android.graphics.Paint.Align.CENTER
            typeface =
                android.graphics.Typeface.create(
                    android.graphics.Typeface.DEFAULT,
                    android.graphics.Typeface.BOLD,
                )
        }
    }
    val density = LocalDensity.current
    var viewport by remember { mutableStateOf(IntSize(1, 1)) }
    val lensSize =
        minOf(with(density) { 148.dp.toPx() }, viewport.width.toFloat(), viewport.height.toFloat())
            .coerceAtLeast(1f)
    val snapRadius = with(LocalDensity.current) { 14.dp.toPx() }
    val lens = remember(view, lensSize) { DetailLens(view, lensSize.toInt()) }
    var lensFrame by remember(mode, scene) { mutableStateOf<DetailLens.Frame?>(null) }
    var activePoint by remember(mode, scene) { mutableStateOf<Offset?>(null) }
    var snapped by remember(mode, scene) { mutableStateOf<SnapHit?>(null) }
    val scope = rememberCoroutineScope()
    fun center(p: MeasurePoint, fit: CoordinateTable? = null) {
        travelJob?.cancel()
        travelJob = scope.launch { flyToCoordinate(view, p, fit) }
    }
    DisposableEffect(view, mode, binding) { onDispose { travelJob?.cancel() } }
    var hideJob by remember(lens, mode, scene) { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    DisposableEffect(lens, mode, scene) { onDispose { hideJob?.cancel(); lens.hide() } }
    fun magnify(point: MeasurePoint) {
        val p = view.transform.screen(point)
        val source = Offset(p.x.toFloat(), p.y.toFloat())
        activePoint = source
        lens.capture(source) { lensFrame = it }
    }
    val coordinates = mode == "coordinates"
    var preview by remember(mode, scene, lens, binding, snapOptions, measurementSession) { mutableStateOf<MeasurePoint?>(null) }
    fun pick(position: Offset): MeasurePoint {
        val t = view.transform
        val raw = t.model(position.x, position.y)
        val edge = t.model(position.x + snapRadius, position.y)
        val radius = kotlin.math.abs(edge.x - raw.x)
        val hit =
            view.snapIndex?.pick(
                raw,
                radius,
                snapped,
                snapOptions,
                points.filterIndexed { i, _ -> i != movingIndex }.firstOrNull(),
            )
        snapped = hit
        val point = hit?.point ?: raw
        magnify(point)
        if (coordinates && hit != null) {
            val z = hit.z ?: view.snapIndex?.nearest(point, 1e-9, SnapOptions())?.z
            return point.copy(z = z)
        }
        return point
    }
    val handleDensity = LocalDensity.current
    fun number(v: Double) = String.format(Locale.US, "%.2f", v)
    val drawingTransform = remember(revision) { view.transform }
    var placing by remember(mode, scene) { mutableStateOf(false) }
    val context = androidx.compose.ui.platform.LocalContext.current
    val showZ = coordinates && (table?.hasZ == true || remember(context) { coordinatePrefs(context).getBoolean("showZ",false) })
    val areaMode = mode == "area"
    val visible = preview?.takeIf { points.size == 1 }?.let { points + it } ?: points
    val valid = points.size >= if (areaMode) 3 else 2
    Box(Modifier.fillMaxSize().drawingKeyboard {
        if (placing || saving || points.isEmpty()) false else {
            points = points.dropLast(1)
            completed = false
            snapped = null
            true
        }
    }.onSizeChanged { viewport = it }) {
        Canvas(
            Modifier.fillMaxSize().trackCancellation(cancellation).pointerInput(
                view,
                mode,
                scene,
                lens,
                measurementSession,
                snapOptions, placing, saving, binding,
            ) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    if (saving) return@awaitEachGesture
                    travelJob?.cancel()
                    hideJob?.cancel()
                    if (coordinates) {
                        lens.hide()
                        activePoint = null
                        lensFrame = null
                    }
                    val handleRadius = with(handleDensity) {
                        when (down.type) {
                            PointerType.Mouse -> 12.dp
                            PointerType.Stylus, PointerType.Eraser -> 24.dp
                            else -> Measurement.HANDLE_RADIUS_DP.dp
                        }.toPx()
                    }
                    snapped = null
                    val original = points
                    val wasCompleted = completed
                    val transform = view.transform
                    var multi = false
                    var moved = false
                    val index =
                        if (wasCompleted || placing) -1
                        else if (coordinates) coordinateHandle(
                            points, transform, down.position.x, down.position.y, handleDensity.density,
                            down.type == PointerType.Mouse
                        )
                        else
                            points.indices
                                .minByOrNull { i ->
                                    val screen = transform.screen(points[i])
                                    hypot(screen.x - down.position.x, screen.y - down.position.y)
                                }
                                ?.takeIf { i ->
                                    val screen = transform.screen(points[i])
                                    hypot(screen.x - down.position.x, screen.y - down.position.y) <=
                                        handleRadius
                                } ?: -1
                    // Keep the original finger-to-handle offset, so nearby grabs do not jump.
                    val grabOffset =
                        if (index >= 0)
                            transform.screen(points[index]).let {
                                Offset(it.x.toFloat(), it.y.toFloat()) - down.position
                            }
                        else Offset.Zero
                    movingIndex = index
                    val coordinatePick = coordinates && !placing
                    val second = !coordinates && !areaMode && !wasCompleted && original.size == 1 && index < 0
                    preview = if (second) pick(down.position) else null
                    var aiming = false
                    if (coordinatePick) {
                        if (index >= 0) magnify(original[index])
                        else if (original.size < 255) pick(down.position)
                    }
                    do {
                        val event = awaitPointerEvent()
                        if (cancellation.cancelled) {
                            points = original
                            completed = wasCompleted
                            snapped = null
                            break
                        }
                        val change = event.changes.firstOrNull { it.id == down.id }
                        if (event.changes.count { it.pressed } > 1) {
                            if (!multi) {
                                points = original
                                completed = wasCompleted
                                preview = null
                                multi = true
                                activePoint = null
                                lensFrame = null
                                snapped = null
                                lens.hide()
                            }
                            val center = event.calculateCentroid(useCurrent = false)
                            val pan = event.calculatePan()
                            val zoom = event.calculateZoom()
                            if (center.x.isFinite() && center.y.isFinite())
                                view.transformGesture(pan.x, pan.y, zoom, center.x, center.y, true)
                        } else if (multi) {
                            val pan = event.calculatePan()
                            view.transformGesture(
                                pan.x,
                                pan.y,
                                1f,
                                down.position.x,
                                down.position.y,
                            )
                        } else if (change != null) {
                            val travel = change.position - down.position
                            val justMoved =
                                !moved && travel.getDistance() > viewConfiguration.touchSlop
                            if (justMoved) {
                                moved = true
                                if (coordinatePick && index < 0) {
                                    // Pause to aim a new point, swipe immediately to pan.
                                    aiming = change.uptimeMillis - down.uptimeMillis >= 250 && original.size < 255
                                    if (!aiming) {
                                        activePoint = null
                                        lensFrame = null
                                        lens.hide()
                                        snapped = null
                                    }
                                }
                            }
                            if (second) {
                                val tip = pick(change.position)
                                if (change.pressed) preview = tip
                                else {
                                    points = original + tip
                                    preview = null
                                }
                            } else if (moved) {
                                if (index >= 0) {
                                    val p = pick(change.position + grabOffset)
                                    points =
                                        points.mapIndexed { i, old -> if (i == index) p else old }
                                } else if (aiming) {
                                    val p = pick(change.position)
                                    if (!change.pressed) points = original + p
                                } else {
                                    val pan =
                                        if (justMoved) travel
                                        else change.position - change.previousPosition
                                    view.transformGesture(
                                        pan.x,
                                        pan.y,
                                        1f,
                                        change.position.x,
                                        change.position.y,
                                    )
                                }
                            } else if (
                                !change.pressed &&
                                    change.previousPressed &&
                                    (coordinatePick || change.uptimeMillis - down.uptimeMillis <
                                        viewConfiguration.longPressTimeoutMillis)
                            ) {
                                // A tap on a coordinate handle must not append a duplicate row.
                                movingIndex = -1
                                if (placing) Unit else if (coordinates) {
                                    if (index < 0 && points.size < 255) points = points + pick(change.position)
                                } else if (wasCompleted || (!areaMode && points.size == 2)) {
                                    points = emptyList()
                                    snapped = null
                                } else if (points.size < 2048)
                                    points = points + pick(change.position)
                                completed = false
                            } else if (coordinatePick && index < 0 && original.size < 255) {
                                pick(change.position)
                            }
                        }
                        event.changes.forEach { it.consume() }
                    } while (event.changes.any { it.pressed })
                    preview = null
                    view.finishGesture()
                    movingIndex = -1
                    if (coordinatePick && !multi && !cancellation.cancelled && activePoint != null) {
                        // Leave enough time for PixelCopy even on a very short tap.
                        hideJob = scope.launch {
                            kotlinx.coroutines.delay(180)
                            snapped = null
                            activePoint = null
                            lensFrame = null
                            lens.hide()
                        }
                    } else {
                        if (coordinates) snapped = null
                        activePoint = null
                        lensFrame = null
                        lens.hide()
                    }
                }
            }
        ) {
            val screens = visible.map { drawingTransform.screen(it) }
            if (!coordinates && screens.size > 1) {
                val p = Path()
                p.moveTo(screens[0].x.toFloat(), screens[0].y.toFloat())
                screens.drop(1).forEach { p.lineTo(it.x.toFloat(), it.y.toFloat()) }
                if (areaMode && screens.size > 2) {
                    p.close()
                    drawPath(p, accent.copy(alpha = .14f))
                }
                drawPath(p, accent, style = Stroke(2.dp.toPx()))
            }
            if (!coordinates && !areaMode && screens.size == 2) {
                val a = screens[0]
                val b = screens[1]
                var angle = Math.toDegrees(kotlin.math.atan2(b.y - a.y, b.x - a.x)).toFloat()
                if (angle > 90f) angle -= 180f else if (angle < -90f) angle += 180f
                val label = number(Measurement.distance(visible, scale))
                val canvas = drawContext.canvas.nativeCanvas
                canvas.save()
                canvas.rotate(angle, ((a.x + b.x) / 2).toFloat(), ((a.y + b.y) / 2).toFloat())
                labelPaint.textSize = 14.sp.toPx()
                val x = ((a.x + b.x) / 2).toFloat()
                val y = ((a.y + b.y) / 2).toFloat() - 9.dp.toPx()
                labelPaint.style = android.graphics.Paint.Style.STROKE
                labelPaint.strokeWidth = 4.dp.toPx()
                labelPaint.color = labelBackground.toArgb()
                canvas.drawText(label, x, y, labelPaint)
                labelPaint.style = android.graphics.Paint.Style.FILL
                labelPaint.color = accent.toArgb()
                canvas.drawText(label, x, y, labelPaint)
                canvas.restore()
            }
            if (areaMode && screens.size >= 3) {
                // Polygon centroid relative to the first vertex avoids cancellation at large
                // coordinates.
                val o = screens.first()
                var crossSum = 0.0
                var cx = 0.0
                var cy = 0.0
                for (i in screens.indices) {
                    val a = screens[i]
                    val b = screens[(i + 1) % screens.size]
                    val ax = a.x - o.x
                    val ay = a.y - o.y
                    val bx = b.x - o.x
                    val by = b.y - o.y
                    val cross = ax * by - bx * ay
                    crossSum += cross
                    cx += (ax + bx) * cross
                    cy += (ay + by) * cross
                }
                val x =
                    if (kotlin.math.abs(crossSum) > 1e-8) o.x + cx / (3 * crossSum)
                    else screens.map { it.x }.average()
                val y =
                    if (kotlin.math.abs(crossSum) > 1e-8) o.y + cy / (3 * crossSum)
                    else screens.map { it.y }.average()
                val canvas = drawContext.canvas.nativeCanvas
                val label = number(Measurement.area(points, scale))
                labelPaint.textSize = 14.sp.toPx()
                val baseline = y.toFloat() - (labelPaint.ascent() + labelPaint.descent()) / 2
                labelPaint.style = android.graphics.Paint.Style.STROKE
                labelPaint.strokeWidth = 4.dp.toPx()
                labelPaint.color = labelBackground.toArgb()
                canvas.drawText(label, x.toFloat(), baseline, labelPaint)
                labelPaint.style = android.graphics.Paint.Style.FILL
                labelPaint.color = accent.toArgb()
                canvas.drawText(label, x.toFloat(), baseline, labelPaint)
            }
            screens.forEachIndexed { index, p ->
                val at = Offset(p.x.toFloat(), p.y.toFloat())
                if (coordinates) {
                    labelPaint.color = android.graphics.Color.WHITE
                    labelPaint.textSize = 12.sp.toPx()
                    val badge = at - Offset(0f, 20.dp.toPx())
                    drawCircle(coordinateInk(index), 14.dp.toPx(), badge)
                    drawContext.canvas.nativeCanvas.drawText((index+1).toString(), badge.x, badge.y+4.dp.toPx(), labelPaint)
                }
                drawCircle(if(coordinates) coordinateInk(index) else accent, 8.dp.toPx(), at)
                drawCircle(androidx.compose.ui.graphics.Color.White, 3.dp.toPx(), at)
            }
        }
        val panelBounds = if (coordinates && !placing) with(density) {
            androidx.compose.ui.geometry.Rect(
                (viewport.width - (if (showZ) 480.dp else 392.dp).toPx()).coerceAtLeast(0f), 0f,
                viewport.width.toFloat(), viewport.height * .46f + 20.dp.toPx()
            )
        } else null
        PointLens(activePoint, lensFrame, viewport, lensSize, snapped != null, panelBounds)
        snapped?.let { hit ->
            Canvas(Modifier.fillMaxSize()) {
                val p = drawingTransform.screen(hit.point)
                val at = Offset(p.x.toFloat(), p.y.toFloat())
                val r = 6.dp.toPx()
                val c = Color(0xffffb347)
                if (hit.kind == 2) drawCircle(c, r, at, style = Stroke(1.5.dp.toPx()))
                else
                    drawRect(
                        c,
                        at - Offset(r, r),
                        androidx.compose.ui.geometry.Size(r * 2, r * 2),
                        style = Stroke(1.5.dp.toPx()),
                    )
            }
        }
        if (coordinates) key(table?.handle) { CoordinatePanel(binding, points, view, placing, saving, showZ,
            table, catalog, { selected ->
                if (table != null) edits[table.handle] = points
                selectTable(selected)
                if (selected != null) center(selected.center, selected)
            }, { center(it) }, { points = emptyList() },
            { points = points.filterIndexed { i, _ -> i != it }; snapped = null },
            { active ->
                if (active) travelJob?.cancel()
                placing = active
            }, { from, to -> points = points.moveCoordinate(from, to) },
            { snapSettings = true }, onClose, saveTable) }
        else ReferenceMeasurePanel(
            Modifier.align(Alignment.BottomCenter),
            areaMode,
            completed,
            valid,
            number(
                if (areaMode) Measurement.perimeter(points, scale)
                else Measurement.distance(visible, scale)
            ),
            number(if (areaMode) Measurement.area(points, scale) else Measurement.angle(visible)),
            onMode,
            onClose,
            { snapSettings = true },
            view.lineweights,
            { view.lineweights = it },
            {
                completed = true
                snapped = null
                activePoint = null
                lensFrame = null
                lens.hide()
                measurementSession++
            },
            {
                points = emptyList()
                completed = false
                snapped = null
                activePoint = null
                lensFrame = null
                lens.hide()
                measurementSession++
            },
            {
                completed = false
                points = points.dropLast(1)
            },
            points.isNotEmpty(),
        )
    }
}
