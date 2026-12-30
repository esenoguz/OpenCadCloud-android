package com.opencadcloud.bench

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clipToBounds
import kotlin.math.roundToInt
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.layout.layout
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.*
import java.util.Locale

internal fun MeasurePoint.absoluteXY(frame: List<Double>) =
    MeasurePoint(frame[0] + x * frame[2], frame[1] + y * frame[2])

internal fun coordinatePrefs(context: android.content.Context) =
    context.getSharedPreferences("coordinates", android.content.Context.MODE_PRIVATE)

// A world-space zero may have a tiny negative residue after a camera transform.
// Suppress its sign only in the four-place label. Keep the source point intact.
internal fun xyValue(value: Double) = String.format(Locale.US, "%.4f", value).let {
    if (it == "-0.0000") "0.0000" else it
}

// DWG rows store text only. Use the preview's rounding before native writers
// format the cells, without quantizing the insertion point or text height.
private fun tableCell(value: Double): Double {
    require(value.isFinite())
    val label = xyValue(value)
    require(label.length <= 18)
    return label.toDouble()
}

// Reordering keeps the same immutable point objects. A drag supplies a new
// point, so it cannot inherit a coordinate from the old row or a duplicate.
internal class CoordinateSource(
    val binding: DraftBinding, val handle: Long, val height: Double,
    local: List<MeasurePoint>, world: List<MeasurePoint>,
) {
    private val coordinates = java.util.IdentityHashMap<MeasurePoint, MeasurePoint>(local.size)
    init {
        require(local.size == world.size)
        local.forEachIndexed { index, point -> coordinates[point] = world[index] }
    }
    fun world(point: MeasurePoint): MeasurePoint? = coordinates[point]
}

internal data class CoordinateTable(
    val source: DraftBinding, val origin: MeasurePoint, val height: Double,
    val rows: List<MeasurePoint>,
    val handle: Long = 0, val delete: Boolean = false, val hasZ: Boolean = false,
    private val catalogSource: CoordinateSource? = null,
    val layerHandle: String? = null,
) {
    fun visibleOn(hiddenIds: Set<String>, hiddenNames: Set<String>) =
        layerHandle?.let { it !in hiddenIds } ?: ("opencadcloud-coordinate" !in hiddenNames)

    private val exact get() = catalogSource?.takeIf { it.binding == source && it.handle == handle }
    fun world(point: MeasurePoint, frame: List<Double>) =
        point.worldPoint(frame[0], frame[1], frame[2], exact?.world(point))

    val units get() = if (hasZ) 66 else 46
    val center get() = MeasurePoint(origin.x+units*.5*height, origin.y-1.25*(rows.size+1)*height)
    fun contains(p: MeasurePoint) = p.x in origin.x..(origin.x+units*height) &&
        p.y in (origin.y-2.5*(rows.size+1)*height)..origin.y
    fun payload(current: DraftBinding): String {
        require(source == current && rows.size in 1..255)
        val frame = requireNotNull(source.frame.drawingFrame())
        val h = worldCoordinate(height, 0.0, frame[2], exact?.height)
        require(h.isFinite() && h > 0)
        return buildString {
            append("7 ${if (hasZ) 1 else 0} $h ${rows.size+1}")
            val (ox, oy) = world(origin, frame)
            require(ox.isFinite() && oy.isFinite() && xyValue(ox).length <= 18 && xyValue(oy).length <= 18)
            append(" $ox $oy")
            for (p in rows) {
                val (x, y) = world(p, frame)
                append(" ${tableCell(x)} ${tableCell(y)}")
            }
            append('\n')
            if (hasZ) append(rows.joinToString(" ") { point ->
                point.z?.let(::tableCell)?.toString() ?: "-"
            })
        }
    }
}

internal fun <T> List<T>.moveCoordinate(from: Int, to: Int): List<T> {
    if (from !in indices || to !in indices || from == to) return this
    return toMutableList().apply { add(to, removeAt(from)) }
}

