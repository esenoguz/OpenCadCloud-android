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

internal fun xyValue(value: Double) = String.format(Locale.US, "%.4f", value)

internal data class CoordinateTable(
    val source: DraftBinding, val origin: MeasurePoint, val height: Double,
    val rows: List<MeasurePoint>,
    val handle: Long = 0, val delete: Boolean = false, val hasZ: Boolean = false,
) {
    val units get() = if (hasZ) 66 else 46
    val center get() = MeasurePoint(origin.x+units*.5*height, origin.y-1.25*(rows.size+1)*height)
    fun contains(p: MeasurePoint) = p.x in origin.x..(origin.x+units*height) &&
        p.y in (origin.y-2.5*(rows.size+1)*height)..origin.y
    fun payload(current: DraftBinding): String {
        require(source == current && rows.size in 1..255)
        val frame = requireNotNull(source.frame.drawingFrame())
        val h = height * frame[2]
        require(h.isFinite() && h > 0)
        return buildString {
            append("7 ${if (hasZ) 1 else 0} $h ${rows.size+1}")
            for (p in listOf(origin) + rows) {
                val (x, y) = p.absoluteXY(frame)
                require(x.isFinite() && y.isFinite() && xyValue(x).length <= 18 && xyValue(y).length <= 18)
                append(" $x $y")
            }
            append('\n')
            if (hasZ) append(rows.joinToString(" ") { point ->
                point.z?.also { require(it.isFinite() && xyValue(it).length <= 18) }?.toString() ?: "-"
            })
        }
    }
}

