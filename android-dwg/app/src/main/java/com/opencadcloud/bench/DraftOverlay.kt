package com.opencadcloud.bench

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.*

/** Camera gestures and short taps are disjoint; a draft stays visible until save presentation. */
@Composable
internal fun DraftOverlay(
    view: DrawingView,
    binding: DraftBinding?,
    modelScale: Double,
    saving: Boolean,
    onClose: () -> Unit,
    onSave: (DraftCommand, (String?) -> Unit) -> Unit,
    onList: ((Result<List<DraftEntry>>) -> Unit) -> Unit,
    onUploadCloud: () -> Unit,
    onFileInfo: ((Result<List<Pair<String, String>>>) -> Unit) -> Unit,
    onPendingSave: ((((String?) -> Unit) -> Unit)?) -> Unit,
    initialTool: DraftTool? = null,
) {
    var infoOpen by remember { mutableStateOf(false) }
    var info by remember { mutableStateOf<Result<List<Pair<String, String>>>?>(null) }
    if (infoOpen)
        AlertDialog(
            onDismissRequest = { infoOpen = false },
            title = { Text(ui("Dosya bilgileri")) },
            text = {
                Column(
                    Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    if (info == null) CircularProgressIndicator()
                    info?.fold(
                        onSuccess = { rows ->
                            rows.forEach { (label, value) ->
                                Column {
                                    Text(
                                        ui(label),
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    androidx.compose.foundation.text.selection.SelectionContainer {
                                        Text(value, style = MaterialTheme.typography.bodyMedium)
                                    }
                                }
                            }
                        },
                        onFailure = {
                            Text(
                                it.message ?: ui("Dosya bilgileri alınamadı."),
                                color = MaterialTheme.colorScheme.error,
                            )
                        },
                    )
                }
            },
            confirmButton = { TextButton(onClick = { infoOpen = false }) { Text(ui("Kapat")) } },
        )
    val snapOptions by rememberSnapOptions()
    val layout = LocalAppLayout.current
    val journal = rememberDraftJournal(binding, "edit")
    val restored = remember(journal) {
        DraftSession.command(journal?.restore()?.optJSONObject("command"))?.takeIf {
            it.points.isNotEmpty() || it.text.isNotEmpty() || it.handle > 0
        }
    }
    var tool by remember(binding?.uri, binding?.frame) { mutableStateOf(restored?.tool ?: initialTool) }
    var points by remember(binding?.uri, binding?.frame) { mutableStateOf(restored?.points ?: emptyList<MeasurePoint>()) }
    var text by remember(binding?.uri, binding?.frame) { mutableStateOf(restored?.text ?: "") }
    var color by remember(binding?.uri, binding?.frame) { mutableIntStateOf(restored?.color ?: 7) }
    var entries by remember { mutableStateOf(emptyList<DraftEntry>()) }
    var selecting by remember { mutableStateOf(false) }
    var listOpen by remember { mutableStateOf(false) }
    var editing by remember(binding?.uri, binding?.frame) {
        mutableStateOf(restored?.takeIf { it.handle > 0 }?.let { DraftEntry(it.handle, it) })
    }
    SideEffect {
        val snapshot = tool?.let {
            DraftCommand(it, points, editing?.command?.closed ?: false, text, color,
                editing?.command?.textHeight, editing?.handle ?: 0)
        }
        journal?.write(org.json.JSONObject().put("command", snapshot?.let(DraftSession::command)))
    }
    LaunchedEffect(tool, initialTool) {
        if (initialTool != null && tool == null && !selecting) onClose()
    }
    var deleting by remember { mutableStateOf(false) }
    var selectedPoint by remember { mutableIntStateOf(-1) }
    var hit by remember { mutableStateOf<SnapHit?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    fun leaveTool() {
        if (saving) return
        tool = null
        points = emptyList()
        hit = null
        editing = null
    }
    androidx.activity.compose.BackHandler(enabled = initialTool != null && tool != null) { leaveTool() }
    var revision by remember { mutableIntStateOf(0) }
    val density = LocalDensity.current
    var viewport by remember { mutableStateOf(IntSize(1, 1)) }
    var panelHeight by remember { mutableIntStateOf(0) }
    val lensSize =
        minOf(with(density) { 148.dp.toPx() }, viewport.width.toFloat()).coerceAtLeast(1f)
    val lens = remember(view, lensSize) { DetailLens(view, lensSize.toInt()) }
    var lensFrame by remember { mutableStateOf<DetailLens.Frame?>(null) }
    var activePoint by remember { mutableStateOf<Offset?>(null) }
    DisposableEffect(lens) { onDispose { lens.hide() } }
    val radius = with(LocalDensity.current) { 16.dp.toPx() }
    val currentSaving by rememberUpdatedState(saving)
    DisposableEffect(view) {
        view.onCameraChanged = { revision++ }
        onDispose { view.onCameraChanged = null }
    }
    val transform = remember(revision) { view.transform }
    val textPixels = with(density) { 16.sp.toPx() }
    val visibleHeight = abs(transform.model(0f, 0f).x - transform.model(textPixels, 0f).x)
    val command =
        tool?.let {
            DraftCommand(
                it,
                points,
                editing?.command?.closed ?: false,
                text,
                color,
                editing?.command?.textHeight
                    ?: if (it == DraftTool.LINEAR || it == DraftTool.ALIGNED) visibleHeight
                    else null,
                editing?.handle ?: 0,
            )
        }
    SideEffect {
        onPendingSave(
            if (points.isEmpty()) null
            else
                { done ->
                    val snapshot = command
                    if (points.isEmpty()) done(null)
                    else if (snapshot?.valid() != true)
                        done(ui("Çizimi tamamlayın veya değişikliklerden vazgeçin."))
                    else
                        onSave(snapshot) { problem ->
                            if (problem == null) {
                                points = emptyList()
                                text = ""
                                editing = null
                                tool = null
                            }
                            done(problem)
                        }
                }
        )
    }
    val ink = markupColor(color)
    val paint = remember {
        android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = android.graphics.Paint.Align.CENTER
        }
    }
    val labelArea =
        if (command?.dimension == true && points.size == 2) {
            val ends = command.dimensionEnds()
            val a = transform.screen(ends.first)
            val b = transform.screen(ends.second)
            val mid = Offset(((a.x + b.x) / 2).toFloat(), ((a.y + b.y) / 2).toFloat())
            var angle = atan2(b.y - a.y, b.x - a.x)
            if (angle > PI / 2) angle -= PI else if (angle < -PI / 2) angle += PI
            paint.textSize = textPixels
            val value =
                hypot(ends.second.x - ends.first.x, ends.second.y - ends.first.y) * modelScale
            val half =
                paint.measureText(String.format(java.util.Locale.US, "%.2f", value)) / 2 +
                    textPixels * .3f
            val corners =
                listOf(
                        Offset(-half, -textPixels * 2.3f),
                        Offset(half, -textPixels * 2.3f),
                        Offset(-half, -textPixels * .5f),
                        Offset(half, -textPixels * .5f),
                    )
                    .map {
                        Offset(
                            mid.x + (it.x * cos(angle) - it.y * sin(angle)).toFloat(),
                            mid.y + (it.x * sin(angle) + it.y * cos(angle)).toFloat(),
                        )
                    }
            androidx.compose.ui.geometry.Rect(
                corners.minOf { it.x },
                corners.minOf { it.y },
                corners.maxOf { it.x },
                corners.maxOf { it.y },
            )
        } else null
    fun select(entry: DraftEntry, focus: Boolean = false) {
        editing = entry
        tool = entry.command.tool
        points = entry.command.points
        color = entry.command.color
        text = ""
        selectedPoint = -1
        hit = null
        error = null
        selecting = false
        listOpen = false
        if (focus) {
            val pts =
                entry.command.points +
                    (if (entry.command.dimension)
                        entry.command.dimensionEnds().let { listOf(it.first, it.second) }
                    else emptyList())
            val left = pts.minOf { it.x }
            val right = pts.maxOf { it.x }
            val bottom = pts.minOf { it.y }
            val top = pts.maxOf { it.y }
            val width = (right - left).coerceAtLeast(1e-8)
            val height = (top - bottom).coerceAtLeast(width * .2)
            val usable = (viewport.height - panelHeight).coerceAtLeast(1)
            view.markupCamera(
                MeasurePoint((left + right) / 2, (top + bottom) / 2),
                viewport.width * .5f,
                usable * .45f,
                min(viewport.width * .7 / width, usable * .6 / height).toFloat(),
            )
            view.releaseMarkupCamera()
        }
    }
    fun loadEntries() {
        error = null
        onList { result ->
            result
                .onSuccess {
                    entries = it
                    selecting = true
                    tool = null
                    editing = null
                    hit = null
                    points = emptyList()
                    listOpen = false
                }
                .onFailure { error = it.message ?: ui("Öğeler okunamadı.") }
        }
    }
    fun selectedAt(position: Offset): DraftEntry? {
        val t = view.transform
        fun distance(a: MeasurePoint, b: MeasurePoint): Double {
            val x = t.screen(a)
            val y = t.screen(b)
            val dx = y.x - x.x
            val dy = y.y - x.y
            val k =
                (((position.x - x.x) * dx + (position.y - x.y) * dy) /
                        (dx * dx + dy * dy).coerceAtLeast(1e-20))
                    .coerceIn(0.0, 1.0)
            return hypot(position.x - x.x - k * dx, position.y - x.y - k * dy)
        }
        return entries
            .map { entry ->
                val c = entry.command
                val lines =
                    if (c.dimension) listOf(c.dimensionEnds())
                    else
                        c.points.zipWithNext() +
                            if (c.closed) listOf(c.points.last() to c.points.first())
                            else emptyList()
                entry to lines.minOf { distance(it.first, it.second) }
            }
            .filter { it.second <= radius * 1.5 }
            .minByOrNull { it.second }
            ?.first
    }
    val handleDensity = LocalDensity.current
    LaunchedEffect(tool) { if (tool == null) loadEntries() }
    val cancellation = remember { GestureCancellation() }
    Box(Modifier.fillMaxSize().drawingKeyboard {
        if (saving || tool == DraftTool.MTEXT || points.isEmpty()) false else {
            points = points.dropLast(1)
            hit = null
            true
        }
    }.onSizeChanged { viewport = it }) {
        if (tool != null || selecting)
            Canvas(
                Modifier.fillMaxSize().trackCancellation(cancellation).pointerInput(view, tool, lens, selecting, snapOptions) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        val originalPoints = points
                        val dimension = tool == DraftTool.LINEAR || tool == DraftTool.ALIGNED
                        val handleRadius = with(handleDensity) {
                            when (down.type) {
                                PointerType.Mouse -> 12.dp
                                PointerType.Stylus, PointerType.Eraser -> 24.dp
                                else -> if (dimension) 24.dp else Measurement.HANDLE_RADIUS_DP.dp
                            }.toPx()
                        }
                        if (dimension) hit = null
                        var moved = false
                        var multi = false
                        var placing = false
                        val dragged =
                            if (
                                tool == DraftTool.POLYLINE ||
                                    tool == DraftTool.LINE ||
                                    tool == DraftTool.LINEAR ||
                                    tool == DraftTool.ALIGNED
                            )
                                points.indices
                                    .minByOrNull { i ->
                                        val p = view.transform.screen(points[i])
                                        hypot(p.x - down.position.x, p.y - down.position.y)
                                    }
                                    ?.takeIf { i ->
                                        val p = view.transform.screen(points[i])
                                        hypot(p.x - down.position.x, p.y - down.position.y) <=
                                            handleRadius
                                    } ?: -1
                            else -1
                        val grabOffset =
                            if (dragged >= 0)
                                view.transform.screen(points[dragged]).let {
                                    Offset(it.x.toFloat(), it.y.toFloat()) - down.position
                                }
                            else Offset.Zero
                        selectedPoint = dragged
                        fun pick(position: Offset): MeasurePoint {
                            val t = view.transform
                            val raw = t.model(position.x, position.y)
                            val r = abs(t.model(position.x + radius, position.y).x - raw.x)
                            hit =
                                view.snapIndex?.pick(
                                    raw,
                                    r,
                                    hit,
                                    snapOptions,
                                    points.filterIndexed { i, _ -> i != dragged }.firstOrNull(),
                                )
                            val result = hit?.point ?: raw
                            val screen = view.transform.screen(result)
                            activePoint = Offset(screen.x.toFloat(), screen.y.toFloat())
                            lens.capture(activePoint!!) { lensFrame = it }
                            return result
                        }
                        fun overlaps(point: MeasurePoint, ignore: Int = -1) = dimension && points.indices.any { i ->
                            i != ignore && hypot(points[i].x - point.x, points[i].y - point.y) <= 1e-12
                        }
                        fun appendPoint(position: Offset) {
                            if (points.size >= (tool?.limit ?: 0)) return
                            val point = pick(position)
                            if (overlaps(point)) return
                            points = points + point
                            error = null
                        }
                        if (!currentSaving && !selecting) pick(down.position + grabOffset)
                        do {
                            val event = awaitPointerEvent()
                            if (cancellation.cancelled) {
                                points = originalPoints
                                hit = null
                                break
                            }
                            val change = event.changes.firstOrNull { it.id == down.id }
                            if (!currentSaving) {
                                if (event.changes.count { it.pressed } > 1) {
                                    if (dimension && !multi) {
                                        points = originalPoints
                                        hit = null
                                    }
                                    multi = true
                                    activePoint = null
                                    lensFrame = null
                                    lens.hide()
                                    val center = event.calculateCentroid(useCurrent = false)
                                    val pan = event.calculatePan()
                                    if (center.x.isFinite() && center.y.isFinite())
                                        view.transformGesture(
                                            pan.x,
                                            pan.y,
                                            event.calculateZoom(),
                                            center.x,
                                            center.y,
                                            true,
                                        )
                                } else if (change != null) {
                                    val travel = change.position - down.position
                                    if (
                                        !moved &&
                                            !multi &&
                                            change.uptimeMillis - down.uptimeMillis >=
                                                viewConfiguration.longPressTimeoutMillis
                                    )
                                        placing = true
                                    val first =
                                        !moved &&
                                            !placing &&
                                            travel.getDistance() > viewConfiguration.touchSlop
                                    if (first) moved = true
                                    if (selecting && !moved && !multi && !change.pressed) {
                                        selectedAt(change.position)?.let { select(it) }
                                    } else if (dragged >= 0 && !multi) {
                                        if (moved || placing) {
                                            val point = pick(change.position + grabOffset)
                                            if (!overlaps(point, dragged))
                                                points = points.toMutableList().also { it[dragged] = point }
                                        } else if (dimension && !change.pressed) {
                                            // A tap inside the first handle may still specify a second point.
                                            hit = null
                                            appendPoint(change.position)
                                        }
                                    } else if (!selecting && !multi && placing) {
                                        if (change.pressed) pick(change.position) else appendPoint(change.position)
                                    } else if (moved || multi) {
                                        activePoint = null
                                        lensFrame = null
                                        lens.hide()
                                        val pan =
                                            if (first && !multi) travel
                                            else change.position - change.previousPosition
                                        view.transformGesture(
                                            pan.x,
                                            pan.y,
                                            1f,
                                            change.position.x,
                                            change.position.y,
                                        )
                                    } else if (
                                        !change.pressed &&
                                            change.previousPressed &&
                                            change.uptimeMillis - down.uptimeMillis <
                                                viewConfiguration.longPressTimeoutMillis
                                    ) {
                                        if (selecting) continue
                                        appendPoint(change.position)
                                    }
                                }
                            }
                            event.changes.forEach { it.consume() }
                        } while (event.changes.any { it.pressed })
                        activePoint = null
                        lensFrame = null
                        lens.hide()
                        view.finishGesture()
                    }
                }
            ) {
                fun screen(p: MeasurePoint): Offset {
                    val s = transform.screen(p)
                    return Offset(s.x.toFloat(), s.y.toFloat())
                }
                val p = points.map(::screen)
                fun line(a: Offset, b: Offset) = drawLine(ink, a, b, 2.dp.toPx())
                if (p.size >= 2)
                    when (tool) {
                        DraftTool.CIRCLE ->
                            drawCircle(
                                ink,
                                (p[1] - p[0]).getDistance(),
                                p[0],
                                style = Stroke(2.dp.toPx()),
                            )
                        DraftTool.MTEXT -> {
                            val a = Offset(min(p[0].x, p[1].x), min(p[0].y, p[1].y))
                            drawRect(
                                ink,
                                a,
                                Size(abs(p[1].x - p[0].x), abs(p[1].y - p[0].y)),
                                style = Stroke(1.dp.toPx()),
                            )
                        }
                        DraftTool.LINEAR,
                        DraftTool.ALIGNED -> {
                            val ends = command!!.dimensionEnds()
                            val a = screen(ends.first)
                            val b = screen(ends.second)
                            drawLine(ink, p[0], a, 1.dp.toPx())
                            drawLine(ink, p[1], b, 1.dp.toPx())
                            line(a, b)
                            val delta = b - a
                            val length = delta.getDistance().coerceAtLeast(1f)
                            val u = delta / length
                            val n = Offset(-u.y, u.x)
                            val tick = (u - n) * (textPixels * .5f)
                            for (end in listOf(a, b)) drawLine(
                                ink,
                                end - tick,
                                end + tick,
                                3.dp.toPx(),
                            )
                            val value =
                                hypot(ends.second.x - ends.first.x, ends.second.y - ends.first.y) *
                                    modelScale
                            val mid = (a + b) / 2f
                            var angle = atan2((b - a).y, (b - a).x) * 180f / PI.toFloat()
                            if (angle > 90f) angle -= 180f else if (angle < -90f) angle += 180f
                            paint.color = ink.toArgb()
                            paint.textSize = textPixels
                            val canvas = drawContext.canvas.nativeCanvas
                            canvas.save()
                            canvas.rotate(angle, mid.x, mid.y)
                            canvas.drawText(
                                String.format(java.util.Locale.US, "%.2f", value),
                                mid.x,
                                mid.y - textPixels,
                                paint,
                            )
                            canvas.restore()
                        }
                        else -> {
                            p.zipWithNext().forEach { (a, b) -> line(a, b) }
                        }
                    }
                p.forEachIndexed { i, point ->
                    drawCircle(ink, (if (i == selectedPoint) 8 else 5).dp.toPx(), point)
                }
                hit?.let {
                    drawCircle(ink, 9.dp.toPx(), screen(it.point), style = Stroke(2.dp.toPx()))
                }
                if (tool == DraftTool.MTEXT && p.size == 2 && text.isNotEmpty()) {
                    val a = p[0]
                    val b = p[1]
                    val left = min(a.x, b.x)
                    val top = min(a.y, b.y)
                    val width = abs(b.x - a.x)
                    val height = abs(b.y - a.y)
                    paint.color = ink.toArgb()
                    paint.textSize = (height / 4).coerceAtLeast(1f)
                    val c = drawContext.canvas.nativeCanvas
                    c.save()
                    c.clipRect(left, top, left + width, top + height)
                    text.lines().forEachIndexed { i, l ->
                        c.drawText(l, left + width / 2, top + (i + 1) * paint.textSize, paint)
                    }
                    c.restore()
                }
            }
        PointLens(
            activePoint,
            lensFrame,
            IntSize(viewport.width, (viewport.height - panelHeight).coerceAtLeast(1)),
            lensSize,
            hit != null,
            labelArea,
        )
        Glass(
            Modifier.onSizeChanged { panelHeight = it.height }
                .align(Alignment.BottomCenter)
                .imePadding()
                .padding(horizontal = layout.edge, vertical = layout.dockBottom)
                .widthIn(max = layout.dockWidth)
                .fillMaxWidth(),
        ) {
            Column(
                if (tool == null) Modifier
                else Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState()).padding(10.dp)
            ) {
                if (tool == null) {
                    val tools = listOf(DraftTool.LINE, DraftTool.MTEXT)
                    AdaptiveDockRow(2 + tools.size) {
                        DockButton("back", ui("Geri"), modifier = Modifier.weight(1f)) { onClose() }
                        DockButton(
                            "file",
                            ui("Bilgi"),
                            modifier = Modifier.weight(1f),
                            enabled = !saving,
                        ) {
                            info = null
                            infoOpen = true
                            onFileInfo { info = it }
                        }
                        tools.forEach { entry ->
                            DockButton(
                                entry.icon,
                                entry.label,
                                modifier = Modifier.weight(1f),
                                enabled = !saving,
                            ) {
                                selecting = false
                                tool = entry
                                points = emptyList()
                                text = ""
                                error = null
                                selectedPoint = -1
                                editing = null
                            }
                        }
                    }
                } else {
                    Text(
                        if (editing != null) ui("{{p0}} · Noktaları sürükleyin", editing!!.label)
                        else if (command?.dimension == true) {
                            val label = if (tool == DraftTool.LINEAR) ui("Linear") else ui("Aligned")
                            if (points.size == 2) ui("{{p0}} · Noktaları sürükleyin", label)
                            else "$label   " + points.size + " / 2"
                        } else tool!!.hint,
                        style = MaterialTheme.typography.bodySmall,
                    )
                    if (tool == DraftTool.MTEXT && points.size == 2)
                        OutlinedTextField(
                            text,
                            { if (it.toByteArray().size <= 2048) text = it },
                            enabled = !saving,
                            label = { Text(ui("Metin")) },
                            modifier = Modifier.fillMaxWidth(),
                            maxLines = 3,
                        )
                    error?.let {
                        Text(
                            uiMessage(it),
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
                if (tool == null) error?.let { Text(uiMessage(it), color = MaterialTheme.colorScheme.error) }
                if (tool != null)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                        TextButton(
                            enabled = !saving,
                            onClick = ::leaveTool,
                        ) {
                            DockLabel("back", ui("Geri"))
                        }
                        if (tool != null) {
                            DrawingColorButton(color, !saving) { color = it }
                            if (editing != null)
                                TextButton(enabled = !saving, onClick = { deleting = true }) {
                                    DockLabel("trash", ui("Sil"))
                                }
                            TextButton(
                                enabled = !saving && points.isNotEmpty(),
                                onClick = {
                                    points = points.dropLast(1)
                                    hit = null
                                },
                            ) {
                                DockLabel("undo", ui("Geri al"))
                            }
                            TextButton(
                                enabled = !saving && command?.valid() == true,
                                onClick = {
                                    command?.let {
                                        onSave(it) { problem ->
                                            error = problem
                                            if (problem == null) {
                                                onUploadCloud()
                                                points = emptyList()
                                                text = ""
                                                hit = null
                                                editing = null
                                                tool = null
                                            }
                                        }
                                    }
                                },
                            ) {
                                DockLabel("cloud", ui("Buluta kaydet"))
                            }
                            TextButton(
                                enabled = !saving && command?.valid() == true,
                                onClick = {
                                    command?.let {
                                        onSave(it) { problem ->
                                            error = problem
                                            if (problem == null) {
                                                points = emptyList()
                                                text = ""
                                                hit = null
                                                editing = null
                                                tool = null
                                            }
                                        }
                                    }
                                },
                            ) {
                                DockLabel("save", if (saving) ui("Kayıt…") else ui("Kaydet"))
                            }
                        }
                    }
            }
        }
    }
    if (listOpen)
        AlertDialog(
            onDismissRequest = { listOpen = false },
            title = { Text(ui("Çizim öğeleri")) },
            text = {
                androidx.compose.foundation.lazy.LazyColumn(Modifier.heightIn(max = 360.dp)) {
                    if (entries.isEmpty())
                        item { Text(ui("Düzenlenebilir Line, Polyline veya Dimension bulunamadı.")) }
                    items(entries.size, key = { entries[it].handle }) { i ->
                        TextButton(
                            onClick = { select(entries[i], true) },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(entries[i].label)
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { listOpen = false }) { Text(ui("Kapat")) } },
        )
    if (deleting)
        AlertDialog(
            onDismissRequest = { if (!saving) deleting = false },
            title = { Text(ui("Öğe silinsin mi?")) },
            text = { Text(ui("Seçilen öğe açık DWG dosyasından kaldırılacak.")) },
            confirmButton = {
                TextButton(
                    enabled = !saving,
                    onClick = {
                        editing?.command?.copy(delete = true)?.let { original ->
                            onSave(original) { problem ->
                                error = problem
                                if (problem == null) {
                                    deleting = false
                                    editing = null
                                    tool = null
                                    points = emptyList()
                                    hit = null
                                }
                            }
                        }
                    },
                ) {
                    Text(ui("Sil"))
                }
            },
            dismissButton = {
                TextButton(enabled = !saving, onClick = { deleting = false }) { Text(ui("Vazgeç")) }
            },
        )
}