// Fraction of the maximum scroll speed. Smoothstep avoids a sudden jump at the edge.
internal fun coordinateScroll(y: Float, end: Float, edge: Float): Float {
    if (end <= 0f || edge <= 0f) return 0f
    val band = minOf(edge, end / 2)
    val depth = (1f - minOf(y, end - y) / band).coerceIn(0f, 1f)
    return (if (y < end / 2) -1 else 1) * depth * depth * (3f - 2f * depth)
}

internal fun coordinateRows(points: List<MeasurePoint>, frame: List<Double>, table: CoordinateTable?,
    includeZ: Boolean,
) = points.mapIndexed { i, p ->
    val (x,y) = table?.world(p, frame) ?: p.absoluteXY(frame)
    listOf((i+1).toString(), xyValue(x), xyValue(y)) +
        if (includeZ) listOf(p.z?.let(::xyValue) ?: "—") else emptyList()
}

@Composable
internal fun BoxScope.CoordinatePanel(
    binding: DraftBinding?, modelFrame: String, points: List<MeasurePoint>, view: DrawingView,
    placing: Boolean, saving: Boolean, showZ: Boolean,
    placement: TablePlacement?, updatePlacement: (TablePlacement?) -> Unit, fit: (CoordinateTable) -> Unit,
    table: CoordinateTable?, catalog: ((List<CoordinateTable>) -> Unit) -> Unit,
    select: (CoordinateTable?) -> Unit, center: (MeasurePoint) -> Unit, clear: () -> Unit,
    remove: (Int) -> Unit, place: (Boolean) -> Unit,
    move: (Int, Int) -> Unit,
    snap: () -> Unit, close: () -> Unit, save: (CoordinateTable, (String?) -> Unit) -> Unit,
    append: (List<CoordinateImport.Row>) -> Unit,
) {
    var listing by remember { mutableStateOf<List<CoordinateTable>?>(null) }
    var confirm by remember { mutableStateOf(false) }
    val frame = remember(modelFrame) { modelFrame.drawingFrame() }
    var error by remember { mutableStateOf("") }
    val leavePlacement: () -> Unit = {
        if (!saving && placing) {
            error = ""
            place(false)
        }
    }
    // The toolbar returns to the list. System Back belongs to the viewer.
    androidx.activity.compose.BackHandler(enabled = saving) {}
    val rows = remember(points, frame, showZ, table) {
        if (frame == null) emptyList() else coordinateRows(points, frame, table, showZ)
    }
    val labels = if (showZ) listOf("#", "X", "Y", "Z") else listOf("#", "X", "Y")
    val units = if (showZ) 66 else 46
    val layout = LocalAppLayout.current
    if (confirm) AlertDialog(
        onDismissRequest = { confirm=false },
        title = { Text(ui("Tabloyu sil")) },
        text = { Text(if (table == null) ui("Listedeki noktalar temizlensin mi?")
            else ui("Bu tablo DWG’den silinsin mi?")) },
        dismissButton = { TextButton(onClick={confirm=false}) { Text(ui("İptal")) } },
        confirmButton = { TextButton(onClick={
            confirm=false
            if (table == null) clear() else {
                // The list flies to the schedule. After deletion that location
                // can lie completely outside the remaining drawing.
                val camera = view.transform
                val centered = table.contains(camera.model(camera.width / 2f, camera.height / 2f))
                save(table.copy(delete = true)) { problem ->
                    if (problem == null) {
                        if (centered) view.fit()
                        close()
                    } else error = problem
                }
            }
        }) { Text(ui("Sil"), color=MaterialTheme.colorScheme.error) } }
    )
    if (!placing) {
        val state = rememberLazyListState()
        var dragging by remember(rows.size) { mutableIntStateOf(-1) }
        var finger by remember { mutableFloatStateOf(0f) }
        var grab by remember { mutableFloatStateOf(0f) }
        var rowHeight by remember { mutableIntStateOf(0) }
        var dropping by remember(rows.size) { mutableStateOf(false) }
        val settle = remember { Animatable(0f) }
        // Local identities also distinguish two points with identical coordinates.
        var keys by remember(rows.size) { mutableStateOf(rows.indices.toList()) }
        val moveRow by rememberUpdatedState(move)
        fun floatingTop(): Float {
            val end = state.layoutInfo.viewportEndOffset
            return (finger - grab).coerceIn(0f, (end - rowHeight).coerceAtLeast(0).toFloat())
        }
        fun updateRow() {
            if (dragging < 0) return
            val info = state.layoutInfo
            val y = (finger - grab + rowHeight / 2f)
                .coerceIn(0f, (info.viewportEndOffset-1).coerceAtLeast(0).toFloat())
            val hit = info.visibleItemsInfo.firstOrNull { y >= it.offset && y < it.offset + it.size }
                ?: return
            if (hit.index != dragging) {
                // Preserve the viewport even when moving the first visible item.
                state.requestScrollToItem(state.firstVisibleItemIndex, state.firstVisibleItemScrollOffset)
                keys = keys.toMutableList().apply { add(hit.index, removeAt(dragging)) }
                moveRow(dragging, hit.index)
                dragging = hit.index
            }
        }
        val edge = with(LocalDensity.current) { 42.dp.toPx() }
        LaunchedEffect(dragging >= 0, dropping, rows.size) {
            if (dragging < 0) return@LaunchedEffect
            if (dropping) {
                settle.snapTo(0f)
                val info = state.layoutInfo
                info.visibleItemsInfo.firstOrNull { it.index == dragging }?.let { row ->
                    // Keep the card in place while revealing a clipped destination.
                    val overflow = row.offset + row.size - info.viewportEndOffset
                    val delta = when {
                        row.offset < 0 -> row.offset
                        overflow > 0 -> overflow
                        else -> 0
                    }
                    if (delta != 0) state.animateScrollBy(delta.toFloat(), tween(150))
                }
                settle.animateTo(1f, tween(160))
                dragging = -1
                dropping = false
                settle.snapTo(0f)
                return@LaunchedEffect
            }
            var last = withFrameNanos { it }
            while (dragging >= 0 && !dropping) {
                val now = withFrameNanos { it }
                val dt = ((now - last) / 1e9f).coerceIn(0f, .04f)
                last = now
                val speed = coordinateScroll(finger, state.layoutInfo.viewportEndOffset.toFloat(), edge)
                if (speed != 0f && state.scrollBy(speed * edge * 5f * dt) != 0f) updateRow()
            }
        }
        var previousCount by remember { mutableIntStateOf(rows.size) }
        LaunchedEffect(rows.size) {
            if (rows.size > previousCount) state.animateScrollToItem(rows.lastIndex)
            previousCount = rows.size
        }
        Surface(Modifier.align(Alignment.TopEnd).padding(10.dp).widthIn(max=if (showZ) 460.dp else 372.dp)
            .fillMaxHeight(.46f), shape=RoundedCornerShape(16.dp), shadowElevation=6.dp) {
            Column(Modifier.padding(horizontal=12.dp)) {
                Row(verticalAlignment=Alignment.CenterVertically) {
                    Text(if(listing!=null) ui("Tablolar")
                        else ui("Koordinat") + (table?.let { " #${it.handle.toString(16).uppercase()}" } ?: "") + " · ${rows.size}/255", Modifier.weight(1f),
                        style=MaterialTheme.typography.titleMedium)
                    if (listing == null) {
                        if (frame != null) key(binding, modelFrame, points) {
                            CoordinateImportButton(frame, points.size, !saving && dragging < 0, append)
                        }
                        CoordinateExportMenu(rows, table?.handle, !saving && dragging < 0)
                    }
                    IconButton(onClick={if(listing!=null) listing=null else close()}) { Glyph("close") }
                }
                HorizontalDivider()
                if(error.isNotBlank()) Text(uiMessage(error), color=MaterialTheme.colorScheme.error,fontSize=12.sp)
                val tables = listing
                if (tables != null) {
                    LazyColumn(Modifier.weight(1f)) {
                        if (tables.isEmpty()) item { Text(ui("Kayıtlı koordinat tablosu yok."), Modifier.padding(12.dp)) }
                        items(tables.size) { i ->
                            val entry = tables[i]
                            Row(Modifier.fillMaxWidth().clickable { listing=null;select(entry) }
                                .padding(vertical=14.dp), verticalAlignment=Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(ui("Tablo")+" #"+entry.handle.toString(16).uppercase(),
                                        color=MaterialTheme.colorScheme.primary)
                                    if (frame != null) {
                                        val first = entry.world(entry.rows.first(), frame)
                                        Text("X  ${xyValue(first.x)}    Y  ${xyValue(first.y)}",fontSize=11.sp)
                                    }
                                }
                                Text("${entry.rows.size} "+ui("nokta"))
                            }
                            HorizontalDivider()
                        }
                    }
                    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
                        TextButton(onClick={listing=null}) { Text(ui("Geri")) }
                        TextButton(onClick={listing=null;select(null)}) { Text(ui("Yeni tablo")) }
                    }
                } else {
                @Composable fun line(values: List<String>, index: Int, active: Boolean = false) {
                    val tint = MaterialTheme.colorScheme.primary
                    Row(verticalAlignment=Alignment.CenterVertically, modifier=Modifier
                        .background(if (active) tint.copy(alpha=.16f) else Color.Transparent, RoundedCornerShape(8.dp))
                        .heightIn(min=32.dp)) {
                        if (index < 0) Spacer(Modifier.width(38.dp))
                        else Box(Modifier.width(38.dp).height(48.dp).semantics {
                            customActions = buildList {
                                if (index > 0) add(CustomAccessibilityAction(ui("Yukarı taşı")) {
                                    move(index,index-1); true
                                })
                                if (index < rows.lastIndex) add(CustomAccessibilityAction(ui("Aşağı taşı")) {
                                    move(index,index+1); true
                                })
                            }
                        },contentAlignment=Alignment.Center) {
                            Canvas(Modifier.size(20.dp)) {
                                for (col in listOf(.33f,.67f)) for (row in listOf(.18f,.5f,.82f))
                                    drawCircle(tint.copy(alpha=if(active) 1f else .72f),1.6.dp.toPx(),
                                        Offset(size.width*col,size.height*row))
                            }
                        }
                        values.forEachIndexed { i, value ->
                            val cell = Modifier.weight(if(i==0) .4f else 1f)
                            if (index >= 0 && i == 0) {
                                Box(cell, contentAlignment=Alignment.CenterStart) {
                                    Box(Modifier.size(26.dp).background(coordinateInk(index), RoundedCornerShape(13.dp)),
                                        contentAlignment=Alignment.Center) { Text(value,fontSize=11.sp,color=Color.White) }
                                }
                            } else Box(if (index >= 0) cell.heightIn(min=46.dp).clickable(enabled=dragging<0 && !saving) {
                                center(points[index])
                            } else cell,contentAlignment=Alignment.CenterStart) {
                                Text(value, fontSize=12.sp, color=if(index<0) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
                            }
                        }
                        if(index<0) Spacer(Modifier.width(40.dp))
                        else IconButton(enabled=dragging < 0, onClick={remove(index)}, modifier=Modifier.size(40.dp)) { Glyph("close") }
                    }
                }
                line(labels,-1)
                Box(Modifier.fillMaxWidth().weight(1f).clipToBounds()) {
                    LazyColumn(Modifier.fillMaxSize(),state=state) {
                    if (rows.isEmpty()) item {
                        Text(if(frame==null) ui("Çizim koordinatları alınamadı.")
                            else ui("Çizimde noktaları seçin."),
                            Modifier.padding(vertical=8.dp),fontSize=13.sp)
                    }
                        items(rows.size, key = { keys[it] }) { i ->
                            val lifted = dragging == i
                            Box(Modifier.animateItem(
                                fadeInSpec = null, fadeOutSpec = null,
                                placementSpec = if (lifted) null else spring(dampingRatio = 1f, stiffness = 330f)
                            ).alpha(if (lifted) 0f else 1f)) {
                                line(rows[i], i)
                            }
                        }
                    }
                    if (dragging in rows.indices) {
                        Surface(
                            modifier = Modifier.fillMaxWidth().offset {
                                val y = floatingTop()
                                val target = state.layoutInfo.visibleItemsInfo
                                    .firstOrNull { it.index == dragging }?.offset?.toFloat() ?: y
                                IntOffset(0, (if (dropping) y + (target-y)*settle.value else y).roundToInt())
                            },
                            shape = RoundedCornerShape(8.dp),
                            shadowElevation = 5.dp,
                            color = MaterialTheme.colorScheme.surface,
                        ) {
                            line(rows[dragging], dragging, active = true)
                        }
                    }
                    // Keep the gesture on a stationary strip when a row scrolls out of view.
                    if (rows.size > 1) Box(Modifier.width(38.dp).fillMaxHeight()
                        .pointerInput(state,rows.size) {
                            detectDragGestures(
                                onDragStart = { at ->
                                    dropping = false
                                    finger = at.y
                                    val row = state.layoutInfo.visibleItemsInfo.firstOrNull {
                                        finger >= it.offset && finger < it.offset + it.size
                                    }
                                    dragging = row?.index ?: -1
                                    if (row != null) {
                                        grab = at.y - row.offset
                                        rowHeight = row.size
                                    }
                                },
                                onDragCancel = { dragging = -1 },
                                onDragEnd = { dropping = dragging >= 0 },
                            ) { change, _ ->
                                change.consume()
                                finger = change.position.y
                                updateRow()
                            }
                        })
                }
                Row(Modifier.fillMaxWidth().padding(vertical=5.dp), horizontalArrangement=Arrangement.SpaceBetween) {
                    val ready = !saving && dragging < 0
                    @Composable fun action(text:String, enabled:Boolean, danger:Boolean=false, run:()->Unit) {
                        TextButton(onClick=run, enabled=ready && enabled,
                            contentPadding=PaddingValues(horizontal=4.dp), modifier=Modifier.weight(1f)) {
                            Text(text,fontSize=12.sp,color=if(danger && ready && enabled) MaterialTheme.colorScheme.error else LocalContentColor.current)
                        }
                    }
                    action(ui("Tablolar"), binding != null) { catalog { listing = it } }
                    action(ui("Snap"),true) { snap() }
                    action(ui("Tabloyu sil"),table!=null || rows.isNotEmpty(),true) { confirm=true }
                    Button(enabled=binding != null && rows.isNotEmpty() && ready && !confirm,contentPadding=PaddingValues(horizontal=8.dp),
                        modifier=Modifier.weight(1f),onClick={ place(true) }) { Text(ui("Kaydet"),fontSize=12.sp) }
                }
                }
            }
        }
        return
    }
    if(binding==null || rows.isEmpty()) return
    if (table != null && table.handle > 0) {
        DisposableEffect(view, table.handle) {
            view.setMarkup(emptyList(), 0f, table.handle.toString(16))
            onDispose { view.setMarkup(emptyList(), 0f) }
        }
    }
    val t = view.transform
    val density = LocalDensity.current.density
    var origin by remember(binding) { mutableStateOf(placement?.origin ?: table?.origin ?: t.model(t.width*.15f,t.height*.22f)) }
    var height by remember(binding) {
        val pixels = minOf(14f*density, t.width*.7f/units, t.height*.55f/((rows.size+1)*2.5f))
        mutableDoubleStateOf(placement?.height ?: table?.height ?: t.modelLength(pixels.toDouble()))
    }
    fun update() = updatePlacement(TablePlacement.changed(table, origin, height))
    fun preview() = table?.copy(origin = origin, height = height, rows = points, hasZ = showZ)
        ?: CoordinateTable(binding, origin, height, points, hasZ = showZ)
    val px = (height * t.zoom * minOf(t.width,t.height)/2).toFloat()
    val ink = Color(0xff008be8)
    val paint = remember { android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        color = android.graphics.Color.WHITE
    } }
    val lines = remember(rows) { listOf(labels)+rows }
    // Clip in table axes before rotating. Keep the preview layer bounded by
    // the viewport diagonal even when the full schedule is many screens tall.
    val center = t.model(t.width / 2f, t.height / 2f)
    val extent = t.rotatedSize(t.width.toDouble(), t.height.toDouble())
    val halfWidth = t.modelLength(extent.x / 2)
    val halfHeight = t.modelLength(extent.y / 2)
    val right = origin.x + units * height
    val bottom = origin.y - lines.size * 2.5 * height
    val leftClip = maxOf(origin.x, center.x - halfWidth)
    val topClip = minOf(origin.y, center.y + halfHeight)
    val rightClip = minOf(right, center.x + halfWidth)
    val bottomClip = maxOf(bottom, center.y - halfHeight)
    val visible = rightClip > leftClip && topClip > bottomClip &&
        !t.outside(origin.x, bottom, right, origin.y, 0.0, t.width.toDouble(), 0.0, t.height.toDouble())
    val ready = t.width > 1 && t.height > 1
    LaunchedEffect(binding, ready) {
        val clippedZ = showZ && (leftClip > origin.x || rightClip < right)
        if (ready && (!visible || clippedZ) && !saving) fit(preview())
    }
    if (visible) {
        val previewLabel = ui("Tablo") + " · " + labels.joinToString(", ")
        val anchor = t.screen(MeasurePoint(leftClip, topClip))
        Canvas(Modifier.layout { measurable, constraints ->
            val w = t.pixels(rightClip - leftClip).roundToInt().coerceAtLeast(1)
            val h = t.pixels(topClip - bottomClip).roundToInt().coerceAtLeast(1)
            val child = measurable.measure(Constraints.fixed(w, h))
            layout(constraints.maxWidth, constraints.maxHeight) {
                child.placeWithLayer(0, 0) {
                    transformOrigin = TransformOrigin(0f, 0f)
                    rotationZ = -Math.toDegrees(t.rotation).toFloat()
                    translationX = anchor.x.toFloat()
                    translationY = anchor.y.toFloat()
                    clip = true
                }
            }
        }.semantics { contentDescription = previewLabel }
            .pointerInput(view, binding, saving) {
                var before = origin
                detectDragGestures(
                    onDragStart = { before = origin },
                    onDragEnd = { if (!saving && origin != before) update() },
                    onDragCancel = { origin = before },
                ) { change, delta ->
                    change.consume()
                    if (!saving) {
                        val camera = view.transform
                        // Compose has already inverted the layer rotation.
                        origin = MeasurePoint(
                            origin.x + camera.modelLength(delta.x.toDouble()),
                            origin.y - camera.modelLength(delta.y.toDouble()),
                        )
                    }
                }
            }) {
            drawRect(Color(0xff223445))
            val cols = if (showZ) listOf(0,6,26,46,66) else listOf(0,6,26,46)
            val dx = t.pixels(origin.x - leftClip).toFloat()
            val dy = t.pixels(topClip - origin.y).toFloat()
            for(col in cols) drawLine(ink,Offset(dx+col*px,0f),Offset(dx+col*px,size.height),density)
            paint.textSize = px
            for(i in 0..lines.size) {
                val y = dy + i*2.5f*px
                if(y < -2.5f*px || y>size.height) continue
                drawLine(ink,Offset(0f,y),Offset(size.width,y),density)
                if(i<lines.size) lines[i].forEachIndexed { j,value ->
                    paint.color = if (i>0 && j==0) coordinateInk(i-1).toArgb() else android.graphics.Color.WHITE
                    drawContext.canvas.nativeCanvas.drawText(value,dx+(cols[j]+.6f)*px,y+1.6f*px,paint)
                }
            }
        }
    }
    Surface(Modifier.align(Alignment.BottomCenter).padding(horizontal=8.dp,vertical=layout.dockBottom),
        shape=RoundedCornerShape(18.dp),shadowElevation=6.dp) {
        Column(Modifier.padding(8.dp),horizontalAlignment=Alignment.CenterHorizontally) {
            if(saving) LinearProgressIndicator()
            Text(uiMessage(error).ifEmpty { ui("Tabloyu sürükleyerek yerleştirin") },fontSize=13.sp)
            Row(verticalAlignment=Alignment.CenterVertically) {
                TextButton(enabled=!saving,onClick=leavePlacement) { Text(ui("Geri")) }
                IconButton(enabled=!saving && px>2,onClick={height/=1.2; update()}) { Text("−",fontSize=20.sp) }
                IconButton(enabled=!saving && px<80,onClick={height*=1.2; update()}) { Text("+",fontSize=20.sp) }
                if (!visible) Button(enabled = !saving && ready, onClick = { fit(preview()) }) {
                    Text(ui("Göster"))
                } else Button(enabled=!saving,onClick={
                    error=""
                    save(preview()) { problem ->
                        if(problem==null) close() else error=problem
                    }
                }) { Text(ui("DWG’ye yaz")) }
            }
        }
    }
}