internal fun List<MeasurePoint>.moveCoordinate(from: Int, to: Int): List<MeasurePoint> {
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

@Composable
internal fun BoxScope.CoordinatePanel(
    binding: DraftBinding?, points: List<MeasurePoint>, view: DrawingView,
    placing: Boolean, saving: Boolean, showZ: Boolean,
    table: CoordinateTable?, catalog: ((List<CoordinateTable>) -> Unit) -> Unit,
    select: (CoordinateTable?) -> Unit, center: (MeasurePoint) -> Unit, clear: () -> Unit,
    remove: (Int) -> Unit, place: (Boolean) -> Unit,
    move: (Int, Int) -> Unit,
    snap: () -> Unit, close: () -> Unit, save: (CoordinateTable, (String?) -> Unit) -> Unit,
) {
    var listing by remember { mutableStateOf<List<CoordinateTable>?>(null) }
    var confirm by remember { mutableStateOf(false) }
    val frame = binding?.frame?.drawingFrame()
    var error by remember { mutableStateOf("") }
    val rows = remember(points, binding, showZ) {
        if (frame == null) emptyList() else points.mapIndexed { i, p ->
            val (x,y) = p.absoluteXY(frame)
            listOf((i+1).toString(), xyValue(x), xyValue(y)) + if (showZ) listOf(p.z?.let(::xyValue) ?: "—") else emptyList()
        }
    }
    val labels = if (showZ) listOf("No", "X", "Y", "Z") else listOf("No", "X", "Y")
    val units = if (showZ) 66 else 46
    val layout = LocalAppLayout.current
    if (confirm) AlertDialog(
        onDismissRequest = { confirm=false },
        title = { Text(photoLabel("Tabloyu sil", "Delete table")) },
        text = { Text(if (table == null) photoLabel("Listedeki noktalar temizlensin mi?", "Clear all draft points?")
            else photoLabel("Bu tablo DWG’den silinsin mi?", "Delete this table from the DWG?")) },
        dismissButton = { TextButton(onClick={confirm=false}) { Text(ui("İptal")) } },
        confirmButton = { TextButton(onClick={
            confirm=false
            if (table == null) clear() else save(table.copy(delete=true)) { problem ->
                if (problem == null) close() else error = problem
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
                    Text(if(listing!=null) photoLabel("Tablolar", "Tables")
                        else photoLabel("Koordinat", "Coordinates") + (table?.let { " #${it.handle.toString(16).uppercase()}" } ?: "") + " · ${rows.size}/255", Modifier.weight(1f),
                        style=MaterialTheme.typography.titleMedium)
                    if (listing == null) CoordinateExportMenu(rows, table?.handle, !saving && dragging < 0)
                    IconButton(onClick={if(listing!=null) listing=null else close()}) { Glyph("close") }
                }
                HorizontalDivider()
                if(error.isNotBlank()) Text(error, color=MaterialTheme.colorScheme.error,fontSize=12.sp)
                val tables = listing
                if (tables != null) {
                    LazyColumn(Modifier.weight(1f)) {
                        if (tables.isEmpty()) item { Text(photoLabel("Kayıtlı koordinat tablosu yok.", "No saved coordinate tables."), Modifier.padding(12.dp)) }
                        items(tables.size) { i ->
                            val entry = tables[i]
                            Row(Modifier.fillMaxWidth().clickable { listing=null;select(entry) }
                                .padding(vertical=14.dp), verticalAlignment=Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(photoLabel("Tablo", "Table")+" #"+entry.handle.toString(16).uppercase(),
                                        color=MaterialTheme.colorScheme.primary)
                                    if (frame != null) {
                                        val first = entry.rows.first().absoluteXY(frame)
                                        Text("X  ${xyValue(first.x)}    Y  ${xyValue(first.y)}",fontSize=11.sp)
                                    }
                                }
                                Text("${entry.rows.size} "+photoLabel("nokta", "points"))
                            }
                            HorizontalDivider()
                        }
                    }
                    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
                        TextButton(onClick={listing=null}) { Text(ui("Geri")) }
                        TextButton(onClick={listing=null;select(null)}) { Text(photoLabel("Yeni tablo","New table")) }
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
                                if (index > 0) add(CustomAccessibilityAction(photoLabel("Yukarı taşı","Move up")) {
                                    move(index,index-1); true
                                })
                                if (index < rows.lastIndex) add(CustomAccessibilityAction(photoLabel("Aşağı taşı","Move down")) {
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
                        Text(if(frame==null) photoLabel("Çizim koordinatları alınamadı.", "Drawing coordinates unavailable.")
                            else photoLabel("Çizimde noktaları seçin.", "Select points in the drawing."),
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
                    action(photoLabel("Tablolar","Tables"),true) { catalog { listing = it } }
                    action("Snap",true) { snap() }
                    action(photoLabel("Tabloyu sil","Delete table"),table!=null || rows.isNotEmpty(),true) { confirm=true }
                    Button(enabled=rows.isNotEmpty() && ready && !confirm,contentPadding=PaddingValues(horizontal=8.dp),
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
    var origin by remember(binding) { mutableStateOf(table?.origin ?: t.model(t.width*.15f,t.height*.22f)) }
    var height by remember(binding) {
        val pixels = minOf(14f*density, t.width*.7f/units, t.height*.55f/((rows.size+1)*2.5f))
        mutableDoubleStateOf(table?.height ?: (t.model(pixels,0f).x - t.model(0f,0f).x))
    }
    val px = (height * t.zoom * minOf(t.width,t.height)/2).toFloat()
    val pos = t.screen(origin)
    val ink = Color(0xff008be8)
    val paint = remember { android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        color = android.graphics.Color.WHITE
    } }
    val lines = remember(rows) { listOf(labels)+rows }
    // Clip the interactive area to the viewport even for very tall schedules.
    val left = pos.x.toFloat()
    val top = pos.y.toFloat()
    val x0 = maxOf(0f,left)
    val y0 = maxOf(0f,top)
    val x1 = minOf(t.width.toFloat(),left+units*px)
    val y1 = minOf(t.height.toFloat(),top+lines.size*2.5f*px)
    if (x1>x0 && y1>y0) {
        Canvas(Modifier.offset { IntOffset(x0.toInt(),y0.toInt()) }
            .size(((x1-x0)/density).dp,((y1-y0)/density).dp)
            .pointerInput(view,saving) {
                detectDragGestures { change, delta ->
                    change.consume()
                    if (!saving) {
                        val camera = view.transform
                        val at = camera.screen(origin)
                        origin = camera.model(at.x.toFloat()+delta.x, at.y.toFloat()+delta.y)
                    }
                }
            }) {
            drawRect(Color(0xff223445))
            val cols = if (showZ) listOf(0,6,26,46,66) else listOf(0,6,26,46)
            val dx = left-x0
            val dy = top-y0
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
            Text(error.ifEmpty { photoLabel("Tabloyu sürükleyerek yerleştirin", "Drag the table into place") },fontSize=13.sp)
            Row(verticalAlignment=Alignment.CenterVertically) {
                TextButton(enabled=!saving,onClick={error="";place(false)}) { Text(ui("Geri")) }
                IconButton(enabled=!saving && px>2,onClick={height/=1.2}) { Text("−",fontSize=20.sp) }
                IconButton(enabled=!saving && px<80,onClick={height*=1.2}) { Text("+",fontSize=20.sp) }
                Button(enabled=!saving && x1>x0 && y1>y0,onClick={
                    error=""
                    save(CoordinateTable(binding,origin,height,points,table?.handle ?: 0,hasZ=showZ)) { problem ->
                        if(problem==null) close() else error=problem
                    }
                }) { Text(photoLabel("DWG’ye yaz","Save to DWG")) }
            }
        }
    }
}


// Hit-test both the numbered badge and its tip in screen units, independent of zoom.
internal fun coordinateHandle(
    points: List<MeasurePoint>, camera: DrawingTransform, x: Float, y: Float,
    density: Float, mouse: Boolean,
): Int {
    var best = -1
    var nearest = Double.POSITIVE_INFINITY
    points.forEachIndexed { i, point ->
        val p = camera.screen(point)
        val dx = (x - p.x) / density
        val dy = (y - p.y) / density
        val tip = kotlin.math.hypot(dx, dy)
        val badge = kotlin.math.hypot(dx, dy + 20)
        if (tip <= (if (mouse) 10 else 28) || badge <= (if (mouse) 14 else 20)) {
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
        val points = DraftSession.points(entry.getJSONArray("points"),256).map {
            MeasurePoint((it.x-x)/s,(it.y-y)/s,it.z)
        }
        val handle = entry.getString("handle").toLong(16)
        val h = entry.getDouble("height")/s
        require(points.size >= 2 && handle > 0 && h.isFinite() && h>0)
        CoordinateTable(binding,points.first(),h,points.drop(1),handle,hasZ=entry.optInt("closed")==1)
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
    val end = if (fit == null) initial else minOf(
        t.width*.74/(fit.units*fit.height),t.height*.72/(2.5*(fit.rows.size+1)*fit.height)
    ).toFloat()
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
