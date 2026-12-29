package com.opencadcloud.bench

import androidx.compose.foundation.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.*

@Composable
private fun ViewerToolPanel(modifier: Modifier, content: @Composable ColumnScope.() -> Unit) {
    val layout = LocalAppLayout.current
    Glass(
        modifier
            .widthIn(max = layout.dockWidth)
            .padding(horizontal = layout.edge, vertical = layout.dockBottom)
            .fillMaxWidth(),
        RoundedCornerShape(22.dp),
    ) {
        Column(Modifier.padding(horizontal = 12.dp)) {
            content()
        }
    }
}

@Composable
internal fun DrawingToolPanel(modifier: Modifier, enabled: Boolean, onMode: (String) -> Unit) {
    val layout = LocalAppLayout.current
    Glass(modifier.widthIn(max = layout.dockWidth)
        .padding(horizontal = layout.edge, vertical = layout.dockBottom).fillMaxWidth()) {
        AdaptiveDockRow(5) {
            DockButton("close", ui("Kapat")) { onMode("") }
            DockButton("edit", ui("Çiz"), enabled = enabled) { onMode("pen") }
            DockButton("cloud", ui("Markup"), enabled = enabled) { onMode("cloudMarkup") }
            DockButton("photo", ui("Fotoğraf ekle"), enabled = enabled) { onMode("photos") }
            DockButton("mtext", ui("MText Kutusu"), enabled = enabled) { onMode("mtext") }
        }
    }
}

