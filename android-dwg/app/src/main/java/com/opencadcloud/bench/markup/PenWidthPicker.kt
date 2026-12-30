package com.opencadcloud.bench

import androidx.compose.animation.*
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private const val SharedColors = 5
private const val VisibleColors = 10
private const val ColorColumns = 2
private const val ColorRows = VisibleColors / ColorColumns
private val ColorRowHeight = 32.dp
private val compactPaletteWidth = 48.dp

@Composable
internal fun PaletteUndo(enabled: Boolean, modifier: Modifier = Modifier, onUndo: () -> Unit) {
    Glass(modifier, RoundedCornerShape(16.dp)) {
        Box(
            Modifier.width(compactPaletteWidth).height(LocalAppLayout.current.dockHeight)
                .clickable(enabled = enabled, role = Role.Button, onClick = onUndo),
            contentAlignment = Alignment.Center,
        ) {
            val ink = LocalContentColor.current
            DockLabel("undo", ui("Geri al"), if (enabled) ink else ink.copy(alpha = .38f))
        }
    }
}

@Composable
internal fun BoxScope.PenPalette(
    pen: PenPreferences, enabled: Boolean, erasing: Boolean,
    paletteOpen: Boolean, onExpand: () -> Unit,
    canUndo: Boolean, onUndo: () -> Unit,
) {
    val layout = LocalAppLayout.current
    BoxWithConstraints(Modifier.align(Alignment.BottomEnd).fillMaxWidth()) {
        val inset = if (erasing) 12.dp else 0.dp
        val sideWidth = (maxWidth - layout.dockWidth) / 2 - layout.gap - inset
        val expandedWidth = if (erasing) 72.dp else 84.dp
        val requiredWidth = compactPaletteWidth + layout.gap +
            (if (paletteOpen) expandedWidth else compactPaletteWidth)
        val bottom by animateDpAsState(
            targetValue = (if (sideWidth >= requiredWidth) layout.dockBottom else layout.contentBottom) + inset,
            animationSpec = tween(200),
            label = "Pen palette position",
        )
        Row(
            Modifier.align(Alignment.BottomEnd).padding(end = layout.edge + inset, bottom = bottom, top = layout.edge + inset),
            horizontalArrangement = Arrangement.spacedBy(layout.gap),
            verticalAlignment = Alignment.Bottom,
        ) {
            PaletteUndo(enabled && canUndo, onUndo = onUndo)
            Glass(shape = RoundedCornerShape(16.dp)) {
                PenPaletteContents(pen, enabled, erasing, paletteOpen, expandedWidth, onExpand)
            }
        }
    }
}

