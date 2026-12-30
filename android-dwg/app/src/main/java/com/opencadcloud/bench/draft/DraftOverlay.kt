package com.opencadcloud.bench

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.CircleShape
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

// A tap can append a point even when it starts inside the previous handle.
internal fun draftSnapAnchor(points: List<MeasurePoint>, dragged: Int, appending: Boolean): MeasurePoint? =
    when {
        appending || dragged < 0 -> points.lastOrNull()
        dragged == 0 -> points.getOrNull(1)
        else -> points.getOrNull(dragged - 1)
    }

internal fun draftHits(
    entries: List<DraftEntry>, t: DrawingTransform, position: Offset, radius: Float, tolerance: Float,
    hidden: Set<String> = emptySet(),
): List<DraftEntry> {
    val px = position.x.toDouble()
    val py = position.y.toDouble()
    val left = px - radius
    val right = px + radius
    val top = py - radius
    val bottom = py + radius
    fun distance(a: MeasurePoint, b: MeasurePoint): Double {
        val x = t.screenX(a.x, a.y)
        val u = t.screenX(b.x, b.y)
        if ((x < left && u < left) || (x > right && u > right)) return Double.POSITIVE_INFINITY
        val y = t.screenY(a.x, a.y)
        val v = t.screenY(b.x, b.y)
        if ((y < top && v < top) || (y > bottom && v > bottom)) return Double.POSITIVE_INFINITY
        val dx = u - x
        val dy = v - y
        val k = (((px - x) * dx + (py - y) * dy) /
            (dx * dx + dy * dy).coerceAtLeast(1e-20)).coerceIn(0.0, 1.0)
        return hypot(px - x - k * dx, py - y - k * dy)
    }

    // Walk the original vertices directly. Preserve catalog order for
    // coincident geometry and include dimension extensions and closing edges.
    val hits = ArrayList<Pair<DraftEntry, Double>>()
    var nearest = Double.POSITIVE_INFINITY
    fun consider(entry: DraftEntry) {
        if (!entry.visibleOn(hidden)) return
        val c = entry.command
        val points = c.points
        val d = if (c.dimension) {
            val (a, b) = c.dimensionEnds()
            minOf(distance(a, b), distance(points[0], a), distance(points[1], b))
        } else {
            var best = if (c.closed) distance(points.last(), points.first()) else Double.POSITIVE_INFINITY
            for (i in 1 until points.size) {
                if (best == 0.0) break
                best = minOf(best, distance(points[i - 1], points[i]))
            }
            best
        }
        if (d <= radius && d <= nearest + tolerance) {
            nearest = minOf(nearest, d)
            hits.add(entry to d)
        }
    }
    if (entries is IndexedDrafts && t.zoom > 0 && t.width > 0 && t.height > 0)
        entries.visit(t, left, right, top, bottom, ::consider)
    else entries.forEach(::consider)
    if (hits.isEmpty()) return emptyList()
    return hits.filter { it.second <= nearest + tolerance }.sortedBy { it.second }.map { it.first }
}

@Composable
internal fun UnreadableDraftDialog(close: () -> Unit) {
    AlertDialog(
        onDismissRequest = close,
        text = { Text(ui("Taslak okunamadı. Mevcut kopya korundu.")) },
        confirmButton = { TextButton(onClick = close) { Text(ui("Geri")) } },
    )
}

internal fun DraftCommand.conflictsWith(shortcut: DraftTool?) =
    shortcut != null && (tool != shortcut || handle > 0)

@Composable
internal fun DraftChoiceActions(
    resume: () -> Unit,
    discard: () -> Unit,
    next: DraftTool? = null,
) {
    Column(horizontalAlignment = Alignment.End) {
        TextButton(onClick = resume) { Text(ui("Devam et")) }
        TextButton(onClick = discard) {
            val action = ui("Değişiklikleri bırak")
            Text(if (next == null) action else "$action → ${next.displayName}",
                color = MaterialTheme.colorScheme.error)
        }
    }
}

@Composable
private fun DraftChoiceDialog(
    current: DraftTool,
    dismiss: () -> Unit,
    resume: () -> Unit,
    discard: () -> Unit,
    next: DraftTool? = null,
) {
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(ui("Kaydedilmemiş değişiklikler var")) },
        text = { Text(current.displayName) },
        confirmButton = { DraftChoiceActions(resume, discard, next) },
    )
}