@Composable
internal fun ReferenceMeasurePanel(
    modifier: Modifier,
    area: Boolean,
    completed: Boolean,
    valid: Boolean,
    left: String,
    right: String,
    onMode: (String) -> Unit,
    onClose: () -> Unit,
    onSnap: () -> Unit,
    lineweights: Boolean,
    onLineweights: (Boolean) -> Unit,
    onConfirm: () -> Unit,
    onNew: () -> Unit,
    onUndo: () -> Unit,
    canUndo: Boolean,
    canAnnotate: Boolean,
) {
    val layout = LocalAppLayout.current
    val ToolBlue = MaterialTheme.colorScheme.primary
    val ToolText = MaterialTheme.colorScheme.onSurface
    ViewerToolPanel(modifier) {
        Row(
            Modifier.fillMaxWidth().padding(top = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            listOf(
                    (if (area) "perimeter" else "length") to left,
                    (if (area) "area" else "angle") to right,
                )
                .forEach { (icon, value) ->
                    Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                        MeasureGlyph(icon, ToolBlue)
                        Spacer(Modifier.width(8.dp))
                        Box(
                            Modifier.weight(1f)
                                .heightIn(min = 34.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(
                                    MaterialTheme.colorScheme.surface.copy(alpha = .42f)
                                )
                                .border(
                                    .5.dp,
                                    ToolText.copy(alpha = .10f),
                                    RoundedCornerShape(8.dp),
                                )
                                .padding(horizontal = 4.dp, vertical = 5.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(value, color = ToolText, fontSize = 15.sp)
                        }
                    }
                }
        }
        Row(
            Modifier.fillMaxWidth().padding(top = 10.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
        ) {
            if (area && canUndo && !completed) {
                Box(Modifier.weight(1f).heightIn(min = 54.dp)
                    .clickable(role = Role.Button, onClick = onUndo)
                    .semantics { contentDescription = ui("Son noktayı geri al") },
                    contentAlignment = Alignment.Center) { DockLabel("undo", ui("Geri al"), ToolText) }
            }
            listOf(ui("Distance") to false, ui("Area") to true).forEach { (label, isArea) ->
                val chosen = area == isArea
                val color = if (chosen) ToolBlue else ToolText
                Column(
                    Modifier.weight(1f)
                        .heightIn(min = 54.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .clickable { onMode(if (isArea) "area" else "measure") }
                        .semantics { selected = chosen },
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    MeasureGlyph(if (isArea) "area" else "ruler", color)
                    Spacer(Modifier.height(3.dp))
                    Text(label, color = color, fontSize = 12.sp)
                }
            }
            Column(
                Modifier.weight(1.2f).heightIn(min = 54.dp).clickable { onMode("coordinates") },
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Text("X,Y", color = ToolText, fontSize = 15.sp)
                Spacer(Modifier.height(3.dp))
                Text(ui("Koordinat"), color = ToolText, fontSize = 12.sp, maxLines = 1)
            }

        }
        Row(
            Modifier.fillMaxWidth().height(layout.actionHeight),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            @Composable
            fun RowScope.action(icon: String, label: String, description: String = label,
                enabled: Boolean = true, tint: Color = ToolText, click: () -> Unit) {
                Box(
                    Modifier.weight(1f).fillMaxHeight()
                        .clickable(enabled = enabled, role = Role.Button, onClick = click)
                        .semantics { contentDescription = description },
                    contentAlignment = Alignment.Center,
                ) { DockLabel(icon, label, tint) }
            }
            action("close", ui("Kapat"), ui("Ölçümü kapat"), click = onClose)
            action("settings", ui("Ayarlar"), click = onSnap)
            val tint = if (lineweights) ToolBlue else ToolText
            Column(
                Modifier.weight(1.35f).fillMaxHeight().toggleable(
                    value = lineweights,
                    role = Role.Switch,
                    onValueChange = onLineweights,
                ),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Canvas(Modifier.size(22.dp)) {
                    for (i in 0..2) {
                        val y = (4 + i * 7).dp.toPx()
                        drawLine(tint, Offset(0f, y), Offset(size.width, y),
                            (if (lineweights) 1 + i * 2 else 1).dp.toPx())
                    }
                }
                Spacer(Modifier.height(4.dp))
                Text(ui("Kalınlık"),
                    color = tint, fontSize = LocalAppLayout.current.label,
                    lineHeight = LocalAppLayout.current.labelLine, maxLines = 1)
            }
            action(DraftTool.LINEAR.icon, ui("Linear"), enabled = canAnnotate,
                tint = if (canAnnotate) ToolText else ToolText.copy(alpha = .35f)) { onMode("linear") }
            action(DraftTool.ALIGNED.icon, ui("Aligned"), enabled = canAnnotate,
                tint = if (canAnnotate) ToolText else ToolText.copy(alpha = .35f)) { onMode("aligned") }
            when {
                completed -> action("measure", ui("Yeni ölçüm"), click = onNew)
                else -> action("check", ui("Onayla"), ui("Ölçümü onayla"),
                    enabled = valid, tint = if (valid) ToolBlue else ToolBlue.copy(alpha = .35f), click = onConfirm)
            }
        }
    }
}

@Composable
private fun MeasureGlyph(kind: String, color: Color) {
    Canvas(Modifier.size(22.dp)) {
        val s = size.width / 24f
        fun line(x: Float, y: Float, u: Float, v: Float) =
            drawLine(color, Offset(x * s, y * s), Offset(u * s, v * s), 1.3f * s)
        when (kind) {
            "ruler" -> {
                drawRoundRect(
                    color,
                    Offset(2 * s, 8 * s),
                    Size(20 * s, 8 * s),
                    CornerRadius(2 * s),
                    style = Stroke(1.4f * s),
                )
                for (i in 0..4) line(5f + i * 3, 8f, 5f + i * 3, if (i % 2 == 0) 12f else 10.5f)
            }
            "angle" -> {
                line(4f, 19f, 20f, 19f)
                line(4f, 19f, 17f, 5f)
                drawArc(
                    color,
                    -48f,
                    48f,
                    false,
                    Offset(-5 * s, 10 * s),
                    Size(18 * s, 18 * s),
                    style = Stroke(1.4f * s),
                )
                drawCircle(color, 1.6f * s, Offset(4 * s, 19 * s))
            }
            "length" -> {
                line(4f, 12f, 20f, 12f)
                line(4f, 7f, 4f, 17f)
                line(20f, 7f, 20f, 17f)
                line(4f, 12f, 7f, 9f)
                line(4f, 12f, 7f, 15f)
                line(20f, 12f, 17f, 9f)
                line(20f, 12f, 17f, 15f)
            }
            else -> {
                val p = Path()
                p.moveTo(4 * s, 7 * s)
                p.lineTo(18 * s, 4 * s)
                p.lineTo(21 * s, 18 * s)
                p.lineTo(7 * s, 21 * s)
                p.close()
                if (kind == "area") drawPath(p, color.copy(alpha = .18f))
                drawPath(p, color, style = Stroke(1.4f * s, join = StrokeJoin.Round))
                if (kind == "area") {
                    line(8f, 15f, 15f, 8f)
                    line(11f, 18f, 18f, 11f)
                } else {
                    drawCircle(color, 1.5f * s, Offset(4 * s, 7 * s))
                    drawCircle(color, 1.5f * s, Offset(21 * s, 18 * s))
                }
            }
        }
    }
}