// Hit-test both the numbered badge and its tip in screen units, independent of zoom.
internal fun coordinateHandle(
    points: List<MeasurePoint>, camera: DrawingTransform, x: Float, y: Float,
    density: Float, mouse: Boolean, finger: Boolean = !mouse,
): Int {
    var best = -1
    var nearest = Double.POSITIVE_INFINITY
    points.forEachIndexed { i, point ->
        val p = camera.screen(point)
        val dx = (x - p.x) / density
        val dy = (y - p.y) / density
        val tip = kotlin.math.hypot(dx, dy)
        val badge = kotlin.math.hypot(dx, dy + 20)
        if (tip <= (if (mouse) 10 else if (finger) 36 else 28) || badge <= (if (mouse) 14 else 20)) {
            val distance = minOf(tip, badge + 2)
            if (distance < nearest) {
                best = i
                nearest = distance
            }
        }
    }
    return best
}

internal fun coordinateInk(index: Int): Color {
    val hue = ((index * 11 + 14) % 24) * 15f + index / 24 * .85f
    return Color.hsv(hue, .85f, if (hue in 50f..175f) .54f else .76f)
}

internal fun coordinateCatalog(json: String, binding: DraftBinding): List<CoordinateTable> {
    val (x,y,s) = binding.frame.drawingFrame() ?: return emptyList()
    val items = org.json.JSONArray(json)
    return List(items.length()) { i ->
        val entry = items.getJSONObject(i)
        require(entry.getInt("kind") == 7)
        val world = DraftSession.points(entry.getJSONArray("points"), 256)
        val points = world.map {
            MeasurePoint((it.x-x)/s,(it.y-y)/s,it.z)
        }
        val handle = entry.getString("handle").toLong(16)
        val height = entry.getDouble("height")
        val h = height / s
        require(points.size >= 2 && handle > 0 && h.isFinite() && h>0)
        CoordinateTable(binding, points.first(), h, points.drop(1), handle, hasZ = entry.optInt("closed") == 1,
            catalogSource = CoordinateSource(binding, handle, height, points, world),
            layerHandle = if (entry.has("layerHandle")) {
                val id = entry.getString("layerHandle").toULong()
                require(id != 0uL)
                id.toString()
            } else null)
    }
}

internal fun coordinateEase(t: Double): Double {
    val u = t.coerceIn(0.0,1.0)
    return u*u*(3-2*u)
}

internal suspend fun flyToCoordinate(view: DrawingView, point: MeasurePoint, fit: CoordinateTable?) {
    val t = view.transform
    val start = t.model(t.width/2f,t.height/2f)
    val initial = t.zoom*minOf(t.width,t.height)/2
    val end = if (fit == null) initial else {
        val size = t.rotatedSize(fit.units * fit.height, 2.5 * (fit.rows.size + 1) * fit.height)
        minOf(t.width * .74 / size.x, t.height * .72 / size.y).toFloat()
    }
    val begin = withFrameNanos { it }
    try {
        do {
            val u = coordinateEase((withFrameNanos { it } - begin)/500_000_000.0)
            val at = MeasurePoint(start.x+(point.x-start.x)*u, start.y+(point.y-start.y)*u)
            view.markupCamera(at,t.width/2f,t.height/2f,initial+(end-initial)*u.toFloat())
        } while (u < 1)
    } finally {
        view.releaseMarkupCamera()
    }
}
