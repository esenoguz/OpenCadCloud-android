package com.opencadcloud.bench

import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.Alignment

internal val markupPalette = listOf(1, 2, 3, 4, 5, 6, 30, 40, 110, 150, 200, 230, 7, 8, 9)

internal fun markupColor(index: Int) =
    when (index) {
        2 -> Color.Yellow
        3 -> Color.Green
        4 -> Color.Cyan
        5 -> Color.Blue
        6 -> Color.Magenta
        7 -> Color.White
        8 -> Color(0xff808080)
        9 -> Color(0xffc0c0c0)
        30 -> Color(0xffff7f00)
        40 -> Color(0xffffbf00)
        110 -> Color(0xff00ff7f)
        150 -> Color(0xff007fff)
        200 -> Color(0xffbf00ff)
        230 -> Color(0xffff007f)
        else -> Color.Red
    }

@Composable
internal fun MarkupColors(selected: Int, enabled: Boolean, colors: List<Int> = markupPalette, columns: Int = 5, rowHeight: androidx.compose.ui.unit.Dp = 48.dp, onColor: (Int) -> Unit) {
    val chosen = selected
    Column {
        colors.chunked(columns).forEach { row ->
            Row(Modifier.fillMaxWidth()) {
                row.forEach { index ->
                    Box(
                        Modifier.weight(1f).height(rowHeight)
                            .semantics {
                                contentDescription = ui("Markup rengi {{p0}}", index)
                                this.selected = index == chosen
                            }
                            .clickable(enabled = enabled) { onColor(index) },
                        contentAlignment = androidx.compose.ui.Alignment.Center,
                    ) {
                        Box(Modifier.size(minOf(36.dp, rowHeight - 10.dp))
                            .border(if (index == selected) 2.dp else 0.dp,
                                MaterialTheme.colorScheme.onSurface, CircleShape)
                            .padding(if (rowHeight < 48.dp) 3.dp else 5.dp)
                            .background(markupColor(index), CircleShape))
                    }
                }
            }
        }
    }
}

/** Shared compact dock control; the palette exists only while requested. */
@Composable
internal fun DrawingColorButton(selected: Int, enabled: Boolean, onColor: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    TextButton(enabled = enabled, onClick = { open = true }) { DockLabel("palette", ui("Renk")) }
    if (open) {
        androidx.compose.ui.window.Dialog(onDismissRequest = { open = false }) {
            Glass(Modifier.widthIn(max = 320.dp).fillMaxWidth()) {
                Column(Modifier.verticalScroll(androidx.compose.foundation.rememberScrollState()).padding(20.dp)) {
                    Text(ui("Renk"), style = MaterialTheme.typography.titleLarge)
                    Spacer(Modifier.height(12.dp))
                    MarkupColors(selected, enabled) {
                        onColor(it)
                        open = false
                    }
                    TextButton(onClick = { open = false },
                        modifier = Modifier.align(androidx.compose.ui.Alignment.End)) { Text(ui("Kapat")) }
                }
            }
        }
    }
}

@Composable
internal fun BoxScope.DrawingPalette(
    selected: Int, enabled: Boolean, onColor: (Int) -> Unit,
) {
    val layout = LocalAppLayout.current
    if (layout.window == WindowLayout.Compact) return
    BoxWithConstraints(Modifier.align(Alignment.BottomCenter).fillMaxWidth()) {
        val space = (maxWidth - layout.dockWidth) / 2 - layout.edge
        val count = (space / 48.dp).toInt().coerceIn(0, 5)
        if (count == 0) {
            Box(Modifier.align(Alignment.BottomEnd).padding(end = layout.edge, bottom = layout.popupBottom)) {
                DrawingColorButton(selected, enabled, onColor)
            }
        } else {
            val colors = markupPalette.take(count * 2).let {
                if (selected in it) it else it.dropLast(1) + selected
            }
            Glass(Modifier.align(Alignment.BottomEnd)
                .padding(end = layout.edge, bottom = layout.dockBottom)
                .width(48.dp * count)) {
                MarkupColors(selected, enabled, colors, count, layout.actionHeight / 2, onColor)
            }
        }
    }
}