internal fun DraftEntry.objectLabel(layerNames: Map<String, String>): String {
    val name = layerNames[layerId]?.takeIf { it.isNotBlank() } ?: return label
    return "$label · $name"
}

private fun draftInk(index: Int, rgb: Int?) = if (index == BY_LAYER)
    androidx.compose.ui.graphics.Color(0xff000000.toInt() or (rgb ?: 0xffffff))
else markupColor(index)

@Composable
private fun DraftObjectIdentity(entry: DraftEntry, layerNames: Map<String, String>) {
    val index = entry.command.color
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (index in markupPalette || index == BY_LAYER) {
            Box(Modifier.size(14.dp).background(draftInk(index, entry.layerRgb), CircleShape)
                .border(1.dp, MaterialTheme.colorScheme.outline, CircleShape))
        }
        Text(entry.objectLabel(layerNames) + if (index == BY_LAYER) " · ByLayer" else " · ACI $index")
    }
}

@Composable
internal fun DraftHitList(
    choices: List<DraftEntry>,
    layerNames: Map<String, String>,
    enabled: Boolean,
    choose: (Long) -> Unit,
) {
    androidx.compose.foundation.lazy.LazyColumn(Modifier.heightIn(max = 360.dp)) {
        items(choices.size, key = { choices[it].handle }) { i ->
            val entry = choices[i]
            TextButton(
                enabled = enabled,
                onClick = { choose(entry.handle) },
                modifier = Modifier.fillMaxWidth(),
            ) {
                DraftObjectIdentity(entry, layerNames)
            }
        }
    }
}

@Composable
internal fun DraftActions(
    color: Int,
    saving: Boolean,
    canUndo: Boolean,
    canSave: Boolean,
    back: () -> Unit,
    changeColor: (Int) -> Unit,
    delete: (() -> Unit)?,
    undo: () -> Unit,
    byLayer: Boolean = false,
    save: (upload: Boolean) -> Unit,
) {
    AdaptiveDockRow(if (delete == null) 5 else 6) {
        DockButton("back", ui("Geri"), enabled = !saving, action = back)
        PaletteUndo(!saving && canUndo, onUndo = undo)
        DrawingColorButton(color, !saving, dock = true, byLayer = byLayer, onColor = changeColor)
        if (delete != null) DockButton("trash", ui("Sil"), enabled = !saving, action = delete)
        DockButton("cloud", ui("Buluta kaydet"), enabled = !saving && canSave) { save(true) }
        DockButton("save", if (saving) ui("Kayıt…") else ui("Kaydet"), enabled = !saving && canSave) {
            save(false)
        }
    }
}

