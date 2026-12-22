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
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.unit.dp
import kotlin.math.hypot

private class PenInput(private val view: DrawingView) {
    var hardwareEraser by mutableStateOf(false)
        private set
    private var activePointer = -1
    private var drawingWithFinger = false
    private var navigating = false
    private var camera = view.transform
    private var tolerance = 0.0
    private val points = ArrayList<MeasurePoint>()
    var live by mutableStateOf<List<MeasurePoint>>(emptyList())
        private set

    private fun sample(x: Float, y: Float) {
        val p = camera.model(x,y)
        val last = points.lastOrNull()
        if (last == null || hypot(p.x-last.x,p.y-last.y) > maxOf(1e-12,tolerance*.35)) points.add(p)
    }

    fun event(e: MotionEvent, penOnly: Boolean, finish: (List<MeasurePoint>) -> Unit): Boolean {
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
            points.clear()
            live = emptyList()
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
            live = emptyList()
            return true
        }
        for (h in 0 until e.historySize) sample(e.getHistoricalX(i,h), e.getHistoricalY(i,h))
        sample(e.getX(i),e.getY(i))
        val up = index == i && (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_POINTER_UP)
        if (up || points.size >= 4096) {
            if (e.flags and MotionEvent.FLAG_CANCELED == 0) {
                val path = simplifyPen(points,tolerance)
                if (path.size > 2 || path.first() != path.last()) finish(path) else finish(listOf(path.first()))
            }
            if (up) activePointer = -1
            points.clear()
            if (!up) sample(e.getX(i),e.getY(i))
        }
        live = if (up) emptyList() else points.toList()
        return true
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun PenOverlay(
    view: DrawingView, binding: DraftBinding, saving: Boolean, close: () -> Unit,
    save: (DraftBinding, List<PenStroke>, (String?) -> Unit) -> Unit,
    initialColor: Int,
    onColorSelected: (Int) -> Unit,
) {
    val layout = LocalAppLayout.current
    val journal = rememberDraftJournal(binding,"pen")
    var strokes by remember(journal) { mutableStateOf(runCatching { restorePen(journal?.restore()) }.getOrDefault(emptyList())) }
    val input = remember(view,binding) { PenInput(view) }
    var color by remember { mutableIntStateOf(initialColor) }
    var width by remember { mutableIntStateOf(25) }
    var penOnly by remember(binding) { mutableStateOf(false) }
    var erase by remember { mutableStateOf(false) }
    val undo = remember(binding) { ArrayDeque<List<PenStroke>>() }
    var error by remember { mutableStateOf<String?>(null) }
    var confirm by remember { mutableStateOf(false) }
    var camera by remember(view) { mutableStateOf(view.transform) }
    DisposableEffect(view) {
        view.onCameraChanged = { camera = view.transform }
        onDispose { view.onCameraChanged = null }
    }
    fun update(next: List<PenStroke>) {
        strokes = next
        journal?.write(penState(next))
        error = null
    }
    fun change(next: List<PenStroke>) {
        if (next == strokes) return
        if (undo.size >= 32) undo.removeFirst()
        undo.addLast(strokes)
        update(next)
    }
    fun back() {
        if (!saving) {
            if (strokes.isEmpty()) close() else confirm = true
        }
    }
    val eraseRadius = with(androidx.compose.ui.platform.LocalDensity.current) { 12.dp.toPx() }
    BackHandler { back() }
    Box(Modifier.fillMaxSize()) {
        Canvas(Modifier.fillMaxSize().pointerInteropFilter { event ->
            if (saving) true else input.event(event, penOnly) { path ->
                if (erase || input.hardwareEraser) {
                    val t = view.transform
                    val radius = 2.0 * eraseRadius / (t.zoom * minOf(t.width, t.height))
                    change(strokes.filterNot { it.hitBy(path,radius) })
                } else if (path.size >= 2) change(strokes + PenStroke(color,path,width))
            }
        }) {
            val t = camera
            fun drawInk(points: List<MeasurePoint>, ink: Int, weight: Int) {
                val style = Stroke(width = (weight*.08f).dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
                if (points.size < 2) return
                val path = Path()
                points.forEachIndexed { index, point ->
                    val p = t.screen(point)
                    if (index == 0) path.moveTo(p.x.toFloat(),p.y.toFloat())
                    else path.lineTo(p.x.toFloat(),p.y.toFloat())
                }
                drawPath(path,markupColor(ink),style = style)
            }
            strokes.forEach { drawInk(it.points,it.color,it.width) }
            if (erase || input.hardwareEraser) {
                input.live.lastOrNull()?.let {
                    val p = t.screen(it)
                    drawCircle(androidx.compose.ui.graphics.Color.White,eraseRadius,
                        androidx.compose.ui.geometry.Offset(p.x.toFloat(),p.y.toFloat()),style=Stroke(2.dp.toPx()))
                }
            } else drawInk(input.live,color,width)
        }
        val ready = !saving && input.live.isEmpty()
        val selectColor: (Int) -> Unit = {
            color = it
            erase = false
            onColorSelected(it)
        }
        DrawingPalette(color, ready, selectColor)
        Glass(Modifier.align(Alignment.BottomCenter).widthIn(max = layout.dockWidth)
            .padding(horizontal = layout.edge, vertical = layout.dockBottom).fillMaxWidth()) {
            Column(Modifier.padding(8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(error ?: if (saving) ui("Kaydediliyor…") else if (erase)
                    photoLabel("Silgi · Kaydedilmemiş çizgiye dokunun", "Eraser · Touch an unsaved stroke") else
                    if (!penOnly) photoLabel("Parmakla veya kalemle çizin · İki parmakla kaydırın ve yakınlaştırın",
                        "Draw with a finger or pen · Pan and zoom with two fingers") else
                    photoLabel("Kalemle çizin · Parmakla kaydırın ve yakınlaştırın",
                        "Draw with the pen · Pan and zoom with fingers"),
                    style = MaterialTheme.typography.bodySmall)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    penWidths.forEach { value ->
                        val selected = !erase && value == width
                        val tint = if (selected) MaterialTheme.colorScheme.primary else LocalContentColor.current
                        TextButton(onClick={ width=value; erase=false }, enabled=ready,
                            contentPadding=PaddingValues(0.dp),modifier=Modifier.weight(1f)) {
                            Column(horizontalAlignment=Alignment.CenterHorizontally) {
                                Canvas(Modifier.size(28.dp,12.dp)) {
                                    drawLine(tint,androidx.compose.ui.geometry.Offset(0f,center.y),
                                        androidx.compose.ui.geometry.Offset(size.width,center.y),
                                        (value*.08f).dp.toPx(),StrokeCap.Round)
                                }
                                Text(String.format(java.util.Locale.ROOT,"%.2f",value/100.0),
                                    color=tint,style=MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                    Text("mm",style=MaterialTheme.typography.labelSmall)
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(enabled=ready,onClick=::back,modifier=Modifier.weight(1f)) { DockLabel("back",ui("Geri")) }
                    TextButton(enabled=ready && (strokes.isNotEmpty() || undo.isNotEmpty()),onClick={
                        update(if (undo.isEmpty()) strokes.dropLast(1) else undo.removeLast())
                    },
                        modifier=Modifier.weight(1f)) { DockLabel("undo",photoLabel("Geri al","Undo")) }
                    DockButton(
                        "edit", photoLabel("Sadece Kalem", "Pen only"), penOnly,
                        modifier = Modifier.weight(1f), enabled = ready,
                    ) { penOnly = !penOnly }
                    TextButton(enabled=ready,onClick={ erase = !erase },modifier=Modifier.weight(1f),
                        contentPadding=PaddingValues(0.dp)) {
                        DockLabel("eraser",photoLabel("Silgi","Eraser"),
                            if (erase) MaterialTheme.colorScheme.error else LocalContentColor.current)
                    }
                    if (layout.window == WindowLayout.Compact) DrawingColorButton(color, ready, selectColor)
                    TextButton(enabled=ready && strokes.isNotEmpty(),modifier=Modifier.weight(1f),onClick={
                        save(binding,strokes) { problem ->
                            if (problem == null) close() else error = problem
                        }
                    }) { DockLabel("save",ui("Kaydet")) }
                }
            }
        }
    }
    if (confirm) AlertDialog(onDismissRequest={ confirm=false },
        text={ Text(photoLabel("Kaydedilmemiş kalem çizimleri silinsin mi?", "Discard unsaved strokes?")) },
        confirmButton={ TextButton(onClick={ update(emptyList()); close() }) { Text(ui("Değişiklikleri bırak")) } },
        dismissButton={ TextButton(onClick={ confirm=false }) { Text(ui("İptal")) } })
}
