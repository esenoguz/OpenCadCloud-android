package com.opencadcloud.bench

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import kotlin.math.*
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.*

/** IME edits the live cloud, without a modal note window or changing model coordinates. */
@Composable
internal fun InlineMarkupEditor(
    view: DrawingView,
    a: MeasurePoint,
    b: MeasurePoint,
    note: String,
    color: Int,
    onColor: (Int) -> Unit,
    saving: Boolean,
    error: String?,
    onNote: (String) -> Unit,
    onResize: (MarkupDraft) -> Unit,
    onCancel: () -> Unit,
    onSave: () -> Unit,
    onCloudSave: (() -> Unit)?,
    onAdd: (() -> Unit)?,
    onDone: () -> Unit,
    original: MarkupDraft? = null,
    mtext: Boolean = false,
    onDelete: (() -> Unit)? = null,
) {
    // Only IME hit testing and the caret need camera updates on the UI thread.
    var camera by remember(view) { mutableStateOf(view.transform) }
    DisposableEffect(view) {
        view.onCameraChanged = { camera = view.transform }
        onDispose { view.onCameraChanged = null }
    }
    val stableCanvas = LocalMarkupCanvas.current
    DisposableEffect(stableCanvas) {
        stableCanvas.value = true
        onDispose { stableCanvas.value = false }
    }
    val keyboard = LocalSoftwareKeyboardController.current
    val configuration = androidx.compose.ui.platform.LocalConfiguration.current
    val physicalKeyboard = configuration.keyboard != android.content.res.Configuration.KEYBOARD_NOKEYS &&
        configuration.hardKeyboardHidden == android.content.res.Configuration.HARDKEYBOARDHIDDEN_NO
    val focus = remember { FocusRequester() }
    val transformation = remember { VisualTransformation(::markupTransform) }
    val layout = LocalAppLayout.current
    var available by remember { mutableStateOf(IntSize.Zero) }
    var visibleHeight by remember { mutableStateOf(0) }
    var footer by remember { mutableStateOf(0) }
    var dragged by remember { mutableStateOf(false) }
    if (!dragged) {
        MarkupFocus(view, a, b, available, footer.toFloat(), true)
        LaunchedEffect(physicalKeyboard) {
            focus.requestFocus()
            if (physicalKeyboard) keyboard?.hide() else keyboard?.show()
        }
    }
    val p = camera.screen(a)
    val q = camera.screen(b)
    val placeholder = ui("Notunuzu yazın…")
    val lines = remember(note, placeholder) { MarkupLines(note.ifEmpty { placeholder }) }
    val style = markupNoteStyle(markupColor(color))
    Box(Modifier.fillMaxSize().onSizeChanged { available = it }.imePadding().onSizeChanged { visibleHeight = it.height }) {
        val outsideTap by rememberUpdatedState { point: Offset ->
            val margin = min(abs(p.x - q.x), abs(p.y - q.y)) * .05
            val outside = point.x < min(p.x,q.x) - margin || point.x > max(p.x,q.x) + margin ||
                point.y < min(p.y,q.y) - margin || point.y > max(p.y,q.y) + margin
            if (!saving && outside && point.y < visibleHeight - footer) {
                view.releaseMarkupCamera()
                keyboard?.hide()
                if (note.isBlank() || original == MarkupDraft(a, b, note, color, mtext)) onCancel()
                else onDone()
            }
        }
        // Behind the text, handles and dock. A drag or a second finger cancels the tap.
        val latest by rememberUpdatedState(MarkupDraft(a, b, note, color, mtext))
        val resize by rememberUpdatedState(onResize)
        Box(Modifier.fillMaxSize().pointerInput(saving) {
            if (saving) return@pointerInput
            awaitEachGesture {
                val down = awaitFirstDown()
                down.consume()
                val base = latest
                val transform = camera
                val u = transform.screen(base.start)
                val v = transform.screen(base.end)
                val inside = down.position.x.toDouble() in min(u.x,v.x)..max(u.x,v.x) &&
                    down.position.y.toDouble() in min(u.y,v.y)..max(u.y,v.y)
                var moving = false
                while (true) {
                    val event = awaitPointerEvent()
                    val change = event.changes.singleOrNull() ?: break
                    if (change.id != down.id || change.isConsumed) break
                    val delta = change.position - down.position
                    if (moving || delta.getDistance() > viewConfiguration.touchSlop) {
                        if (!inside) break
                        moving = true
                        dragged = true
                        change.consume()
                        val unit = 2.0 / (transform.zoom * min(transform.width, transform.height))
                        resize(base.moveBy(delta.x * unit, -delta.y * unit))
                        if (!change.pressed) break
                        continue
                    }
                    if (!change.pressed) {
                        change.consume()
                        if (change.uptimeMillis - down.uptimeMillis < viewConfiguration.longPressTimeoutMillis)
                            outsideTap(change.position)
                        break
                    }
                }
            }
        })
        BasicTextField(
            note,
            { if (it.toByteArray(Charsets.UTF_8).size <= 2048 && '\u0000' !in it) onNote(it) },
            modifier = Modifier.markupPosition(lines, markupParagraphWidth(lines, style), p, q).focusRequester(focus),
            enabled = !saving,
            textStyle = style.copy(color = Color.Transparent),
            visualTransformation = transformation,
            keyboardOptions =
                androidx.compose.foundation.text.KeyboardOptions(
                    imeAction = androidx.compose.ui.text.input.ImeAction.Done
                ),
            keyboardActions =
                androidx.compose.foundation.text.KeyboardActions(
                    onDone = {
                        if (note.isNotBlank()) {
                            view.releaseMarkupCamera()
                            keyboard?.hide()
                            onDone()
                        }
                    }
                ),
            cursorBrush = SolidColor(markupColor(color)),
            decorationBox = { field ->
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Box(Modifier.fillMaxWidth(), propagateMinConstraints = true) { field() }
                }
            },
        )
        val radius = with(LocalDensity.current) { 24.dp.roundToPx() }
        for (i in 0..3) {
            val x = if (i % 2 == 0) min(p.x,q.x) else max(p.x,q.x)
            val y = if (i < 2) min(p.y,q.y) else max(p.y,q.y)
            Canvas(Modifier.offset { IntOffset(x.roundToInt()-radius, y.roundToInt()-radius) }
                .size(48.dp).pointerInput(saving) {
                    if (saving) return@pointerInput
                    var base = latest
                    var movement = Offset.Zero
                    var transform = camera
                    detectDragGestures(
                        onDragStart = {
                            dragged = true
                            base = latest
                            movement = Offset.Zero
                            transform = camera
                        },
                        onDragCancel = { onResize(base) },
                    ) { event, delta ->
                        event.consume()
                        movement += delta
                        val unit = 2.0 / (transform.zoom * min(transform.width, transform.height))
                        val start = transform.screen(base.start)
                        val end = transform.screen(base.end)
                        val ox = if (i % 2 == 0) min(start.x,end.x) else max(start.x,end.x)
                        val oy = if (i < 2) min(start.y,end.y) else max(start.y,end.y)
                        val dx = (ox + movement.x).coerceIn(0.0, available.width.toDouble()) - ox
                        val dy = (oy + movement.y).coerceIn(0.0, (visibleHeight-footer).coerceAtLeast(0).toDouble()) - oy
                        onResize(base.dragCorner(i, dx * unit, -dy * unit, radius * 2 * unit))
                    }
                }) {
                drawCircle(Color.White, 9.dp.toPx())
                drawCircle(Color(0xff0079bc), 6.dp.toPx())
            }
        }
        DrawingPalette(color, !saving, onColor)
        Glass(
            Modifier.align(Alignment.BottomCenter)
                .widthIn(max = layout.dockWidth)
                .padding(horizontal = layout.edge, vertical = layout.dockBottom)
                .fillMaxWidth()
                .onSizeChanged { footer = it.height },
        ) {
            Column(Modifier.padding(8.dp)) {
                error?.let { Text(uiMessage(it), color = MaterialTheme.colorScheme.error) }
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    TextButton(
                        enabled = !saving,
                        onClick = {
                            view.releaseMarkupCamera()
                            keyboard?.hide()
                            onCancel()
                        },
                    ) {
                        DockLabel("back", ui("Vazgeç"))
                    }
                    if (layout.window == WindowLayout.Compact) DrawingColorButton(color, !saving, onColor)
                    if (onDelete != null) TextButton(
                        enabled = !saving,
                        onClick = {
                            keyboard?.hide()
                            onDelete()
                        },
                    ) {
                        DockLabel("trash", if (mtext) photoLabel("MText sil", "Delete MText")
                            else ui("Markup sil"), MaterialTheme.colorScheme.error)
                    }
                    if (onCloudSave != null) TextButton(
                        enabled = !saving && note.isNotBlank(),
                        onClick = {
                            view.releaseMarkupCamera()
                            keyboard?.hide()
                            onCloudSave()
                        },
                    ) {
                        DockLabel("cloud", ui("Buluta kaydet"))
                    }
                    TextButton(
                        enabled = !saving && note.isNotBlank(),
                        onClick = {
                            view.releaseMarkupCamera()
                            keyboard?.hide()
                            onSave()
                        },
                    ) {
                        DockLabel("save", if (saving) ui("Kaydediliyor…") else ui("Kaydet"))
                    }
                    if (onAdd != null) TextButton(
                        enabled = !saving && note.isNotBlank(),
                        onClick = {
                            view.releaseMarkupCamera()
                            keyboard?.hide()
                            onAdd()
                        },
                    ) {
                        if (mtext) DockLabel("mtext", photoLabel("MText ekle", "Add MText"))
                        else DockLabel("cloud", ui("Markup ekle"))
                    }
                }
            }
        }
    }
}