/** Camera gestures and short taps are disjoint; a draft stays visible until save presentation. */
@Composable
internal fun DraftOverlay(
    view: DrawingView,
    binding: DraftBinding?,
    modelScale: Double,
    saving: Boolean,
    onClose: () -> Unit,
    onSave: (DraftCommand, String?, (String?) -> Unit) -> Unit,
    onList: ((Result<List<DraftEntry>>) -> Unit) -> Unit,
    onUploadCloud: () -> Unit,
    onFileInfo: ((Result<List<Pair<String, String>>>) -> Unit) -> Unit,
    onPendingSave: ((((String?) -> Unit) -> Unit)?) -> Unit,
    layers: List<DwgLayer>,
    hiddenLayerIds: Set<String>,
    hiddenDraftDialog: @Composable (String) -> Unit,
    initialTool: DraftTool? = null,
    onUploadInterrupted: (String) -> Unit = {},
) {
    var infoOpen by remember { mutableStateOf(false) }
    var info by remember { mutableStateOf<Result<List<Pair<String, String>>>?>(null) }
    if (infoOpen) DrawingInfoDialog(info) { infoOpen = false }
    val snapOptions by rememberSnapOptions()
    val layout = LocalAppLayout.current
    val journal = rememberDraftJournal(binding, "edit")
    val recovery = remember(journal) { journal?.restore() }
    val recoveredCommand = remember(journal) { DraftSession.command(recovery?.optJSONObject("command")) }
    if (recovery?.has("command") == true && recoveredCommand == null) {
        UnreadableDraftDialog(onClose)
        return
    }
    val pending = recoveredCommand?.takeIf { it.points.isNotEmpty() || it.text.isNotEmpty() || it.handle > 0 }
    // All direct tools share the edit journal. Decide before any empty tool
    // or hidden-layer check can replace the recovered command.
    var resume by remember(journal, initialTool) { mutableStateOf<Boolean?>(null) }
    if (pending != null && pending.conflictsWith(initialTool) && resume == null) {
        SideEffect { onPendingSave(null) }
        if (!saving) DraftChoiceDialog(pending.tool, onClose, { resume = true }, { resume = false }, initialTool)
        return
    }
    val restored = pending.takeUnless { resume == false }
    var tool by remember(binding?.uri, binding?.frame) { mutableStateOf(restored?.tool ?: initialTool) }
    var points by remember(binding?.uri, binding?.frame) { mutableStateOf(restored?.points ?: emptyList<MeasurePoint>()) }
    var text by remember(binding?.uri, binding?.frame) { mutableStateOf(restored?.text ?: "") }
    var color by remember(binding?.uri, binding?.frame) { mutableIntStateOf(restored?.color ?: 7) }
    // Null means not loaded. Even an empty catalog is reusable until the binding
    // (URI, revision or frame) changes or a write succeeds.
    var catalog by remember(binding) { mutableStateOf<List<DraftEntry>?>(null) }
    val entries = catalog.orEmpty()
    val hasVisibleEntries = remember(catalog, hiddenLayerIds) { entries.any { it.visibleOn(hiddenLayerIds) } }
    var selecting by remember(binding) { mutableStateOf(false) }
    var candidates by remember(binding, entries, hiddenLayerIds, selecting) { mutableStateOf(emptyList<DraftEntry>()) }
    val existing = restored?.takeIf { it.handle > 0 }
    val source = remember(journal, existing) { existing?.let { DraftSession.editSource(recovery, it) } }
    if (existing != null && source == null) {
        SideEffect { onPendingSave(null) }
        if (!saving) UnreadableDraftDialog(onClose)
        return
    }
    var editing by remember(journal) { mutableStateOf(source) }
    // Never replace an unsaved edit with an empty journal just because its
    // layer is hidden. Let the user restore visibility before resuming it.
    val hiddenLayer = editing?.layerId?.takeIf { it in hiddenLayerIds }
    if (hiddenLayer != null) {
        SideEffect { onPendingSave(null) }
        if (!saving) hiddenDraftDialog(hiddenLayer)
        return
    }
    val closed = tool == DraftTool.POLYLINE && (editing?.command?.closed ?: (restored?.closed == true))
    val draft = remember(tool, points, editing, text, color, closed) {
        tool?.let {
            DraftCommand(it, points, closed, text, color,
                editing?.command?.textHeight, editing?.handle ?: 0,
                dimensionPoint = editing?.command?.editedDimensionPoint(points),
                sourcePoints = editing?.command?.sourcePoints.orEmpty(),
                sourceHeight = editing?.command?.sourceHeight)
        }
    }
    if (!saving) PersistOverlayDraft(journal, draft) {
        DraftSession.editState(it, editing)
    }
    LaunchedEffect(tool, initialTool) {
        if (initialTool != null && tool == null && !selecting) onClose()
    }
    val layerNames = remember(layers) { layers.associate { it.id to it.name } }
    var deleting by remember(editing) { mutableStateOf(false) }
    var selectedPoint by remember { mutableIntStateOf(-1) }
    var hit by remember { mutableStateOf<SnapHit?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var confirmLeave by remember(journal, tool) { mutableStateOf(false) }
    fun saveAndRefresh(command: DraftCommand, done: (String?) -> Unit) {
        val layerId = editing?.takeIf { it.handle == command.handle }?.layerId
        onSave(command, layerId) { problem ->
            if (problem == null) catalog = null
            done(problem)
        }
    }
    fun clearTool() {
        confirmLeave = false
        tool = null
        text = ""
        points = emptyList()
        hit = null
        editing = null
    }
    fun leaveTool() {
        if (saving) return
        val changed = if (editing != null) draft != editing?.command
            else points.isNotEmpty() || text.isNotEmpty()
        if (changed) confirmLeave = true else clearTool()
    }
    if (confirmLeave && !saving) {
        tool?.let { DraftChoiceDialog(it, { confirmLeave = false }, { confirmLeave = false }, ::clearTool) }
    }
    androidx.activity.compose.BackHandler(enabled = tool != null) { leaveTool() }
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
    val textPixels = with(density) { 16.sp.toPx() }
    // Read the camera in the draw and save paths. Only a change in validity affects the dock.
    val command = remember(draft, view, textPixels) {
        derivedStateOf {
            if (draft?.dimension == true && draft.textHeight == null && draft.points.size == 2)
                draft.forCamera(view.transform, textPixels)
            else draft
        }
    }
    val pathFrame = remember(binding, modelScale) {
        val origin = binding?.frame?.split(':')
        PathFrame(origin?.getOrNull(0)?.toDoubleOrNull() ?: 0.0,
            origin?.getOrNull(1)?.toDoubleOrNull() ?: 0.0, modelScale)
    }
    val canSave by remember(command, pathFrame) {
        derivedStateOf(structuralEqualityPolicy()) {
            command.value?.let { it.valid() && it.validEdges(pathFrame) } == true
        }
    }
    SideEffect {
        onPendingSave(
            if (points.isEmpty()) null
            else
                { done ->
                    val snapshot = command.value
                    if (points.isEmpty()) done(null)
                    else if (snapshot?.valid() != true || !snapshot.validEdges(pathFrame))
                        done(ui("Çizimi tamamlayın veya değişikliklerden vazgeçin."))
                    else
                        saveAndRefresh(snapshot) { problem ->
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
    val ink = draftInk(color, editing?.layerRgb)
    val paint = remember {
        android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = android.graphics.Paint.Align.CENTER
        }
    }
    val labelArea =
        if (activePoint != null && lensFrame != null && draft?.dimension == true && draft.points.size == 2) {
            val transform = view.transform
            val ends = command.value!!.dimensionEnds()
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
    fun select(entry: DraftEntry) {
        editing = entry
        tool = entry.command.tool
        points = entry.command.points
        color = entry.command.color
        text = ""
        selectedPoint = -1
        hit = null
        error = null
        selecting = false
        candidates = emptyList()
    }
    fun loadEntries() {
        error = null
        onList { result ->
            result
                .onSuccess {
                    catalog = it
                    selecting = true
                    tool = null
                    editing = null
                    hit = null
                    points = emptyList()
                    candidates = emptyList()
                }
                .onFailure { error = it.message ?: ui("Öğeler okunamadı.") }
        }
    }
    val handleDensity = LocalDensity.current
    // Listing itself sets saving. Request once per idle session and reuse the
    // same catalog when a tool is cancelled without changing the drawing.
    var requested by remember(tool, binding) { mutableStateOf(false) }
    LaunchedEffect(tool, binding, saving) {
        if (initialTool == null && tool == null && !requested && !saving && binding != null) {
            requested = true
            error = null
            selecting = catalog != null
            if (!selecting) loadEntries()
        }
    }
    val cancellation = remember(binding, tool, editing?.handle) { GestureCancellation() }
    // As in 1.1.0, undo on a saved polyline removes the last vertex even after
    // a drag. New paths retain their separate move and append history.
    val editingPath = editing != null && tool == DraftTool.POLYLINE
    val pointHistory = remember(binding?.uri, binding?.frame, binding?.revision, editing?.handle, tool) {
        mutableStateListOf<List<MeasurePoint>>()
    }
    val canUndo = !saving && if (editing == null || editingPath) points.isNotEmpty() else pointHistory.isNotEmpty()
    fun undoPoints(): Boolean {
        if (currentSaving || cancellation.active) return false
        points = when {
            pointHistory.isNotEmpty() && (editing != null || pointHistory.last().size == points.size) ->
                pointHistory.removeAt(pointHistory.lastIndex)
            (editing == null || editingPath) && points.isNotEmpty() -> points.dropLast(1)
            else -> return false
        }
        selectedPoint = -1
        hit = null
        error = null
        return true
    }
    Box(Modifier.fillMaxSize().drawingKeyboard {
        tool != DraftTool.MTEXT && undoPoints()
    }.onSizeChanged { viewport = it }) {
        if (tool != null || selecting)
            Canvas(
                Modifier.fillMaxSize().trackCancellation(cancellation).pointerInput(view, tool, lens, cancellation, selecting, closed, pathFrame, snapOptions, entries, hiddenLayerIds, binding?.revision, editing?.handle) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        val editHandle = editing?.handle
                        val originalPoints = points
                        val dimension = tool == DraftTool.LINEAR || tool == DraftTool.ALIGNED
                        val handleRadius = with(handleDensity) {
                            when (down.type) {
                                PointerType.Mouse -> 12.dp
                                PointerType.Touch -> 36.dp
                                else -> 24.dp
                            }.toPx()
                        }
                        val path = tool == DraftTool.POLYLINE
                        if (dimension || path) hit = null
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
                        fun pick(position: Offset, appending: Boolean = false): MeasurePoint {
                            val t = view.transform
                            val raw = t.model(position.x, position.y)
                            val r = t.modelLength(radius.toDouble())
                            hit =
                                view.snapIndex?.pick(
                                    raw,
                                    r,
                                    hit,
                                    snapOptions,
                                    draftSnapAnchor(points, dragged, appending),
                                )
                            val result = hit?.point ?: raw
                            val screen = view.transform.screen(result)
                            activePoint = Offset(screen.x.toFloat(), screen.y.toFloat())
                            lens.capture(activePoint!!) { lensFrame = it }
                            return result
                        }
                        fun overlaps(point: MeasurePoint, ignore: Int = -1): Boolean {
                            if (!path && !dimension && tool != DraftTool.LINE) return false
                            val index = if (ignore < 0) points.size else ignore
                            val last = if (ignore < 0) points.size else points.lastIndex
                            return points.indices.any { i ->
                                val gap = abs(i - index)
                                val adjacent = gap == 1 || (closed && gap == last)
                                if (i == ignore || (path && !adjacent)) return@any false
                                val source = editing?.command?.sourcePoints
                                hypot(points[i].x - point.x, points[i].y - point.y) <= 1e-12 ||
                                    (path && !pathFrame.edge(points[i], point,
                                        source?.getOrNull(i), source?.getOrNull(index)))
                            }
                        }
                        fun appendPoint(position: Offset) {
                            if (points.size >= (tool?.limit ?: 0)) return
                            val point = pick(position, appending = true)
                            if (overlaps(point)) return
                            selectedPoint = -1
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
                                    if (!multi) {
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
                                            !multi && !selecting &&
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
                                        val started = if (BuildConfig.DEBUG && entries is IndexedDrafts)
                                            System.nanoTime() else 0L
                                        val hits = draftHits(entries, view.transform, change.position,
                                            radius * 1.5f, with(handleDensity) { 2.dp.toPx() }, hiddenLayerIds)
                                        if (!BuildConfig.PRODUCTION && started != 0L) android.util.Log.d("OccCatalog",
                                            "indexedPickUs=${(System.nanoTime() - started) / 1000} entries=${entries.size}")
                                        if (hits.size == 1) select(hits.single()) else candidates = hits
                                    } else if (dragged >= 0 && !multi) {
                                        if (moved || placing) {
                                            val point = pick(change.position + grabOffset)
                                            if (!overlaps(point, dragged))
                                                points = points.toMutableList().also { it[dragged] = point }
                                        } else if (!change.pressed && (dimension || tool == DraftTool.LINE ||
                                                (path && editHandle == null))) {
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
                        if (!editingPath && (editHandle != null || points.size == originalPoints.size) &&
                            editing?.handle == editHandle && !multi &&
                            !currentSaving && !cancellation.cancelled && points != originalPoints
                        ) {
                            if (pointHistory.size == 64) pointHistory.removeAt(0)
                            pointHistory.add(originalPoints)
                        }
                        activePoint = null
                        lensFrame = null
                        lens.hide()
                        view.finishGesture()
                    }
                }
            ) {
                if (draft?.points.isNullOrEmpty() && hit == null) return@Canvas
                val transform = view.transform
                val preview = command.value
                fun screen(p: MeasurePoint): Offset {
                    val s = transform.screen(p)
                    return Offset(s.x.toFloat(), s.y.toFloat())
                }
                val p = preview?.points.orEmpty().map(::screen)
                fun line(a: Offset, b: Offset) = drawLine(ink, a, b, 2.dp.toPx())
                if (p.size >= 2)
                    when (preview?.tool) {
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
                            val ends = preview.dimensionEnds()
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
                            // The rendered DWG already shows the saved value. Only draw
                            // a second label for a changed draft, on the opposite side.
                            val original = editing?.command?.takeIf { it.handle == preview.handle }
                            if (original == null || original.points != preview.points || original.color != preview.color) {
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
                                    if (preview.handle == 0L) mid.y - textPixels else mid.y + 1.5f * textPixels,
                                    paint,
                                )
                                canvas.restore()
                            }
                        }
                        else -> {
                            p.zipWithNext().forEach { (a, b) -> line(a, b) }
                            if (preview?.closed == true && p.size >= 3) line(p.last(), p.first())
                        }
                    }
                p.forEachIndexed { i, point ->
                    drawCircle(ink, (if (i == selectedPoint) 8 else 5).dp.toPx(), point)
                }
                hit?.let {
                    val at = screen(it.point)
                    drawCircle(ink, 9.dp.toPx(), at, style = Stroke(2.dp.toPx()))
                    snapCross(at)
                }
                if (preview?.tool == DraftTool.MTEXT && p.size == 2 && preview.text.isNotEmpty()) {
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
                    preview.text.lines().forEachIndexed { i, l ->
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
                    if (selecting && !saving && error == null && !hasVisibleEntries) {
                        Text(
                            ui("Düzenlenebilir Line, Polyline veya Dimension bulunamadı."),
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    val tools = DraftTool.editTools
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
                                if (color == BY_LAYER) color = 7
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
                        if (editing != null) ui("{{p0}} · Noktaları sürükleyin", editing!!.objectLabel(layerNames))
                        else if (draft?.dimension == true) {
                            val label = if (tool == DraftTool.LINEAR) ui("Linear") else ui("Aligned")
                            if (points.size == 2) ui("{{p0}} · Noktaları sürükleyin", label)
                            else "$label   " + points.size + " / 2"
                        } else ui(tool!!.hint),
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
                if (tool != null) {
                    DraftActions(
                        color, saving, canUndo, canSave,
                        back = ::leaveTool,
                        changeColor = { color = it },
                        delete = if (editing == null) null else ({
                            error = null
                            deleting = true
                        }),
                        undo = { undoPoints() },
                        byLayer = editing?.command?.color == BY_LAYER,
                    ) { upload ->
                        command.value?.let { snapshot ->
                            saveAndRefresh(snapshot) { problem ->
                                error = problem
                                if (problem == null) {
                                    if (upload) onUploadCloud()
                                    clearTool()
                                } else if (upload) onUploadInterrupted(problem)
                            }
                        }
                    }
                }
            }
        }
    }
    if (selecting && candidates.isNotEmpty()) {
        val choices = candidates
        AlertDialog(
            onDismissRequest = { candidates = emptyList() },
            title = { Text(ui("Çizim öğeleri")) },
            text = {
                DraftHitList(choices, layerNames, enabled = !saving) { handle ->
                    if (!currentSaving && selecting && candidates === choices) {
                        choices.singleOrNull { it.handle == handle }?.let(::select)
                    }
                }
            },
            confirmButton = { TextButton(onClick = { candidates = emptyList() }) { Text(ui("Kapat")) } },
        )
    }
    val deleteTarget = editing
    if (deleting && deleteTarget != null)
        AlertDialog(
            onDismissRequest = { if (!saving) deleting = false },
            title = { Text(ui("Öğe silinsin mi?")) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    DraftObjectIdentity(deleteTarget, layerNames)
                    Text(ui("Seçilen öğe açık DWG dosyasından kaldırılacak."))
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !saving,
                    onClick = {
                        if (deleting && !currentSaving && editing == deleteTarget) {
                            // Return to the editor so a failed write cannot hide its message.
                            deleting = false
                            saveAndRefresh(deleteTarget.command.copy(delete = true)) { problem ->
                                error = problem
                                if (problem == null) clearTool()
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

@Composable
internal fun DrawingInfoDialog(info: Result<List<Pair<String, String>>>?, close: () -> Unit) {
        AlertDialog(
            onDismissRequest = close,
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
            confirmButton = { TextButton(onClick = close) { Text(ui("Kapat")) } },
        )
}
