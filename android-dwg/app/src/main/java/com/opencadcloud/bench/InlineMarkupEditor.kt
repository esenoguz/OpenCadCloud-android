package com.opencadcloud.bench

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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.*
import kotlin.math.*

/** IME edits the live cloud, without a modal note window or changing model coordinates. */
@Composable
internal fun InlineMarkupEditor(
    view: DrawingView,
    camera: DrawingTransform,
    a: MeasurePoint,
    b: MeasurePoint,
    note: String,
    color: Int,
    onColor: (Int) -> Unit,
    saving: Boolean,
    error: String?,
    onNote: (String) -> Unit,
    onCancel: () -> Unit,
    onSave: () -> Unit,
    onCloudSave: () -> Unit,
    onAdd: () -> Unit,
    onDone: () -> Unit,
) {
    val density = LocalDensity.current
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = remember { FocusRequester() }
    val measurer = rememberTextMeasurer()
    val layout = LocalAppLayout.current
    var available by remember { mutableStateOf(IntSize.Zero) }
    var footer by remember { mutableStateOf(0) }
    MarkupFocus(view, a, b, available, footer.toFloat(), true)
    LaunchedEffect(Unit) {
        focus.requestFocus()
        keyboard?.show()
    }
    val p = camera.screen(a)
    val q = camera.screen(b)
    val width = abs(p.x - q.x).toFloat().coerceAtLeast(1f)
    val height = abs(p.y - q.y).toFloat().coerceAtLeast(1f)
    val inset = min(width, height) * .08f
    val textWidth = (width - 2 * inset).toInt().coerceAtLeast(1)
    val textHeight = (height - 2 * inset).toInt().coerceAtLeast(1)
    val fontSize =
        remember(note, textWidth, textHeight, density) {
            var low = .1f
            var high = with(density) { 24.sp.toPx() }
            repeat(12) {
                val mid = (low + high) / 2
                val result =
                    measurer.measure(
                        note.ifEmpty { ui("Notunuzu yazın…") },
                        TextStyle(fontSize = with(density) { mid.toSp() }),
                        constraints = Constraints(maxWidth = textWidth),
                    )
                if (result.size.height <= textHeight && !result.hasVisualOverflow) low = mid
                else high = mid
            }
            with(density) { low.toSp() }
        }
    Box(Modifier.fillMaxSize().imePadding().onSizeChanged { available = it }) {
        BasicTextField(
            note,
            { if (it.toByteArray(Charsets.UTF_8).size <= 2048 && '\u0000' !in it) onNote(it) },
            modifier =
                Modifier.offset {
                        IntOffset(
                            (min(p.x, q.x) + inset).roundToInt(),
                            (min(p.y, q.y) + inset).roundToInt(),
                        )
                    }
                    .size(with(density) { textWidth.toDp() }, with(density) { textHeight.toDp() })
                    .focusRequester(focus),
            enabled = !saving,
            textStyle =
                TextStyle(
                    color = markupColor(color),
                    fontSize = fontSize,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                ),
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
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    if (note.isEmpty())
                        Text(ui("Notunuzu yazın…"), color = markupColor(color), fontSize = fontSize)
                    Box(Modifier.fillMaxWidth(), propagateMinConstraints = true) { field() }
                }
            },
        )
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
                    DrawingColorButton(color, !saving, onColor)
                    TextButton(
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
                    TextButton(
                        enabled = !saving && note.isNotBlank(),
                        onClick = {
                            view.releaseMarkupCamera()
                            keyboard?.hide()
                            onAdd()
                        },
                    ) {
                        DockLabel("cloud", ui("Markup ekle"))
                    }
                }
            }
        }
    }
}
