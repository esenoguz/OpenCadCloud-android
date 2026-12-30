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
import androidx.compose.ui.graphics.drawscope.DrawScope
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

// RAM drawings have no journal. Keep only the coordinate list for this open drawing.
internal class RamCoordinates {
    val points = mutableStateOf<List<MeasurePoint>>(emptyList())
    val names = mutableStateOf<List<String?>>(emptyList())
    val importedHeights = mutableStateMapOf<Long, Boolean>()
}

private data class MeasurementDraft(
    val points: List<MeasurePoint>,
    val completed: Boolean,
    val importedZ: Boolean,
    val names: List<String?>,
    val placement: TablePlacement?,
)

/** Points stay in drawing coordinates while the camera moves independently. */
@Composable
internal fun MeasurementOverlay(
    view: DrawingView,
    binding: DraftBinding?,
    modelFrame: String,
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
    ramCoordinates: RamCoordinates? = null,
) {
    val cancellation = remember { GestureCancellation() }
    var snapOptions by rememberSnapOptions()
    var snapSettings by remember { mutableStateOf(false) }
    var movingIndex by remember { mutableIntStateOf(-1) }
    val coordinates = mode == "coordinates"
    val areaMode = mode == "area"
    val context = androidx.compose.ui.platform.LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("measurement-display", 0) }
    var precision by remember {
        mutableIntStateOf(prefs.getInt("precision", MeasurementUnits.DEFAULT_PRECISION)
            .coerceIn(0, MeasurementUnits.MAX_PRECISION))
    }
    val display = MeasurementUnits.resolve(unitCode, 0, 0)
    val language = AppLanguage.code
    val format = remember(display, precision, language) {
        MeasurementUnits.Formatter(display, precision, Locale.forLanguageTag(language), showUnits = false)
    }
    if (snapSettings) {
        SnapSettings(
            snapOptions, { snapOptions = it }, { snapSettings = false },
            measurementSettings = if (coordinates) null else {
                {
                    PrecisionSettings(precision) {
                        precision = it
                        prefs.edit().putInt("precision", it).apply()
                    }
                }
            },
        )
    }
    val journal = rememberDraftJournal(binding, if (table == null) mode else DraftMutation.TABLE_EDIT.slot)
    var travelJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    val state = remember(journal) { journal?.restore() ?: org.json.JSONObject() }
    val restored = remember(journal, table) {
        if (table == null) state else state.optJSONObject(tableDraftKey(table.handle))
    }
    val recoveredRows = remember(journal, table) {
        if (table != null && restored != null) runCatching { table.restoreRows(restored) } else null
    }
    var placement by remember(journal, table) {
        mutableStateOf(runCatching { TablePlacement.read(restored) }.getOrNull())
    }
    val reviewed = remember(binding) { mutableSetOf<Long>() }
    var review by remember(journal, table) { mutableStateOf(recoveredRows != null && table?.handle !in reviewed) }
    val memory = ramCoordinates?.takeIf { coordinates && binding == null && table == null }
    val importedHeights = memory?.importedHeights ?: remember(journal) { mutableStateMapOf<Long, Boolean>() }
    val tableKey = table?.handle ?: 0L
    val importedZ = importedHeights[tableKey] ?: (restored?.optBoolean("importedZ") == true)
    val pointState = memory?.points ?: remember(mode, scene, table, binding?.uri, modelFrame, journal?.recovery, if(mode == "coordinates") binding?.revision else null) {
        mutableStateOf(table?.let { recoveredRows?.getOrNull() ?: it.rows } ?: runCatching { DraftSession.points(restored?.optJSONArray("points")) }.getOrDefault(emptyList()))
    }
    var points by pointState
    val nameState: MutableState<List<String?>> = memory?.names ?: remember(pointState, table, journal, mode) {
        mutableStateOf<List<String?>>(if (coordinates) restored.pointNames(points.size) else emptyList())
    }
    var names by nameState
    LaunchedEffect(tableKey, points.isEmpty()) {
        if (table == null && points.isEmpty()) placement = null
    }
    var completed by remember(mode, scene, binding?.uri, modelFrame) { mutableStateOf(restored?.optBoolean("completed") ?: false) }
    // During a save the new revision arrives before the decoder publishes its new frame.
    // Keep the committed journal intact until both refer to the same drawing.
    if (table != null && review) {
        val invalid = recoveredRows?.isFailure == true
        AlertDialog(onDismissRequest = onClose,
            title = { Text(ui("Kaydedilmemiş değişiklikler var")) },
            text = { Text(if (invalid) ui("Taslak okunamadı. Mevcut kopya korundu.")
                else ui("Tablo") + " #" + table.handle.toString(16).uppercase()) },
            confirmButton = {
                if (invalid) TextButton(onClick = onClose) { Text(ui("Geri")) }
                else DraftChoiceActions(resume = { reviewed.add(table.handle); review = false }, discard = {
                    names = emptyList()
                    points = table.rows
                    placement = null
                    importedHeights[tableKey] = false
                    reviewed.add(table.handle)
                    review = false
                })
            })
        return
    }
    if (!saving) key(tableKey) {
        PersistOverlayDraft(journal, MeasurementDraft(points, completed, coordinates && importedZ, names, placement)) { draft ->
            if (table != null) {
                table.storeRows(state, draft.points, draft.importedZ, draft.placement, draft.names)
                reviewed.add(table.handle)
                state
            } else org.json.JSONObject().putPointNames(draft.names).put("points", DraftSession.points(draft.points))
                .put("completed", draft.completed).put("placement", draft.placement?.encode()).apply {
                    if (draft.importedZ && draft.points.any { it.z != null }) put("importedZ", true)
                }
        }
    }
    var measurementSession by remember(mode, scene) { mutableIntStateOf(0) }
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
    var preview by remember(mode, scene, lens, binding, snapOptions, measurementSession) { mutableStateOf<List<MeasurePoint>?>(null) }
    fun pick(position: Offset, anchor: MeasurePoint? = points.measurementAnchor(areaMode, movingIndex, completed)): MeasurePoint {
        val t = view.transform
        val raw = t.model(position.x, position.y)
        val radius = t.modelLength(snapRadius.toDouble())
        val hit =
            view.snapIndex?.pick(
                raw,
                radius,
                snapped,
                snapOptions,
                anchor,
            )
        snapped = hit
        val point = hit?.point ?: raw
        magnify(point)
        // A second lookup could borrow elevation from an unrelated coincident object.
        return if (coordinates && hit != null) hit.coordinatePoint() else point
    }
    val handleDensity = LocalDensity.current
    var placing by remember(mode, scene, tableKey, binding) { mutableStateOf(false) }
    val preferZ = remember(context) { coordinatePrefs(context).getBoolean("showZ", false) }
    val showZ = coordinates && (table?.hasZ == true || preferZ || (importedZ && points.any { it.z != null }))
    val heightLabels = remember(points, showZ, names) {
        if (showZ || names.isNotEmpty()) points.mapIndexed { i, point ->
            if (showZ || names.getOrNull(i) != null) "Z " + (point.z?.let(::xyValue) ?: "—") else null
        } else emptyList()
    }
    val visible = preview ?: points
    val valid = points.size >= if (areaMode) 3 else 2
    // Camera motion only moves the labels. Recalculate values when the model points change.
    val labels = remember(visible, scale, format, mode) {
        when {
            coordinates -> "" to ""
            areaMode -> {
                val perimeter = if (visible.size < 2) "—" else format.length(Measurement.perimeter(visible, scale))
                val area = if (visible.size < 3) "—" else format.area(Measurement.area(visible, scale))
                perimeter to area
            }
            visible.size < 2 -> "—" to "—"
            else -> {
                val planar = format.distance(Measurement.distance(visible, scale))
                planar to format.angle(Measurement.angle(visible))
            }
        }
    }
    Box(Modifier.fillMaxSize().drawingKeyboard {
        if (placing || saving || points.isEmpty()) false else {
            points = points.dropLast(1)
            names = names.take(points.size)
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
                snapOptions, placing, saving, binding, table,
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
                            PointerType.Touch -> Measurement.FINGER_RADIUS_DP.dp
                            else -> 24.dp
                        }.toPx()
                    }
                    snapped = null
                    val original = points
                    val wasCompleted = completed
                    val transform = view.transform
                    var multi = false
                    var moved = false
                    val index =
                        if (placing) -1
                        else if (coordinates) coordinateHandle(
                            points, transform, down.position.x, down.position.y, handleDensity.density,
                            down.type == PointerType.Mouse, down.type == PointerType.Touch
                        )
                        else Measurement.handle(points, transform, down.position.x, down.position.y, handleRadius)
                    val moveThreshold = if (index >= 0 && !coordinates)
                        minOf(viewConfiguration.touchSlop, with(handleDensity) { 3.dp.toPx() })
                    else viewConfiguration.touchSlop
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
                    // A feature can start a one-gesture distance. Projected hits on
                    // arbitrary line interiors must leave ordinary panning available.
                    val startHit = if (!coordinates && !areaMode && index < 0 && !second) {
                        view.snapIndex?.pick(transform.model(down.position.x, down.position.y),
                            transform.modelLength(snapRadius.toDouble()), null, snapOptions, null)
                            ?.takeIf { it.kind in 0..4 || it.kind == 6 || it.kind == 7 || it.kind == 11 }
                    } else null
                    if (startHit != null) {
                        snapped = startHit
                        magnify(startHit.point)
                    }
                    preview = when {
                        second -> original + pick(down.position)
                        startHit != null -> listOf(startHit.point)
                        else -> null
                    }
                    var aiming = false
                    // Activate on contact, before crossing the drag threshold.
                    if (index >= 0) magnify(original[index])
                    else if (coordinatePick && original.size < 255) pick(down.position)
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
                                movingIndex = -1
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
                                !moved && travel.getDistance() > moveThreshold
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
                            if (second || (startHit != null && moved)) {
                                val start = startHit?.point ?: original.first()
                                val tip = pick(change.position, start)
                                val line = if (tip == start) listOf(start) else listOf(start, tip)
                                if (change.pressed) preview = line
                                else {
                                    points = line
                                    completed = false
                                    preview = null
                                }
                            } else if (moved) {
                                if (index >= 0) {
                                    val p = pick(change.position + grabOffset)
                                    val adjusted = original.mapIndexed { i, old -> if (i == index) p else old }
                                    // Do not serialize intermediate finger positions to the draft journal.
                                    if (change.pressed) preview = adjusted else points = adjusted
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
                                index < 0 && !change.pressed &&
                                    change.previousPressed &&
                                    (coordinatePick || change.uptimeMillis - down.uptimeMillis <
                                        viewConfiguration.longPressTimeoutMillis)
                            ) {
                                // A handle tap must neither clear a distance nor add an area vertex.
                                movingIndex = -1
                                if (placing) Unit else if (coordinates) {
                                    if (points.size < 255) points = points + pick(change.position)
                                } else if (startHit != null && original.isEmpty()) {
                                    points = listOf(startHit.point)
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
            if (visible.isEmpty()) return@Canvas
            val drawingTransform = view.transform
            val screens = visible.map { drawingTransform.screen(it) }
            if (!coordinates && screens.size > 1) {
                val p = Path()
                p.moveTo(screens[0].x.toFloat(), screens[0].y.toFloat())
                for (i in 1 until screens.size) p.lineTo(screens[i].x.toFloat(), screens[i].y.toFloat())
                if (areaMode && screens.size > 2) {
                    p.close()
                    drawPath(p, accent.copy(alpha = .14f))
                }
                drawPath(p, accent, style = Stroke(2.dp.toPx()))
            }
            if (!coordinates && !areaMode && screens.size == 2) {
                val a = screens[0]
                val b = screens[1]
                drawLineLength(a, b, labels.first, labelPaint, labelBackground, accent)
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
                val label = labels.second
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
                    heightLabels.getOrNull(index)?.let { label ->
                        val name = names.getOrNull(index)
                        if (name != null) {
                            val title = name.ifEmpty { "#${index + 1}" }
                            val canvas = drawContext.canvas.nativeCanvas
                            val pad = 5.dp.toPx()
                            val step = labelPaint.descent() - labelPaint.ascent() + 2.dp.toPx()
                            val halfWidth = (maxOf(labelPaint.measureText(title), labelPaint.measureText(label)) / 2 + pad)
                                .coerceAtMost(size.width / 2)
                            val x = at.x.coerceIn(halfWidth, size.width - halfWidth)
                            val top = at.y + 12.dp.toPx()
                            val bottom = top + 2 * step + pad
                            if (bottom >= 0f && top < size.height && at.x in 0f..size.width) {
                                labelPaint.color = 0xe6202833.toInt()
                                canvas.drawRoundRect(x - halfWidth, top, x + halfWidth, bottom, pad, pad, labelPaint)
                                labelPaint.color = android.graphics.Color.WHITE
                                val baseline = top + pad / 2 - labelPaint.ascent()
                                canvas.drawText(title, x, baseline, labelPaint)
                                canvas.drawText(label, x, baseline + step, labelPaint)
                            }
                        } else {
                            val half = labelPaint.measureText(label) / 2
                            val side = if (badge.x + 18.dp.toPx() + half * 2 < size.width) 1 else -1
                            val x = badge.x + side * (18.dp.toPx() + half)
                            val y = badge.y - (labelPaint.ascent() + labelPaint.descent()) / 2
                            val canvas = drawContext.canvas.nativeCanvas
                            labelPaint.style = android.graphics.Paint.Style.STROKE
                            labelPaint.strokeWidth = 4.dp.toPx()
                            labelPaint.color = labelBackground.toArgb()
                            canvas.drawText(label, x, y, labelPaint)
                            labelPaint.style = android.graphics.Paint.Style.FILL
                            labelPaint.color = coordinateInk(index).toArgb()
                            canvas.drawText(label, x, y, labelPaint)
                        }
                    }
                }
                if (!coordinates && index == movingIndex) {
                    val radius = Measurement.FINGER_RADIUS_DP.dp.toPx()
                    drawCircle(accent.copy(alpha = .16f), radius, at)
                    drawCircle(Color.White.copy(alpha = .82f), radius, at, style = Stroke(3.dp.toPx()))
                    drawCircle(accent, radius, at, style = Stroke(1.5.dp.toPx()))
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
                val p = view.transform.screen(hit.point)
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
                snapCross(at)
            }
        }
        if (coordinates) key(table?.handle) { CoordinatePanel(binding, modelFrame, points, view, placing, saving, showZ,
            placement, { placement = it }, { center(it.center, it) }, table, catalog, { selected ->
                selectTable(selected)
                if (selected != null) center(selected.center, selected)
            }, { center(it) }, { points = emptyList(); names = emptyList(); placement = null; importedHeights[tableKey] = false },
            { removed ->
                points = points.filterIndexed { i, _ -> i != removed }
                names = names.filterIndexed { i, _ -> i != removed }
                snapped = null
            },
            { active ->
                travelJob?.cancel()
                placing = active
            }, { from, to ->
                if (names.isNotEmpty()) names = List(points.size) { names.getOrNull(it) }.moveCoordinate(from, to)
                points = points.moveCoordinate(from, to)
            },
            { snapSettings = true }, onClose, saveTable) { incoming ->
                if (!saving && points.size + incoming.size <= 255) {
                    if (incoming.any { it.point.z != null }) importedHeights[tableKey] = true
                    names = List(points.size) { names.getOrNull(it) } + incoming.map { it.sourceNo.orEmpty() }
                    points = points + incoming.map { it.point }
                    snapped = null
                }
            }
        }
        else ReferenceMeasurePanel(
            Modifier.align(Alignment.BottomCenter),
            areaMode,
            completed,
            valid,
            labels.first,
            labels.second,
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
            canAnnotate = binding != null && !saving,
        )
    }
}


internal fun DrawScope.drawLineLength(
    a: MeasurePoint, b: MeasurePoint, label: String, labelPaint: android.graphics.Paint,
    labelBackground: Color, accent: Color,
) {
    var angle = Math.toDegrees(kotlin.math.atan2(b.y - a.y, b.x - a.x)).toFloat()
    if (angle > 90f) angle -= 180f else if (angle < -90f) angle += 180f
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