@Composable
private fun PenPaletteContents(
    pen: PenPreferences, enabled: Boolean, erasing: Boolean,
    paletteOpen: Boolean, expandedWidth: androidx.compose.ui.unit.Dp, onExpand: () -> Unit,
) {
    val layout = LocalAppLayout.current
    AnimatedContent(
        targetState = paletteOpen,
        contentAlignment = Alignment.BottomEnd,
        transitionSpec = {
            (fadeIn(tween(130, delayMillis = 70)) togetherWith fadeOut(tween(90)))
                .using(SizeTransform { _, _ -> tween(200) })
        },
        label = "Pen palette",
    ) { expanded ->
        if (expanded) {
            val scroll = rememberScrollState()
            LaunchedEffect(erasing) { scroll.scrollTo(0) }
            Column(Modifier.width(expandedWidth).verticalScroll(scroll)) {
                if (erasing) {
                    Column(Modifier.padding(4.dp)) {
                        EraserSizePicker(pen.eraserDiameter, enabled, pen::selectEraserDiameter)
                    }
                } else {
                    PenWidthPicker(pen.width, enabled, pen::selectWidth)
                    HorizontalDivider(Modifier.padding(horizontal = 10.dp, vertical = 4.dp))
                    val pages = remember {
                        val shared = markupPalette.take(SharedColors)
                        markupPalette.drop(SharedColors).chunked(VisibleColors - SharedColors)
                            .map { shared + it }
                    }
                    val pager = rememberPagerState(
                        initialPage = pages.indexOfFirst { pen.color in it }.coerceAtLeast(0),
                        pageCount = { pages.size },
                    )
                    HorizontalPager(pager, Modifier.height(ColorRowHeight * ColorRows)) { page ->
                        MarkupColors(pen.color, enabled, pages[page], columns = ColorColumns,
                            rowHeight = ColorRowHeight, onColor = pen::selectColor)
                    }
                }
            }
        } else {
            Column(
                Modifier.width(compactPaletteWidth).height(layout.dockHeight)
                    .semantics {
                        contentDescription = if (erasing) ui("Silgi") + " Ø" + pen.eraserDiameter
                            else ui("Kalınlık") + " " + penWidthLabel(pen.width) +
                                ", " + ui("Markup rengi {{p0}}", pen.color)
                    }
                    .clickable(enabled = enabled, role = Role.Button, onClick = onExpand),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterVertically),
            ) {
                val icon = Modifier.size(24.dp)
                if (erasing) {
                    Glyph("eraser", MaterialTheme.colorScheme.error)
                    Text("Ø${pen.eraserDiameter}", style = MaterialTheme.typography.labelMedium)
                } else {
                    PenLineSample(pen.width, LocalContentColor.current, icon)
                    Box(icon.border(1.dp, LocalContentColor.current, CircleShape)
                        .background(markupColor(pen.color), CircleShape))
                }
            }
        }
    }
}

@Composable
private fun EraserSizePicker(diameter: Int, enabled: Boolean, select: (Int) -> Unit) {
    val accent = MaterialTheme.colorScheme.error
    for (value in eraserDiameters) {
        val chosen = value == diameter
        val ink = if (chosen) accent else LocalContentColor.current
        Row(
            Modifier.fillMaxWidth().height(40.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(if (chosen) accent.copy(alpha = .13f) else Color.Transparent)
                .selectable(chosen, enabled, Role.RadioButton) { select(value) },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            Text(value.toString(), color = ink, modifier = Modifier.width(24.dp),
                style = MaterialTheme.typography.labelMedium, maxLines = 1)
            Box(Modifier.size(32.dp), contentAlignment = Alignment.Center) {
                Box(Modifier.size(value.dp * .7f).background(ink.copy(alpha = .1f), CircleShape)
                    .border(1.dp, ink, CircleShape))
            }
        }
    }
}

@Composable
private fun PenWidthPicker(width: Int, enabled: Boolean, select: (Int) -> Unit) {
    val accent = MaterialTheme.colorScheme.primary
    for (value in penWidths) {
        val chosen = value == width
        val ink = if (chosen) accent else LocalContentColor.current
        PenSample(value, ink, Modifier.fillMaxWidth().heightIn(min = 24.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(if (chosen) accent.copy(alpha = .13f) else Color.Transparent)
            .selectable(chosen, enabled, Role.RadioButton) { select(value) })
    }
}

@Composable
private fun PenSample(value: Int, ink: Color, modifier: Modifier) {
    val gap = 2.dp
    val label = MaterialTheme.typography.labelSmall
    val numberWidth = with(LocalDensity.current) { 24.sp.toDp() }
    Row(modifier.padding(horizontal = gap), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(gap, Alignment.CenterHorizontally)) {
        Text(penWidthLabel(value), modifier = Modifier.width(numberWidth), color = ink, maxLines = 1,
            style = label.copy(fontSize = 10.sp, letterSpacing = 0.sp))
        PenLineSample(value, ink, Modifier.weight(1f, fill = false).size(36.dp, 20.dp))
    }
}

@Composable
private fun PenLineSample(value: Int, ink: Color, modifier: Modifier) {
    Canvas(modifier) {
        // Both palette states use the same scale, independent of CAD display bands.
        val thickness = (value * .05f).dp.toPx()
        val inset = minOf(thickness / 2, size.width / 3)
        drawLine(ink, center.copy(x = inset), center.copy(x = size.width - inset),
            thickness, StrokeCap.Round)
    }
}
