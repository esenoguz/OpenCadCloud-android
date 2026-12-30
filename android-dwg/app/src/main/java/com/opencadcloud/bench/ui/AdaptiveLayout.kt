package com.opencadcloud.bench

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.*
import kotlinx.coroutines.flow.first
import kotlin.math.max
import kotlin.math.min

/** Design tokens, not physical pixels. Android density and user font scaling remain untouched. */
internal object AppLayoutTokens {
    const val ReferenceWidth = 412f
    const val ContentWidth = 720f
    const val DockContentFraction = .90f
    const val DockWidth = 600f
    const val MinimumTouch = 48f
    const val ActionInset = 4f
    const val MenuHeight = 64f
    const val DockExtraHeight = 6f
    const val Edge = 10f
    const val Gap = 12f
    const val Icon = 20f
    const val Label = 10f
    const val LabelLine = 14f
    const val Corner = 23f
}

internal fun layoutScale(width: Float, height: Float): Float =
    (min(width, height) / AppLayoutTokens.ReferenceWidth).coerceIn(.9f, 1.1f)

internal fun menuHeight(scale: Float, labelLineDp: Float): Float =
    max(
        AppLayoutTokens.MenuHeight * scale,
        AppLayoutTokens.Icon * scale + 2 * labelLineDp + AppLayoutTokens.Gap,
    )

internal enum class WindowLayout { Compact, Medium, Expanded }

internal fun windowLayout(width: Float, height: Float): WindowLayout = when {
    width < 600f || height < 480f -> WindowLayout.Compact
    width < 840f -> WindowLayout.Medium
    else -> WindowLayout.Expanded
}

internal data class AppLayout(
    val window: WindowLayout = WindowLayout.Compact,
    val scale: Float = 1f,
    val actionHeight: Dp = AppLayoutTokens.MenuHeight.dp,
    val minimumActionWidth: Dp = AppLayoutTokens.MinimumTouch.dp,
) {
    val edge = (AppLayoutTokens.Edge * scale).dp
    val gap = (AppLayoutTokens.Gap * scale).dp
    val dockHeight = actionHeight + (AppLayoutTokens.DockExtraHeight * scale).dp
    val dockBottom = edge
    val popupBottom = dockHeight + dockBottom + gap
    val contentBottom = popupBottom + gap
    val icon = (AppLayoutTokens.Icon * scale).dp
    val label = (AppLayoutTokens.Label * scale).sp
    val labelLine = (AppLayoutTokens.LabelLine * scale).sp
    val corner = (AppLayoutTokens.Corner * scale).dp
    val contentWidth = (if (window == WindowLayout.Expanded) 1080f else AppLayoutTokens.ContentWidth).dp
    val dialogWidth = 560.dp
    val dockWidth = AppLayoutTokens.DockWidth.dp
    val actionInset = AppLayoutTokens.ActionInset.dp
}

internal val LocalMarkupCanvas = compositionLocalOf<MutableState<Boolean>> { error("Missing layout") }

internal val LocalAppLayout = staticCompositionLocalOf { AppLayout() }

@Composable
internal fun AdaptiveAppLayout(content: @Composable () -> Unit) {
    val stableCanvas = remember { mutableStateOf(false) }
    val safe = WindowInsets.systemBars.union(WindowInsets.displayCutout)
    BoxWithConstraints(Modifier.fillMaxSize().background(androidx.compose.material3.MaterialTheme.colorScheme.background).windowInsetsPadding(safe)) {
        val density = LocalDensity.current
        val scale = layoutScale(maxWidth.value, maxHeight.value)
        val line = with(density) { (AppLayoutTokens.LabelLine * scale).sp.toDp().value }
        val measurer = rememberTextMeasurer()
        val labelWidth = measurer.measure("Dimension", TextStyle(
            fontSize = (AppLayoutTokens.Label * scale).sp, fontWeight = FontWeight.Medium,
        )).size.width
        val actionWidth = max(AppLayoutTokens.MinimumTouch, with(density) { labelWidth.toDp().value } + AppLayoutTokens.ActionInset * 2)
        val window = windowLayout(maxWidth.value, maxHeight.value)
        val layout = remember(window, scale, line, actionWidth) { AppLayout(window, scale, menuHeight(scale, line).dp, actionWidth.dp) }
        // Keyboard visibility changes usable content, not the design scale.
        // Keep Vulkan at a constant size while the inline editor moves its own toolbar.
        // Keep the same surface bounds until the keyboard's last animation frame.
        // The inline editor leaves composition before Android finishes hiding the IME.
        var finishingNote by remember { mutableStateOf(false) }
        val editingNote = stableCanvas.value
        val ime = WindowInsets.ime
        LaunchedEffect(editingNote, density) {
            finishingNote = editingNote || finishingNote
            if (!editingNote && finishingNote) {
                snapshotFlow { ime.getBottom(density) }.first { it == 0 }
                finishingNote = false
            }
        }
        Box(Modifier.fillMaxSize().then(if (editingNote || finishingNote) Modifier else Modifier.imePadding())) {
            CompositionLocalProvider(LocalMarkupCanvas provides stableCanvas, LocalAppLayout provides layout, content = content)
        }
    }
}
