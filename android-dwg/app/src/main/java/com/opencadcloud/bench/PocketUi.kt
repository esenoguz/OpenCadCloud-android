package com.opencadcloud.bench

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// Share a static grain tile across panels without sampling the Vulkan surface.
private val frostGrain by lazy {
    val random = kotlin.random.Random(731)
    val pixels = IntArray(96 * 96) {
        val alpha = random.nextInt(14)
        (alpha shl 24) or if (random.nextBoolean()) 0xffffff else 0
    }
    android.graphics.Bitmap.createBitmap(pixels, 96, 96, android.graphics.Bitmap.Config.ARGB_8888)
        .asImageBitmap()
}

private val Pill = RoundedCornerShape(28.dp)

@Composable
internal fun Glass(
    modifier: Modifier = Modifier,
    shape: RoundedCornerShape = Pill,
    content: @Composable () -> Unit,
) {
    val light = MaterialTheme.colorScheme.background.luminance() > .5f
    val fog = if (light)
        listOf(Color(0xF5FAFDFF), Color(0xE8EAF2FA), Color(0xEFF4F8FC))
    else
        listOf(Color(0xEF465869), Color(0xE4334354), Color(0xED293746))
    val edge = if (light)
        listOf(Color.White, Color(0x60869BB4), Color(0x8095ADC2))
    else
        listOf(Color(0xA6E3F3FF), Color(0x428FAAC0), Color(0x597F9BB6))
    Box(
        modifier
            .shadow(9.dp, shape, clip = false)
            .clip(shape)
            .border(1.dp, Brush.verticalGradient(edge), shape)
            .drawWithCache {
                val base = Brush.verticalGradient(fog)
                val haze = Brush.linearGradient(
                    listOf(Color(0x18FFFFFF), Color.Transparent, Color(0x117FCFFF)),
                    end = Offset(size.width, size.height),
                )
                val grain = ShaderBrush(ImageShader(frostGrain, TileMode.Repeated, TileMode.Repeated))
                onDrawBehind {
                    drawRect(base)
                    drawRect(haze)
                    drawRect(grain)
                }
            }
    ) {
        content()
    }
}

// Small vector glyphs keep the same visual weight as the approved browser mockup.
@Composable
internal fun Glyph(kind: String, color: Color = LocalContentColor.current) {
    val Base = MaterialTheme.colorScheme.background
    Canvas(Modifier.size(LocalAppLayout.current.icon)) {
        val s = size.width / 24f
        fun line(x: Float, y: Float, a: Float, b: Float) {
            drawLine(color, Offset(x * s, y * s), Offset(a * s, b * s), 1.6f * s, StrokeCap.Round)
        }
        fun path(vararg points: Float, close: Boolean = false) {
            val p = Path()
            p.moveTo(points[0] * s, points[1] * s)
            for (i in 2 until points.size step 2) p.lineTo(points[i] * s, points[i + 1] * s)
            if (close) p.close()
            drawPath(
                p,
                color,
                style = Stroke(1.6f * s, cap = StrokeCap.Round, join = StrokeJoin.Round),
            )
        }
        when (kind) {
            "line" -> {
                line(4f, 20f, 20f, 4f)
                drawCircle(color, 2f * s, Offset(4f * s, 20f * s))
                drawCircle(color, 2f * s, Offset(20f * s, 4f * s))
            }
            "polyline" -> {
                path(3f, 18f, 9f, 5f, 15f, 17f, 21f, 7f)
                for ((x, y) in listOf(3f to 18f, 9f to 5f, 15f to 17f, 21f to 7f)) drawCircle(
                    color,
                    2f * s,
                    Offset(x * s, y * s),
                )
            }
            "linearDimension" -> {
                line(4f, 3f, 4f, 21f)
                line(20f, 3f, 20f, 21f)
                line(4f, 9f, 20f, 9f)
                path(7f, 6f, 4f, 9f, 7f, 12f)
                path(17f, 6f, 20f, 9f, 17f, 12f)
            }
            "alignedDimension" -> {
                line(3f, 14f, 10f, 21f)
                line(14f, 3f, 21f, 10f)
                line(6f, 17f, 17f, 6f)
                path(6f, 13f, 6f, 17f, 10f, 17f)
                path(13f, 6f, 17f, 6f, 17f, 10f)
            }
            "mtext" -> {
                path(4f, 7f, 4f, 4f, 20f, 4f, 20f, 7f)
                line(12f, 4f, 12f, 17f)
                line(8f, 17f, 16f, 17f)
                line(4f, 21f, 20f, 21f)
            }
            "history" -> {
                drawCircle(color, 8f * s, Offset(12f * s, 12f * s), style = Stroke(1.6f * s))
                path(12f, 7f, 12f, 12f, 16f, 14f)
            }
            "undo" -> {
                path(8f, 4f, 3f, 9f, 8f, 14f)
                val curve =
                    Path().apply {
                        moveTo(3f * s, 9f * s)
                        cubicTo(22f * s, 3f * s, 25f * s, 21f * s, 11f * s, 20f * s)
                    }
                drawPath(curve, color, style = Stroke(1.6f * s, cap = StrokeCap.Round))
            }

            "edit" -> {
                path(4f, 16f, 16f, 4f, 20f, 8f, 8f, 20f, 4f, 20f, close = true)
                line(13f, 7f, 17f, 11f)
            }
            "trash" -> {
                line(4f, 6f, 20f, 6f)
                path(8f, 6f, 8f, 3f, 16f, 3f, 16f, 6f)
                path(6f, 6f, 7f, 21f, 17f, 21f, 18f, 6f)
                line(10f, 10f, 10f, 17f)
                line(14f, 10f, 14f, 17f)
            }
            "home" -> {
                path(2f, 11f, 12f, 2f, 22f, 11f)
                path(5f, 9f, 5f, 22f, 19f, 22f, 19f, 9f)
                line(12f, 12f, 12f, 19f)
                line(8.5f, 15.5f, 15.5f, 15.5f)
            }
            "palette" -> {
                drawCircle(color, 9 * s, Offset(12 * s, 12 * s), style = Stroke(1.6f * s))
                for (p in
                    listOf(
                        Offset(7 * s, 10 * s),
                        Offset(11 * s, 6 * s),
                        Offset(17 * s, 9 * s),
                        Offset(17 * s, 15 * s),
                    )) drawCircle(color, 1.5f * s, p)
            }
            "flag" -> {
                line(5f, 3f, 5f, 22f)
                path(5f, 4f, 12f, 3f, 17f, 6f, 22f, 5f, 22f, 15f, 17f, 16f, 12f, 13f, 5f, 14f)
            }
            "photo" -> {
                path(20f, 13f, 20f, 21f, 3f, 21f, 3f, 4f, 12f, 4f)
                drawCircle(color, 1.7f * s, Offset(8 * s, 9 * s), style = Stroke(1.6f * s))
                path(3f, 18f, 8f, 13f, 12f, 17f, 15f, 14f, 20f, 19f)
                line(18f, 2f, 18f, 10f)
                line(14f, 6f, 22f, 6f)
            }
            "attach" -> {
                val p = Path()
                p.moveTo(21 * s, 11 * s)
                p.lineTo(12 * s, 20 * s)
                p.cubicTo(6 * s, 26 * s, -2 * s, 18 * s, 4 * s, 12 * s)
                p.lineTo(13 * s, 3 * s)
                p.cubicTo(18 * s, -2 * s, 24 * s, 4 * s, 19 * s, 9 * s)
                p.lineTo(10 * s, 18 * s)
                p.cubicTo(7 * s, 21 * s, 3 * s, 17 * s, 6 * s, 14 * s)
                p.lineTo(15 * s, 5 * s)
                drawPath(p, color, style = Stroke(1.6f * s, cap = StrokeCap.Round))
            }
            "link" -> {
                val p = Path()
                p.moveTo(10 * s, 7 * s)
                p.lineTo(13 * s, 4 * s)
                p.cubicTo(19 * s, -2 * s, 26 * s, 5 * s, 20 * s, 11 * s)
                p.lineTo(17 * s, 14 * s)
                p.moveTo(7 * s, 10 * s)
                p.lineTo(4 * s, 13 * s)
                p.cubicTo(-2 * s, 19 * s, 5 * s, 26 * s, 11 * s, 20 * s)
                p.lineTo(14 * s, 17 * s)
                drawPath(p, color, style = Stroke(1.6f * s, cap = StrokeCap.Round))
                line(8f, 16f, 16f, 8f)
            }
            "share" -> {
                path(8f, 12f, 17f, 6f)
                path(8f, 12f, 17f, 18f)
                drawCircle(color, 3 * s, Offset(6 * s, 12 * s), style = Stroke(1.6f * s))
                drawCircle(color, 3 * s, Offset(19 * s, 5 * s), style = Stroke(1.6f * s))
                drawCircle(color, 3 * s, Offset(19 * s, 19 * s), style = Stroke(1.6f * s))
            }
            "logout" -> {
                path(10f, 3f, 4f, 3f, 4f, 21f, 10f, 21f)
                line(9f, 12f, 22f, 12f)
                path(17f, 7f, 22f, 12f, 17f, 17f)
            }
            "save" -> {
                path(3f, 3f, 17f, 3f, 21f, 7f, 21f, 21f, 3f, 21f, close = true)
                path(7f, 3f, 7f, 9f, 16f, 9f, 16f, 3f)
                path(7f, 21f, 7f, 14f, 17f, 14f, 17f, 21f)
            }
            "up" -> {
                path(5f, 12f, 12f, 5f, 19f, 12f)
                line(12f, 5f, 12f, 21f)
            }
            "down" -> path(6f, 9f, 12f, 15f, 18f, 9f)
            "refresh" -> {
                drawArc(
                    color,
                    35f,
                    290f,
                    false,
                    topLeft = Offset(4 * s, 4 * s),
                    size = androidx.compose.ui.geometry.Size(16 * s, 16 * s),
                    style = Stroke(1.6f * s),
                )
                path(21f, 3f, 21f, 9f, 15f, 9f)
            }
            "menu" -> {
                line(4f, 5f, 20f, 5f)
                line(4f, 12f, 20f, 12f)
                line(4f, 19f, 20f, 19f)
            }
            "back" -> {
                path(14f, 5f, 7f, 12f, 14f, 19f)
                line(7f, 12f, 21f, 12f)
            }
            "measure" -> {
                path(3f, 7f, 7f, 3f, 21f, 17f, 17f, 21f, 3f, 7f)
                for (i in 0..3) line(8f + i * 3, 6f + i * 3, 6f + i * 3, 8f + i * 3)
            }
            "area" -> {
                val p = Path()
                p.moveTo(5 * s, 19 * s)
                p.lineTo(10 * s, 4 * s)
                p.lineTo(21 * s, 17 * s)
                p.close()
                drawPath(p, color.copy(alpha = .12f))
                drawPath(
                    p,
                    color,
                    style =
                        Stroke(
                            1.5f * s,
                            cap = StrokeCap.Round,
                            pathEffect = PathEffect.dashPathEffect(floatArrayOf(2.5f * s, 2.5f * s)),
                        ),
                )
                listOf(Offset(5 * s, 19 * s), Offset(10 * s, 4 * s), Offset(21 * s, 17 * s))
                    .forEach { drawCircle(color, 1.8f * s, it) }
            }
            "files" -> {
                val p = Path()
                p.moveTo(6 * s, 14 * s)
                p.lineTo(7.5f * s, 11.1f * s)
                p.quadraticBezierTo(8 * s, 10 * s, 9.2f * s, 10 * s)
                p.lineTo(20 * s, 10 * s)
                p.quadraticBezierTo(22.6f * s, 10 * s, 21.9f * s, 12.6f * s)
                p.lineTo(20.4f * s, 18.6f * s)
                p.quadraticBezierTo(20 * s, 20 * s, 18.5f * s, 20 * s)
                p.lineTo(4 * s, 20 * s)
                p.quadraticBezierTo(2 * s, 20 * s, 2 * s, 18 * s)
                p.lineTo(2 * s, 5 * s)
                p.quadraticBezierTo(2 * s, 3 * s, 4 * s, 3 * s)
                p.lineTo(7.9f * s, 3 * s)
                p.quadraticBezierTo(9 * s, 3 * s, 9.6f * s, 3.9f * s)
                p.lineTo(10.4f * s, 5.1f * s)
                p.quadraticBezierTo(11 * s, 6 * s, 12.1f * s, 6 * s)
                p.lineTo(18 * s, 6 * s)
                p.quadraticBezierTo(20 * s, 6 * s, 20 * s, 8 * s)
                p.lineTo(20 * s, 10 * s)
                drawPath(
                    p,
                    color,
                    style = Stroke(1.6f * s, cap = StrokeCap.Round, join = StrokeJoin.Round),
                )
            }
            "cloud" -> {
                val p = Path()
                p.moveTo(6 * s, 19 * s)
                p.cubicTo(0f, 19 * s, 0f, 10 * s, 6 * s, 10 * s)
                p.cubicTo(6 * s, 1 * s, 19 * s, 1 * s, 19 * s, 10 * s)
                p.cubicTo(25 * s, 10 * s, 25 * s, 19 * s, 19 * s, 19 * s)
                p.close()
                drawPath(
                    p,
                    color,
                    style = Stroke(1.7f * s, cap = StrokeCap.Round, join = StrokeJoin.Round),
                )
            }
            "mark" -> {
                path(3f, 17f, 17f, 3f, 21f, 7f, 7f, 21f, 3f, 21f, close = true)
                line(5f, 3f, 21f, 19f)
                line(3f, 5f, 19f, 21f)
            }
            "download" -> {
                path(3f, 15f, 3f, 21f, 21f, 21f, 21f, 15f)
                line(12f, 2f, 12f, 16f)
                path(6f, 10f, 12f, 16f, 18f, 10f)
            }
            "check" -> path(4f, 12f, 9f, 17f, 20f, 6f)
            "close" -> {
                line(5f, 5f, 19f, 19f)
                line(19f, 5f, 5f, 19f)
            }
            "pin" -> {
                drawCircle(color, 8 * s, Offset(12 * s, 10 * s), style = Stroke(1.6f * s))
                drawCircle(color, 2.5f * s, Offset(12 * s, 10 * s), style = Stroke(1.6f * s))
                path(6f, 16f, 12f, 23f, 18f, 16f)
            }
            "issues" -> {
                for (i in 0..2) {
                    val y = 5f + i * 7f
                    drawCircle(color, 1.6f * s, Offset(3.5f * s, y * s))
                    line(9f, y, 22f, y)
                }
            }
            "tasks" -> {
                for (i in 0..2) {
                    path(2f, 5f + i * 7, 4f, 7f + i * 7, 7f, 3f + i * 7)
                    line(11f, 5f + i * 7, 22f, 5f + i * 7)
                }
            }
            "building" -> {
                path(3f, 22f, 3f, 9f, 8f, 9f, 8f, 3f, 18f, 3f, 18f, 8f, 22f, 8f, 22f, 22f, 3f, 22f)
                line(8f, 9f, 8f, 22f)
                line(18f, 8f, 18f, 22f)
                for (y in listOf(7f, 11f, 15f)) line(11f, y, 14f, y)
                path(11f, 22f, 11f, 18f, 14f, 18f, 14f, 22f)
            }
            "settings" -> {
                for (i in 0..2) {
                    line(2f, 5f + i * 7, 22f, 5f + i * 7)
                    drawCircle(
                        Base,
                        2.5f * s,
                        Offset((if (i == 1) 16f else 7f) * s, (5f + i * 7) * s),
                    )
                    drawCircle(
                        color,
                        2.5f * s,
                        Offset((if (i == 1) 16f else 7f) * s, (5f + i * 7) * s),
                        style = Stroke(1.5f * s),
                    )
                }
            }
            "next" -> path(9f, 5f, 16f, 12f, 9f, 19f)
            else -> path(4f, 2f, 15f, 2f, 21f, 8f, 21f, 22f, 4f, 22f, close = true)
        }
    }
}

/** Shared icon-over-label content for every bottom action. */
@Composable
internal fun DockLabel(icon: String, label: String, color: Color = LocalContentColor.current) {
    val layout = LocalAppLayout.current
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Glyph(icon, color)
        Spacer(Modifier.height(4.dp))
        Text(
            ui(label),
            color = color,
            fontSize = layout.label,
            lineHeight = layout.labelLine,
            fontWeight = FontWeight.Medium,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            maxLines = 2,
        )
    }
}

@Composable
internal fun DockButton(
    icon: String,
    label: String,
    selected: Boolean = false,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    action: () -> Unit,
) {
    val Ink = MaterialTheme.colorScheme.onBackground
    val Accent = MaterialTheme.colorScheme.primary
    val interaction =
        remember(icon, label) { androidx.compose.foundation.interaction.MutableInteractionSource() }
    val layout = LocalAppLayout.current
    Column(
        modifier
            .then(LocalDockSlotWidth.current?.let { Modifier.width(it) } ?: Modifier)
            .height(layout.actionHeight)
            .widthIn(min = 48.dp)
            .clip(Pill)
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                role = androidx.compose.ui.semantics.Role.Button,
                onClick = action,
            )
            .semantics {
                contentDescription = label
                this.selected = selected
            },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        val color = (if (selected) Accent else Ink).copy(alpha = if (enabled) 1f else .38f)
        DockLabel(icon, label, color)
    }
}

@Composable
internal fun Entry(
    title: String,
    sub: String,
    icon: String,
    trailing: @Composable () -> Unit = { Glyph("next") },
    action: () -> Unit,
) {
    val Accent = MaterialTheme.colorScheme.primary
    val Muted = MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        Modifier.fillMaxWidth()
            .heightIn(min = 57.dp)
            .clickable(onClick = action)
            .padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Glyph(icon, Accent)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 14.sp)
            if (sub.isNotEmpty())
                Text(sub, color = Muted, fontSize = 11.sp, modifier = Modifier.padding(top = 4.dp))
        }
        trailing()
    }
}

// Keep display lists alive across empty-home transitions. Alpha alone would still allow taps.
@Composable
private fun BoxScope.RetainedPanel(
    visible: () -> Boolean,
    retain: Boolean = true,
    content: @Composable BoxScope.() -> Unit,
) {
    if (!retain) {
        content()
        return
    }
    Box(
        Modifier.fillMaxSize().focusProperties { canFocus = visible() }.graphicsLayer {
            val shown = visible()
            translationX = if (shown) 0f else size.width * 2f
            alpha = if (shown) 1f else 0f
        },
        content = content,
    )
}

@Composable
private fun NavigationBackHandler(enabled: () -> Boolean, onBack: () -> Unit) {
    BackHandler(enabled(), onBack)
}

@Composable
private fun BoxScope.DockPanels(
    page: String,
    retain: Boolean,
    menuVisible: () -> Boolean,
    content: @Composable BoxScope.(String) -> Unit,
) {
    if (retain) {
        RetainedPanel({ !menuVisible() }) { content("viewer") }
        RetainedPanel(menuVisible) { content("hub") }
    } else {
        content(page)
    }
}

@Composable
internal fun PocketUi(
    filename: String,
    status: String,
    busy: Boolean,
    quietReload: Boolean = false,
    viewerRequest: Int,
    loaded: Boolean,
    draftBinding: DraftBinding?,
    recentFiles: List<LocalDrawing>,
    onClearRecent: () -> Unit,
    savedFiles: List<LocalDrawing>,
    saving: Boolean,
    localMessage: String,
    onMessageConsumed: () -> Unit,
    onFileInfo: ((Result<List<Pair<String, String>>>) -> Unit) -> Unit,
    onSaveLocal: () -> Unit,
    onQueueCloud: (CloudDestination?) -> Unit,
    onCloudDestination: ((Result<CloudDestination?>) -> Unit) -> Unit,
    onShareLocal: () -> Unit,
    onShareLink: () -> Unit,
    onPinShortcut: () -> Unit,
    onCloseDrawing: () -> Unit,
    onLocalOpen: (LocalDrawing) -> Unit,
    modelScale: Double,
    unitCode: Int,
    light: Boolean,
    onTheme: (Boolean) -> Unit,
    createView: () -> DrawingView,
    onDocumentOpen: (android.net.Uri, String) -> Unit,
    onOpen: () -> Unit,
    onReport: () -> Unit,
    onCloudOpen: (android.net.Uri, String) -> Unit,
    onDraftSave: (DraftCommand, (String?) -> Unit) -> Unit,
    onDraftList: ((Result<List<DraftEntry>>) -> Unit) -> Unit,
    onMarkupSave: (MeasurePoint, MeasurePoint, String, Int, (String?) -> Unit) -> Unit,
    onMarkupBatchSave: (List<MarkupDraft>, (String?) -> Unit) -> Unit,
    onMarkupClose: () -> Unit,
    onMarkupList: ((Result<List<MarkupEntry>>) -> Unit) -> Unit,
    onMarkupChange:
        (MarkupEntry, MeasurePoint?, MeasurePoint?, String, Int, Boolean, (String?) -> Unit) -> Unit,
) {
    val Ink = MaterialTheme.colorScheme.onBackground
    val Accent = MaterialTheme.colorScheme.primary
    val Base = MaterialTheme.colorScheme.background
    val Muted = MaterialTheme.colorScheme.onSurfaceVariant
    val Edge = MaterialTheme.colorScheme.outline
    var viewer by remember { mutableStateOf<DrawingView?>(null) }
    var route by rememberSaveable { mutableStateOf("viewer") }
    // Once visited, switch the two empty-home panels through layer properties, not screen composition.
    val canRetain = !loaded && !busy && recentFiles.isEmpty() && status == "DWG seçerek başlayın"
    val basePage by remember(canRetain) {
        derivedStateOf(structuralEqualityPolicy()) {
            if (canRetain && route == "hub") "viewer" else route
        }
    }
    var history by rememberSaveable { mutableStateOf(listOf<String>()) }
    val layout = LocalAppLayout.current
    val scope = rememberCoroutineScope()
    val context = androidx.compose.ui.platform.LocalContext.current
    val filesLocation = rememberFilesLocation()
    val linkedFolders = rememberLinkedFolders { filesLocation.folders = emptyList() }
    val libraryPrefs = remember { context.getSharedPreferences("browser-scroll", android.content.Context.MODE_PRIVATE) }
    var libraryTab by rememberSaveable {
        mutableStateOf(LibraryTab.entries.firstOrNull { it.name == libraryPrefs.getString("last-tab", null) }
            ?: LibraryTab.RECENT)
    }
    val localTab = if (libraryTab == LibraryTab.CLOUD) LibraryTab.RECENT else libraryTab

    val gateway = remember {
        GatewayState(
            scope,
            context.cacheDir,
            context.getSharedPreferences("cloud-navigation", android.content.Context.MODE_PRIVATE),
            CloudSessionStore(context.applicationContext),
            context.applicationContext,
        )
    }
    val cloudTab = basePage == "libraryCloud"
    val page = when {
        cloudTab -> if (gateway.user.isEmpty()) "connect" else "cloud"
        basePage == "trackingLogin" -> "connect"
        else -> basePage
    }
    val showFolderAction = libraryTab == LibraryTab.FILES && (!loaded || page == "files")
    val currentIdentity by rememberUpdatedState("${gateway.client?.accountId}:${draftBinding?.uri}")
    var uploadPicker by remember(draftBinding?.uri, gateway.client) { mutableStateOf(false) }
    var uploadError by remember { mutableStateOf<String?>(null) }
    var resolvingUpload by remember { mutableStateOf(false) }
    val onUploadCloud: () -> Unit = {
        if (gateway.client == null) uploadError = ui("Buluta kaydetmek için önce giriş yapın.")
        else if (!resolvingUpload) {
            resolvingUpload = true
            val requestedIdentity = currentIdentity
            onCloudDestination { result ->
                resolvingUpload = false
                if (currentIdentity != requestedIdentity) return@onCloudDestination
                result.fold(
                    { destination ->
                        if (destination != null) onQueueCloud(destination) else uploadPicker = true
                    },
                    { uploadError = it.message ?: ui("Bulut bağlantısı okunamadı.") },
                )
            }
        }
    }
    if (uploadPicker)
        CloudDestinationPicker(
            gateway.client,
            filename,
            onDismiss = { uploadPicker = false },
            onSelect = {
                uploadPicker = false
                onQueueCloud(it)
            },
        )
    uploadError?.let { message ->
        AlertDialog(
            onDismissRequest = { uploadError = null },
            title = { Text(ui("Buluta kaydet")) },
            text = { Text(uiMessage(message)) },
            confirmButton = { TextButton(onClick = { uploadError = null }) { Text(ui("Tamam")) } },
        )
    }
    LaunchedEffect(gateway) { gateway.restore() }
    LaunchedEffect(loaded, draftBinding?.uri, gateway.client) {
        while (true) {
            val destination =
                if (loaded && draftBinding != null)
                    withContext(Dispatchers.IO) {
                        DrawingSync(context.applicationContext)
                            .destination(android.net.Uri.parse(draftBinding.uri))
                    }
                else null
            val project =
                destination?.let { d ->
                    gateway.projects.firstOrNull { it.id == d.project }
                        ?: CloudProject(d.project, d.project)
                }
                ?: if (gateway.client != null) CloudProject("personal", ui("Kişisel Alan")) else null
            if (gateway.drawingProject?.id != project?.id) {
                gateway.bindDrawingProject(project)
            }
            delay(1500)
        }
    }

    LaunchedEffect(page, gateway.user) { if (page == "cloud") gateway.ensureProject() }
    var projectPicker by remember { mutableStateOf(false) }
    if (projectPicker) ProjectPicker(gateway) { projectPicker = false }
    val drawingPrefs = remember {
        context.getSharedPreferences("drawing-display", android.content.Context.MODE_PRIVATE)
    }
    var drawingBackground by remember {
        mutableStateOf(drawingPrefs.getString("background", DEFAULT_DRAWING_BACKGROUND) ?: DEFAULT_DRAWING_BACKGROUND)
    }
    var backgroundDialog by remember { mutableStateOf(false) }
    LaunchedEffect(viewer, drawingBackground) {
        viewer?.setDrawingBackground(
            if (drawingBackground == "theme") null
            else android.graphics.Color.parseColor(drawingBackground)
        )
    }

    var tool by rememberSaveable { mutableStateOf("") }
    var pendingShareSave by
        remember(draftBinding?.uri, gateway.client) {
            mutableStateOf<(((String?) -> Unit) -> Unit)?>(null)
        }
    var shareAfterSave by
        remember(draftBinding?.uri, gateway.client) { mutableStateOf<(() -> Unit)?>(null) }
    var shareSaveError by remember(filename) { mutableStateOf<String?>(null) }
    var actionIsShare by remember { mutableStateOf(true) }
    fun requestShare(action: () -> Unit, sharing: Boolean = true) {
        actionIsShare = sharing
        if (pendingShareSave == null) action()
        else {
            shareSaveError = null
            shareAfterSave = action
        }
    }
    if (shareAfterSave != null)
        AlertDialog(
            onDismissRequest = { if (!saving) shareAfterSave = null },
            title = { Text(ui("Kaydedilmemiş değişiklikler var")) },
            text = {
                Text(
                    shareSaveError?.let(::uiMessage)
                        ?: if (actionIsShare) ui("Paylaşmadan önce değişiklikler kaydedilsin mi?")
                        else ui("Kaydedilmemiş değişiklikler var")
                )
            },
            confirmButton = {
                TextButton(
                    enabled = !saving && !busy,
                    onClick = {
                        val action = shareAfterSave
                        pendingShareSave?.invoke { problem ->
                            if (problem == null) {
                                pendingShareSave = null
                                shareAfterSave = null
                                action?.invoke()
                            } else shareSaveError = problem
                        }
                    },
                ) {
                    Text(if (actionIsShare) ui("Kaydet ve paylaş") else ui("Kaydet"))
                }
            },
            dismissButton = {
                TextButton(enabled = !saving, onClick = { shareAfterSave = null }) {
                    Text(ui("Vazgeç"))
                }
            },
        )

    LaunchedEffect(page) { if (page != "viewer" && tool == "fileActions") tool = "" }
    val popup = tool == "markup"
    var points by remember { mutableStateOf(listOf<Offset>()) }
    var message by remember { mutableStateOf("") }
    var draftKind by rememberSaveable { mutableStateOf("Issue") }
    val draftSaver =
        androidx.compose.runtime.saveable.listSaver<
            androidx.compose.runtime.snapshots.SnapshotStateMap<String, String>,
            String,
        >(
            save = { draft -> draft.entries.flatMap { listOf(it.key, it.value) } },
            restore = { values -> values.chunked(2).map { it[0] to it[1] }.toMutableStateMap() },
        )
    val issueDraft = rememberRecordDraft("${gateway.client?.accountId}:${draftBinding?.uri}:issue")
    val taskDraft = rememberRecordDraft("${gateway.client?.accountId}:${draftBinding?.uri}:task")
    val noteDraft = rememberSaveable(saver = draftSaver) { mutableStateMapOf<String, String>() }
    val recordDraft =
        when (draftKind) {
            "Görev" -> taskDraft
            "Not" -> noteDraft
            else -> issueDraft
        }
    val attachmentCount = recordDraft["_attachmentUris"].orEmpty().lineSequence().count { it.isNotBlank() }
    val attachmentChoices = gateway.recordChoices?.takeIf {
        draftKind != "Not" && it.project == recordDraft["_project"]
    }
    val tooManyAttachments = attachmentChoices?.acceptsAttachments(attachmentCount) == false
    val outbox = remember { RecordOutbox(context.applicationContext) }
    val allRecords by outbox.rows.collectAsState()
    val recordsReady by outbox.ready.collectAsState()
    var selectedRecordId by rememberSaveable { mutableStateOf("") }
    var editingRecordId by rememberSaveable { mutableStateOf<String?>(null) }
    var recordSaving by remember { mutableStateOf(false) }
    var recordError by remember { mutableStateOf("") }
    val trackingSpace = gateway.drawingProject?.id ?: "personal"
    var serverRecords by
        remember(gateway.client, gateway.drawingProject?.id) {
            mutableStateOf<List<LocalRecord>>(emptyList())
        }
    val syncedRecordSnapshot = allRecords.filter { it.phase == "synced" }
    var serverRecordsLoaded by
        remember(gateway.client, gateway.drawingProject?.id, page, syncedRecordSnapshot) {
            mutableStateOf(false)
        }
    val localRecords =
        allRecords.filter {
            (it.owner.isEmpty() || it.owner == gateway.client?.accountId) &&
                (it.kind == "Not" ||
                    it.project == trackingSpace ||
                    (it.project.isBlank() && it.fields["_drawing"] == draftBinding?.uri))
        }
    val records = RecordWorkflow.merge(localRecords, serverRecords, serverRecordsLoaded)
    LaunchedEffect(page, gateway.client, gateway.drawingProject?.id, syncedRecordSnapshot) {
        if (page == "issues" || page == "tasks") {
            val client = gateway.client
            if (client != null) {
                try {
                    recordError = ""
                    val kind = if (page == "tasks") "Görev" else "Issue"
                    val rows = withContext(Dispatchers.IO) { client.listRecords(kind, trackingSpace) }
                    serverRecords = serverRecords.filter { it.kind != kind } + rows
                    serverRecordsLoaded = true
                } catch (e: Exception) {
                    recordError = e.message.orEmpty()
                }
            }
        }
    }
    val selectedRecord = records.find { it.id == selectedRecordId }
    LaunchedEffect(outbox) {
        try {
            outbox.load()
        } catch (e: Exception) {
            recordError = ui("Kayıtlar okunamadı: {{p0}}", e.message)
        }
    }
    LaunchedEffect(gateway.client, recordsReady) {
        val client = gateway.client
        if (client != null && recordsReady)
            while (true) {
                outbox.sync(client)
                delay(15000)
            }
    }

    var attachmentMenu by remember { mutableStateOf(false) }
    var cameraPath by rememberSaveable { mutableStateOf("") }
    var attachmentIdentity by rememberSaveable { mutableStateOf("") }
    var attachmentKind by rememberSaveable { mutableStateOf("Issue") }
    fun attachmentDraft() =
        when (attachmentKind) {
            "Görev" -> taskDraft
            "Not" -> noteDraft
            else -> issueDraft
        }
    fun addAttachment(name: String, uri: String) {
        if (attachmentIdentity != currentIdentity) {
            message = ui("Oturum veya çizim değişti. Eki yeniden seçin.")
            return
        }
        val draft = attachmentDraft()
        draft["Ekler"] =
            listOfNotNull(draft["Ekler"]?.takeIf { it.isNotEmpty() }, name).joinToString("\n")
        draft["_attachmentUris"] =
            listOfNotNull(draft["_attachmentUris"]?.takeIf { it.isNotEmpty() }, uri)
                .joinToString("\n")
    }
    val camera =
        androidx.activity.compose.rememberLauncherForActivityResult(
            androidx.activity.result.contract.ActivityResultContracts.TakePicture()
        ) { ok ->
            if (cameraPath.isNotEmpty()) {
                val file = java.io.File(cameraPath)
                if (ok && file.length() > 0)
                    addAttachment(
                        file.name,
                        androidx.core.content.FileProvider.getUriForFile(
                                context,
                                "${context.packageName}.files",
                                file,
                            )
                            .toString(),
                    )
                else file.delete()
                cameraPath = ""
            }
        }
    val attachments =
        androidx.activity.compose.rememberLauncherForActivityResult(
            androidx.activity.result.contract.ActivityResultContracts.OpenMultipleDocuments()
        ) { uris ->
            uris.forEach { uri ->
                runCatching {
                    context.contentResolver.takePersistableUriPermission(
                        uri,
                        android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION,
                    )
                }
                val name =
                    context.contentResolver
                        .query(
                            uri,
                            arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),
                            null,
                            null,
                            null,
                        )
                        ?.use { c -> if (c.moveToFirst()) c.getString(0) else ui("Ek") } ?: ui("Ek")
                addAttachment(name, uri.toString())
            }
        }
    if (attachmentMenu)
        AlertDialog(
            containerColor = MaterialTheme.colorScheme.background,
            shape = RoundedCornerShape(24.dp),
            onDismissRequest = { attachmentMenu = false },
            title = {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(ui("Foto / dosya ekle"), modifier = Modifier.weight(1f))
                    IconButton(
                        onClick = { attachmentMenu = false },
                        modifier = Modifier.semantics { contentDescription = ui("Kapat") },
                    ) {
                        Glyph("close")
                    }
                }
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(
                        modifier = Modifier.fillMaxWidth().height(50.dp),
                        onClick = {
                            attachmentMenu = false
                            attachmentIdentity = currentIdentity
                            attachmentKind = draftKind
                            val dir =
                                java.io.File(context.filesDir, "attachments").apply { mkdirs() }
                            val file = java.io.File.createTempFile("Foto-", ".jpg", dir)
                            cameraPath = file.absolutePath
                            try {
                                camera.launch(
                                    androidx.core.content.FileProvider.getUriForFile(
                                        context,
                                        "${context.packageName}.files",
                                        file,
                                    )
                                )
                            } catch (e: Exception) {
                                file.delete()
                                cameraPath = ""
                                message = ui("Kamera açılamadı. Cihazdan dosya seçebilirsiniz.")
                            }
                        },
                    ) {
                        Glyph("photo")
                        Spacer(Modifier.width(10.dp))
                        Text(ui("Kamera ile çek"))
                    }
                    OutlinedButton(
                        modifier = Modifier.fillMaxWidth().height(50.dp),
                        onClick = {
                            attachmentMenu = false
                            attachmentIdentity = currentIdentity
                            attachmentKind = draftKind
                            attachments.launch(arrayOf("*/*"))
                        },
                    ) {
                        Glyph("attach")
                        Spacer(Modifier.width(10.dp))
                        Text(ui("Cihazdan seç"))
                    }
                }
            },
            confirmButton = {},
        )

    var wifiOnly by remember { mutableStateOf(SyncNetworkPolicy.wifiOnly(context)) }
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(localMessage, message) {
        val text = localMessage.ifEmpty { message }
        if (text.isNotEmpty()) {
            if (localMessage.isNotEmpty()) onMessageConsumed()
            message = ""
            scope.launch {
                snackbar.currentSnackbarData?.dismiss()
                snackbar.showSnackbar(
                    uiMessage(text),
                    withDismissAction = true,
                    duration = SnackbarDuration.Short,
                )
            }
        }
    }
    var menuVisited by remember(canRetain, page) { mutableStateOf(route == "hub") }
    val retainMenu = canRetain && page == "viewer" && menuVisited
    fun navigate(next: String) {
        if (recordSaving) return
        if (route != next) {
            if (next == "hub") menuVisited = true
            history = history + route
            route = next
        }
        tool = ""
        points = emptyList()
    }
    fun rememberLibraryTab(tab: LibraryTab) {
        libraryTab = tab
        libraryPrefs.edit().putString("last-tab", tab.name).apply()
    }
    fun openLibrary() {
        navigate(if (libraryTab == LibraryTab.CLOUD) "libraryCloud" else "files")
    }
    fun selectLibraryTab(tab: LibraryTab) {
        rememberLibraryTab(tab)
        tool = ""
        if (tab == LibraryTab.CLOUD) route = "libraryCloud"
        else {
            route = if (loaded) "files" else "viewer"
        }
    }
    @Composable
    fun DrawingLibraryPanel() {
        DrawingTabs(recentFiles, localTab, ::selectLibraryTab, linkedFolders, filesLocation,
            openFile = { if (!busy && !saving) onOpen() },
            onDocumentOpen = { uri, name ->
                if (!busy && !saving) {
                    rememberLibraryTab(LibraryTab.FILES)
                    navigate("viewer")
                    onDocumentOpen(uri, name)
                }
            },
            onOpen = { file ->
                if (!busy && !saving) {
                    rememberLibraryTab(localTab)
                    navigate("viewer")
                    onLocalOpen(file)
                }
            },
        )
    }
    fun showDrawing() {
        route = "viewer"
        history = emptyList()
        tool = ""
        points = emptyList()
    }
    var pendingTracking by rememberSaveable(viewerRequest) { mutableStateOf<String?>(null) }
    fun openTracking(action: String) {
        val client = gateway.client
        if (client == null || gateway.user.isBlank()) {
            pendingTracking = action
            navigate("trackingLogin")
            return
        }
        pendingTracking = null
        when (action) {
            "issues", "tasks" -> navigate(action)
            "Issue", "Görev" -> {
                showDrawing()
                draftKind = action
                val target = if (action == "Issue") issueDraft else taskDraft
                target["_project"] = trackingSpace
                target["_drawing"] = draftBinding?.uri.orEmpty()
                target["_owner"] = client.accountId
                editingRecordId = null
                tool = "pin"
            }
        }
    }
    // Resume only after composition has switched to the signed-in account's drafts.
    LaunchedEffect(route, gateway.client, gateway.user, pendingTracking) {
        if (route == "trackingLogin" && gateway.client != null && gateway.user.isNotBlank())
            pendingTracking?.let { openTracking(it) } ?: showDrawing()
    }
    fun back() {
        if (!recordSaving) showDrawing()
    }
    var datePicker by remember { mutableStateOf<android.app.DatePickerDialog?>(null) }
    DisposableEffect(Unit) { onDispose { datePicker?.dismiss() } }
    // An open is an event even for the same URI or filename. Don't reset
    // navigation for quiet saves, theme changes or ordinary recomposition.
    LaunchedEffect(viewerRequest) {
        if (viewerRequest != 0) {
            showDrawing()
            attachmentMenu = false
            backgroundDialog = false
            projectPicker = false
            uploadPicker = false
            uploadError = null
            shareAfterSave = null
            datePicker?.dismiss()
            datePicker = null
        }
    }
    NavigationBackHandler({ route != "viewer" || history.isNotEmpty() || tool.isNotEmpty() || popup }) { back() }
    CompositionLocalProvider(LocalContentColor provides Ink) {
        Box(Modifier.fillMaxSize().background(Base)) {
            AndroidView(
                factory = { createView().also { viewer = it } },
                modifier = Modifier.fillMaxSize(),
            )
            if (!loaded) Box(Modifier.fillMaxSize().background(Base))
            if (page == "viewer") {
                RetainedPanel({ route == "viewer" }, retain = canRetain) {
                    DrawingDotBackground(viewer, Accent.copy(alpha = .24f), loaded)
                    if (!loaded && !busy)
                        DrawingLibraryPanel()
                }
            }
            val dimension = when (tool) {
                "linear" -> DraftTool.LINEAR
                "aligned" -> DraftTool.ALIGNED
                else -> null
            }
            if (page == "viewer" && (tool == "edit" || dimension != null))
                viewer?.let { view ->
                    DraftOverlay(
                        view,
                        draftBinding,
                        modelScale,
                        saving || busy,
                        { tool = if (dimension == null) "" else "measure" },
                        onDraftSave,
                        onDraftList,
                        onUploadCloud,
                        onFileInfo,
                        { pendingShareSave = it },
                        initialTool = dimension,
                    )
                }
            if (route == "viewer" && loaded && tool.isEmpty())
                viewer?.let { MarkupTextEdit(it, draftBinding, saving || busy, onMarkupList, onMarkupChange) }
            if (page == "viewer" && tool == "cloudMarkup")
                viewer?.let { view ->
                    CloudMarkupOverlay(
                        view,
                        draftBinding,
                        saving || busy,
                        {
                            tool = ""
                            onMarkupClose()
                        },
                        onMarkupSave,
                        onMarkupList,
                        onMarkupChange,
                        onUploadCloud,
                        onMarkupBatchSave,
                        { pendingShareSave = it },
                        client = gateway.client,
                        filename = filename,
                    )
                }
            if (page == "viewer" && tool == "pin") {
                Canvas(
                    Modifier.fillMaxSize().pointerInput(tool) {
                        detectTapGestures { p ->
                            points = if (tool == "pin") listOf(p) else points + p
                        }
                    }
                ) {
                    points.forEach { drawCircle(Accent, 6.dp.toPx(), it) }
                    if (tool != "pin" && points.size > 1) {
                        val p = Path()
                        p.moveTo(points[0].x, points[0].y)
                        points.drop(1).forEach { p.lineTo(it.x, it.y) }
                        if (tool == "area" && points.size > 2) {
                            p.close()
                            drawPath(p, Accent.copy(alpha = .12f))
                        }
                        drawPath(p, Accent, style = Stroke(2.dp.toPx()))
                    }
                }
                Text(
                    if (tool == "pin") ui("Konum için çizime dokun")
                    else if (tool == "measure") ui("İki nokta seç · Ölçüm tasarım demosu")
                    else ui("Köşeleri seç ve onayla · Tasarım demosu"),
                    color = Accent,
                    fontSize = 12.sp,
                    modifier =
                        Modifier.align(Alignment.BottomCenter)
                            .padding(bottom = 86.dp)
                            .background(Base.copy(alpha = .9f), Pill)
                            .padding(12.dp),
                )
            }
            if (page == "viewer" && (tool == "measure" || tool == "area"))
                viewer?.let { view ->
                    MeasurementOverlay(
                        view,
                        draftBinding,
                        modelScale,
                        unitCode,
                        tool,
                        filename,
                        { tool = it },
                        { tool = "" },
                    )
                }
            if (page != "viewer") Box(Modifier.fillMaxSize().background(Base))
            if (page == "files") DrawingLibraryPanel()
            val panelPage = if (retainMenu) "hub" else page
            if (panelPage != "viewer" && panelPage != "files") RetainedPanel(
                visible = { route != "viewer" },
                retain = retainMenu,
            ) {
                Column(
                    Modifier.align(Alignment.TopCenter)
                        .widthIn(max = layout.contentWidth)
                        .fillMaxWidth()
                        .fillMaxHeight()
                        .background(Base)
                        .then(
                            if (page == "cloud" || page == "sync-flow") Modifier
                            else {
                                val scroll = rememberScrollState()
                                if (retainMenu) LaunchedEffect(scroll) {
                                    snapshotFlow { route }.collect {
                                        if (it == "viewer" && scroll.value != 0) scroll.scrollTo(0)
                                    }
                                }
                                Modifier.verticalScroll(scroll)
                            }
                        )
                        .padding(
                            start = if (cloudTab) 18.dp else layout.edge * 1.8f,
                            end = if (cloudTab) 18.dp else layout.edge * 1.8f,
                            top = if (cloudTab) 18.dp else layout.gap * 2,
                            bottom = layout.contentBottom,
                        )
                ) {
                    if (cloudTab) LibraryHeader(LibraryTab.CLOUD, ::selectLibraryTab)
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            when (panelPage) {
                                "hub" -> "OpenCadCloud"
                                "cloud" -> ui("Bulut")
                                "settings" -> ui("Tercihler")
                                "sync-flow" -> ui("Eşitleme akışı")
                                "issues" -> ui("Issue’lar")
                                "tasks" -> ui("Görevler")
                                "notes" -> ui("Notlar")
                                "detail" ->
                                    "${selectedRecord?.kind.orEmpty()} ${selectedRecord?.number?.takeIf{it.isNotBlank()}?.let{"#$it"}.orEmpty()}"
                                "new" ->
                                    if (editingRecordId != null) ui("{{p0}} düzenle", ui(draftKind))
                                    else ui("{{p0}} oluştur", ui(draftKind))
                                else -> ui("Bulut")
                            },
                            color =
                                if (page == "new" && draftKind == "Görev") {
                                    if (light) Color(0xffa46012) else Color(0xffffc477)
                                } else if (page == "new") Accent else Ink,
                            fontSize = 22.sp,
                            fontWeight = FontWeight.Medium,
                            letterSpacing = (-.7).sp,
                            modifier = Modifier.weight(1f),
                        )
                        if (page == "new" && draftKind != "Not") PriorityField(recordDraft)
                        if (page == "cloud" && gateway.user.isNotEmpty())
                            Row {
                                TextButton(
                                    onClick = { projectPicker = true },
                                    enabled = !gateway.busy,
                                ) {
                                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                        Glyph("building", Accent)
                                        Text(ui("Proje"), fontSize = 11.sp)
                                    }
                                }
                                TextButton(
                                    onClick = { gateway.offlineAction() },
                                    enabled = !gateway.busy,
                                ) {
                                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                        Glyph(
                                            if (gateway.offlineSelection) "check" else "download",
                                            Accent,
                                        )
                                        Text(
                                            if (gateway.offlineSelection) ui("Tamam")
                                            else ui("Çevrimdışı yap"),
                                            fontSize = 11.sp,
                                        )
                                    }
                                }
                                TextButton(
                                    onClick = { gateway.refresh() },
                                    enabled = !gateway.busy,
                                ) {
                                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                        Glyph("refresh", Accent)
                                        Text(ui("Yenile"), fontSize = 11.sp)
                                    }
                                }
                            }
                    }
                    if (page == "connect" && gateway.user.isEmpty())
                        Text(
                            ui("Dosyalarınızı bulutta yönetmek için giriş yapın."),
                            color = Muted,
                            fontSize = 13.sp,
                            modifier = Modifier.padding(top = 10.dp),
                        )
                    Spacer(Modifier.height(18.dp))
                    when (panelPage) {
                        "hub" -> {
                            Glass(Modifier.fillMaxWidth(), RoundedCornerShape(17.dp)) {
                                Row(
                                    Modifier.padding(13.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Glyph("building", Accent)
                                    Spacer(Modifier.width(12.dp))
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            gateway.user.ifEmpty { ui("Çalışma alanın") },
                                            fontWeight = FontWeight.Medium,
                                        )
                                        Text(
                                            ui("Proje ve ekibinle devam et"),
                                            fontSize = 12.sp,
                                            color = Muted,
                                        )
                                    }
                                    Button(
                                        onClick = {
                                            if (gateway.user.isEmpty()) navigate("connect")
                                            else
                                                gateway.logout { message = ui("Oturum kapatıldı.") }
                                        },
                                        enabled = !gateway.busy,
                                    ) {
                                        if (gateway.user.isNotEmpty()) {
                                            Glyph("logout")
                                            Spacer(Modifier.width(8.dp))
                                        }
                                        Text(
                                            if (gateway.user.isEmpty()) ui("Bağlan")
                                            else ui("Çıkış yap")
                                        )
                                    }
                                }
                            }
                            Spacer(Modifier.height(14.dp))
                            Entry(ui("Notlar"), ui("Kişisel ve paylaşılan"), "file") {
                                navigate("notes")
                            }
                            Text(
                                ui("KİŞİSEL"),
                                fontSize = 11.sp,
                                color = Muted,
                                modifier = Modifier.padding(top = 20.dp, bottom = 6.dp),
                            )
                            Entry(
                                ui("Eşitleme akışı"),
                                ui("Bekleyen yüklemeler ve dosya durumları"),
                                "cloud",
                            ) {
                                navigate("sync-flow")
                            }
                            Entry(ui("Tercihler"), ui("Görünüm ve dosya eşitleme"), "settings") {
                                navigate("settings")
                            }
                        }
                        "cloud" -> {
                            GatewayFiles(
                                gateway,
                                { navigate("connect") },
                                { file, name ->
                                    rememberLibraryTab(LibraryTab.CLOUD)
                                    navigate("viewer")
                                    onCloudOpen(file, name)
                                },
                            )
                        }
                        "sync-flow" -> {
                            SyncFlowPage()
                        }
                        "settings" -> {
                            LanguagePreference()
                            val tr = AppLanguage.code == "tr"
                            var showDefaults by remember { mutableStateOf(false) }
                            val title = if (tr) "Varsayılan DWG görüntüleyici" else "Default DWG viewer"
                            Entry(title, if (tr) "Birlikte aç ayarları" else "How to use Open with", "file") {
                                showDefaults = true
                            }
                            if (showDefaults) AlertDialog(
                                onDismissRequest = { showDefaults = false },
                                title = { Text(title) },
                                text = {
                                    val app = context.applicationInfo.loadLabel(context.packageManager)
                                    Text(if (tr)
                                        "Dosyalar uygulamasında bir DWG açın. Birlikte aç ekranında $app seçeneğine, ardından varsa Her zaman düğmesine dokunun.\n\nBaşka bir uygulama otomatik açılıyorsa Android Ayarları → Uygulamalar bölümünde o uygulamanın varsayılanlarını temizleyin. Bazı uygulamalar her seferinde seçim ister."
                                    else
                                        "Open a DWG in Files. Choose $app and tap Always if offered.\n\nIf another app opens automatically, clear its defaults in Android Settings → Apps. Some apps ask you to choose every time.")
                                },
                                confirmButton = {
                                    TextButton(onClick = { showDefaults = false }) { Text(ui("Tamam")) }
                                },
                            )
                            val markupOptions = remember {
                                context.getSharedPreferences(
                                    "markup-options",
                                    android.content.Context.MODE_PRIVATE,
                                )
                            }
                            var instantMarkup by remember {
                                mutableStateOf(markupOptions.getBoolean("automatic-save", false))
                            }
                            Entry(ui("Arka plan"), ui("Çizim arka plan rengi"), "palette") {
                                backgroundDialog = true
                            }
                            Entry(
                                ui("Son açılanları temizle"),
                                if (recentFiles.isEmpty()) ui("Son açılanlar listesi boş")
                                else ui("{{p0}} dosya · DWG dosyaları silinmez", recentFiles.size),
                                "trash",
                            ) {
                                onClearRecent()
                            }
                            Row(
                                Modifier.padding(vertical = 20.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        ui("Sadece Wi-Fi bağlanınca senkronize et"),
                                        fontSize = 15.sp,
                                    )
                                    Text(
                                        ui(
                                            "Wi-Fi’da otomatik eşitlenir. Bu seçenek mobil veri kullanımını engeller."
                                        ),
                                        fontSize = 12.sp,
                                        color = Muted,
                                    )
                                }
                                Switch(
                                    checked = wifiOnly,
                                    onCheckedChange = {
                                        wifiOnly = it
                                        SyncNetworkPolicy.setWifiOnly(context, it)
                                    },
                                )
                            }
                            Row(
                                Modifier.fillMaxWidth().padding(vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(ui("Markupları anlık kaydet"), Modifier.weight(1f))
                                Switch(
                                    checked = instantMarkup,
                                    onCheckedChange = {
                                        instantMarkup = it
                                        markupOptions
                                            .edit()
                                            .putBoolean("automatic-save", it)
                                            .apply()
                                    },
                                )
                            }
                        }
                        "connect" -> {
                            GatewayLogin(gateway, showBrand = !cloudTab) {
                                if (route != "trackingLogin" && route == basePage) {
                                    history = listOf("viewer")
                                    if (!cloudTab) route = "cloud"
                                    tool = ""
                                }
                            }
                        }
                        "issues",
                        "tasks",
                        "notes" -> {
                            val type =
                                if (page == "tasks") "Görev"
                                else if (page == "issues") "Issue" else "Not"
                            records
                                .filter { it.kind == type }
                                .forEach { record ->
                                    Entry(
                                        (if (record.number.isNotBlank()) "#${record.number} · "
                                        else "") + record.fields["Başlık"].orEmpty(),
                                        uiMessage(record.status),
                                        if (type == "Görev") "tasks" else "pin",
                                    ) {
                                        selectedRecordId = record.id
                                        navigate("detail")
                                    }
                                }
                            if (records.none { it.kind == type })
                                Text(ui("Henüz kayıt yok."), color = Muted)
                            if (recordError.isNotBlank())
                                Text(
                                    uiMessage(recordError),
                                    color = MaterialTheme.colorScheme.error,
                                )
                        }
                        "detail" -> {
                            selectedRecord?.let { record ->
                                Text(uiMessage(record.status), color = Muted, fontSize = 12.sp)
                                if (record.number.isBlank() && record.kind != "Not")
                                    Text(ui("Numara bekleniyor"), color = Accent)
                                RecordDetails(record, gateway.client, outbox)
                                AttachmentPreview(
                                    record.fields["Ekler"].orEmpty(),
                                    record.fields["_attachmentUris"].orEmpty(),
                                )
                                if (
                                    record.remote.isEmpty() &&
                                        record.phase !in listOf("sending", "uncertain")
                                )
                                    TextButton(
                                        onClick = {
                                            draftKind = record.kind
                                            val target =
                                                if (record.kind == "Görev") taskDraft
                                                else if (record.kind == "Not") noteDraft
                                                else issueDraft
                                            target.clear()
                                            target.putAll(record.fields)
                                            editingRecordId = record.id
                                            navigate("new")
                                        }
                                    ) {
                                        Glyph("settings")
                                        Spacer(Modifier.width(8.dp))
                                        Text(ui("Düzenle / projeye bağla"))
                                    }
                            }
                        }

                        "new" -> {
                            val recordAccent =
                                if (draftKind == "Görev") {
                                    if (light) Color(0xffa46012) else Color(0xffffc477)
                                } else Accent
                            MaterialTheme(
                                colorScheme =
                                    MaterialTheme.colorScheme.copy(
                                        primary = recordAccent,
                                        primaryContainer = recordAccent.copy(alpha = .24f),
                                        secondaryContainer = recordAccent.copy(alpha = .24f),
                                    )
                            ) {
                                if (draftKind == "Not")
                                    NoteFields(gateway, recordDraft) { navigate("connect") }
                                else {
                                    Text(
                                        if (recordDraft["_project"] == "personal") ui("Kişisel Alan") else ui("Açık · Cihaza kaydedilecek"),
                                        fontSize = 12.sp,
                                        color = Muted,
                                    )
                                    Spacer(Modifier.height(12.dp))
                                    listOf(
                                            "Başlık",
                                            "Açıklama",
                                            "Konum ayrıntıları",
                                            "Başlangıç tarihi",
                                            "Son tarih",
                                        )
                                        .forEach { label ->
                                            if (label == "Konum ayrıntıları")
                                                RecordProjectFields(gateway, recordDraft) {
                                                    navigate("connect")
                                                }
                                            if (
                                                label == "Başlangıç tarihi" || label == "Son tarih"
                                            ) {
                                                OutlinedButton(
                                                    modifier =
                                                        Modifier.fillMaxWidth()
                                                            .padding(top = 10.dp),
                                                    onClick = {
                                                        val now = java.util.Calendar.getInstance()
                                                        datePicker = android.app
                                                            .DatePickerDialog(
                                                                context,
                                                                { _, y, m, d ->
                                                                    recordDraft[label] =
                                                                        "%04d-%02d-%02d"
                                                                            .format(y, m + 1, d)
                                                                },
                                                                now.get(java.util.Calendar.YEAR),
                                                                now.get(java.util.Calendar.MONTH),
                                                                now.get(
                                                                    java.util.Calendar.DAY_OF_MONTH
                                                                ),
                                                            )
                                                            .also { dialog ->
                                                                dialog.setOnDismissListener { datePicker = null }
                                                                dialog.show()
                                                            }
                                                    },
                                                ) {
                                                    Text(
                                                        ui(label) +
                                                            ": " +
                                                            (recordDraft[label] ?: ui("Seç"))
                                                    )
                                                }
                                            } else
                                                OutlinedTextField(
                                                    value = recordDraft[label] ?: "",
                                                    onValueChange = { recordDraft[label] = it },
                                                    label = { Text(ui(label)) },
                                                    minLines = if (label == "Açıklama") 3 else 1,
                                                    modifier =
                                                        Modifier.fillMaxWidth().padding(top = 10.dp),
                                                )
                                        }
                                    Spacer(Modifier.height(16.dp))
                                    Glass(Modifier.fillMaxWidth(), RoundedCornerShape(17.dp)) {
                                        Row(
                                            Modifier.fillMaxWidth()
                                                .clickable { attachmentMenu = true }
                                                .padding(16.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Glyph("photo", recordAccent)
                                            Spacer(Modifier.width(12.dp))
                                            Column(Modifier.weight(1f)) {
                                                Text(
                                                    ui("Foto / dosya ekle") +
                                                        (attachmentChoices?.attachmentCount?.let { " · $attachmentCount / $it" } ?: ""),
                                                    fontWeight = FontWeight.Medium,
                                                )
                                                Text(
                                                    ui("Kamera, görsel veya belge seç"),
                                                    fontSize = 11.sp,
                                                    color = Muted,
                                                )
                                            }
                                            Glyph("attach", recordAccent)
                                        }
                                    }
                                    if (tooManyAttachments)
                                        Text(ui("Ekler") + " · " + ui("En fazla") + " " + attachmentChoices?.attachmentCount,
                                            color = MaterialTheme.colorScheme.error)
                                    key(draftKind) {
                                        AttachmentPreview(
                                            recordDraft["Ekler"].orEmpty(),
                                            recordDraft["_attachmentUris"].orEmpty(),
                                        ) { uri ->
                                            val remaining =
                                                recordDraft["Ekler"]
                                                    .orEmpty()
                                                    .lines()
                                                    .zip(
                                                        recordDraft["_attachmentUris"]
                                                            .orEmpty()
                                                            .lines()
                                                    )
                                                    .filter { it.second != uri }
                                            recordDraft["Ekler"] =
                                                remaining.joinToString("\n") { it.first }
                                            recordDraft["_attachmentUris"] =
                                                remaining.joinToString("\n") { it.second }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            if (page == "viewer" && (popup || tool == "fileActions"))
                Box(Modifier.fillMaxSize().pointerInput(tool) { detectTapGestures { tool = "" } })
            if (backgroundDialog)
                DrawingBackgroundDialog(
                    drawingBackground,
                    light,
                    onTheme,
                    {
                        drawingBackground = it
                        drawingPrefs.edit().putString("background", it).apply()
                        backgroundDialog = false
                    },
                    { backgroundDialog = false },
                )
            if (page == "viewer" && !loaded && !busy && status != "DWG seçerek başlayın")
                Text(
                    uiMessage(status),
                    color = Accent,
                    fontSize = 12.sp,
                    modifier =
                        Modifier.align(Alignment.BottomCenter)
                            .padding(start = 20.dp, end = 20.dp, bottom = 84.dp),
                )
            if (popup && page == "viewer" && loaded && !busy && !saving)
                CompactActions(
                    Modifier.align(Alignment.BottomCenter).padding(bottom = layout.popupBottom)
                ) {
                    FilesBarButton("issues", ui("Issue listesi"), Modifier.weight(1f)) {
                        openTracking("issues")
                    }
                    FilesBarButton("tasks", ui("Görevler"), Modifier.weight(1f)) {
                        openTracking("tasks")
                    }
                    listOf("Issue" to "pin", "Görev" to "tasks").forEach { (kind, icon) ->
                        FilesBarButton(icon, ui("{{p0}} oluştur", ui(kind)), Modifier.weight(1f)) {
                            openTracking(kind)
                        }
                    }
                }
            if (page == "viewer" && tool == "fileActions")
                CompactActions(
                    Modifier.align(Alignment.BottomCenter).padding(bottom = layout.popupBottom)
                ) {
                    FilesBarButton("files", ui("Aç"), Modifier.weight(1f), !busy && !saving) {
                        if (loaded) openLibrary() else {
                            navigate("viewer")
                            onOpen()
                        }
                    }
                    if (loaded) FilesBarButton("line", ui("Çizim"), Modifier.weight(1f), !busy && !saving) {
                        tool = "edit"
                        points = emptyList()
                    }
                    FilesBarButton(
                        "save",
                        ui("Kaydet"),
                        Modifier.weight(1f),
                        loaded && !busy && !saving,
                    ) {
                        requestShare(onSaveLocal, false)
                    }
                    FilesBarButton(
                        "cloud",
                        ui("Buluta yükle"),
                        Modifier.weight(1f),
                        loaded && !busy && !saving,
                    ) {
                        requestShare(onUploadCloud, false)
                    }
                    FilesBarButton(
                        "share",
                        ui("Paylaş"),
                        Modifier.weight(1f),
                        loaded && !busy && !saving,
                    ) {
                        requestShare(onShareLocal)
                    }
                    FilesBarButton(
                        "link",
                        ui("Link paylaş"),
                        Modifier.weight(1f),
                        loaded && !busy && !saving,
                    ) {
                        requestShare(onShareLink)
                    }
                    FilesBarButton(
                        "home",
                        ui("Kısayol"),
                        Modifier.weight(1f),
                        loaded && !busy && !saving,
                    ) {
                        onPinShortcut()
                    }
                }
            if (
                !LocalMarkupCanvas.current.value && !(page == "viewer" &&
                    (tool == "measure" ||
                        tool == "area" ||
                        tool == "cloudMarkup" ||
                        tool == "edit" || dimension != null))
            ) DockPanels(page, retainMenu, { route == "hub" }) { dockPage ->
                Glass(
                    Modifier.align(Alignment.BottomCenter)
                        .widthIn(max = layout.dockWidth)
                        .padding(horizontal = layout.edge, vertical = layout.dockBottom)
                        .fillMaxWidth()
                ) {
                    AdaptiveDockRow(
                        when {
                            tool == "pin" -> 3
                            dockPage == "viewer" -> if (loaded) 5 else if (showFolderAction) 4 else 3
                            dockPage == "new" -> 3
                            dockPage == "files" -> if (showFolderAction) 4 else 3
                            dockPage == "cloud" -> 3
                            else -> 2
                        }
                    ) {
                        when {
                            tool == "pin" && dockPage == "viewer" -> {
                                DockButton("close", ui("Araçtan çık")) {
                                    tool = ""
                                    points = emptyList()
                                }
                                DockButton("undo", ui("Son noktayı kaldır")) {
                                    points = points.dropLast(1)
                                }
                                DockButton("check", ui("Onayla")) {
                                    if (tool == "pin" && points.isNotEmpty()) {
                                        val point = points.first()
                                        val model = viewer?.transform?.model(point.x, point.y)
                                        if (model != null) {
                                            recordDraft["_pinX"] = model.x.toString()
                                            recordDraft["_pinY"] = model.y.toString()
                                            recordDraft["_frame"] = draftBinding?.frame.orEmpty()
                                            recordDraft["_sourceHash"] =
                                                draftBinding?.revision.orEmpty()
                                            val link = draftBinding?.let { binding ->
                                                DrawingSync(context.applicationContext)
                                                    .recordBinding(android.net.Uri.parse(binding.uri))
                                            }.orEmpty()
                                            RecordWorkflow.bindPin(recordDraft, link,
                                                gateway.client?.accountId.orEmpty(), gateway.user)
                                            if (link.isNotEmpty() && recordDraft["_version"].isNullOrBlank())
                                                onUploadCloud()
                                            recordDraft.putIfAbsent(
                                                "_remoteId",
                                                java.util.UUID.randomUUID()
                                                    .toString()
                                                    .replace("-", ""),
                                            )
                                        }
                                        navigate("new")
                                        tool = ""
                                    } else if (points.size >= 2) {
                                        message =
                                            ui(
                                                "Seçim tamamlandı. Gerçek DWG ölçü birimleri henüz bağlanmadı."
                                            )
                                        tool = ""
                                        points = emptyList()
                                    }
                                }
                            }
                            dockPage == "new" -> {
                                DockButton("back", ui("Geri")) { back() }
                                TextButton(
                                    modifier =
                                        Modifier.width(
                                            LocalDockSlotWidth.current ?: layout.minimumActionWidth
                                        ),
                                    contentPadding = PaddingValues(0.dp),
                                    onClick = {
                                        val fields = recordDraft.toMap()
                                        val kind = draftKind
                                        val owner = gateway.client?.accountId.orEmpty()
                                        val client = gateway.client
                                        recordSaving = true
                                        recordError = ""
                                        scope.launch {
                                            try {
                                                outbox.save(kind, fields, owner, editingRecordId)
                                                recordDraft.clear()
                                                editingRecordId = null
                                                tool = ""
                                                recordSaving = false
                                                navigate(
                                                    if (kind == "Görev") "tasks"
                                                    else if (kind == "Not") "notes" else "issues"
                                                )
                                                if (client != null)
                                                    scope.launch { outbox.sync(client) }
                                            } catch (e: Exception) {
                                                recordError = e.message ?: ui("Kaydedilemedi.")
                                                message = recordError
                                            } finally {
                                                recordSaving = false
                                            }
                                        }
                                    },
                                    enabled =
                                        recordsReady &&
                                            !tooManyAttachments &&
                                            !recordSaving &&
                                            RecordWorkflow.canSave(
                                                draftKind,
                                                recordDraft,
                                                gateway.client?.accountId.orEmpty(),
                                            ),
                                ) {
                                    DockLabel(
                                        if (draftKind == "Görev") "tasks"
                                        else if (draftKind == "Not") "file" else "pin",
                                        if (recordSaving) ui("Kaydediliyor…")
                                        else if (editingRecordId != null) ui("Kaydet")
                                        else ui("{{p0}} oluştur", ui(draftKind)),
                                    )
                                }
                                DockButton("menu", ui("Menü")) { navigate("hub") }
                            }
                            dockPage == "viewer" -> {
                                if (loaded)
                                    DockButton(
                                        "measure",
                                        ui("Dimension"),
                                        modifier = Modifier.weight(1f),
                                    ) {
                                        if (loaded) {
                                            tool = "measure"
                                            points = emptyList()
                                        } else message = ui("Önce bir DWG açın.")
                                    }
                                DockButton(
                                    "settings",
                                    ui("İşlemler"),
                                    tool == "fileActions",
                                    modifier = Modifier.weight(1f),
                                ) {
                                    tool = if (tool == "fileActions") "" else "fileActions"
                                }
                                if (showFolderAction) FolderAction(linkedFolders, !busy && !saving)
                                if (loaded) DockButton("files", ui("Dosyalar"), modifier = Modifier.weight(1f), enabled = !busy && !saving) {
                                    openLibrary()
                                }
                                DockButton(
                                    "pin",
                                    ui("Takip"),
                                    popup,
                                    modifier = Modifier.weight(1f),
                                    enabled = loaded && !busy && !saving,
                                ) {
                                    tool = if (popup) "" else "markup"
                                    points = emptyList()
                                }
                                DockButton("menu", ui("Menü"), modifier = Modifier.weight(1f)) {
                                    navigate("hub")
                                }
                            }
                            dockPage in listOf("issues", "tasks", "notes") -> {
                                DockButton("back", ui("Geri")) { back() }
                                val kind =
                                    if (dockPage == "tasks") "Görev"
                                    else if (dockPage == "issues") "Issue" else "Not"
                                TextButton(
                                    onClick = {
                                        draftKind = kind
                                        editingRecordId = null
                                        points = emptyList()
                                        if (kind == "Not") navigate("new")
                                        else if (!loaded) back()
                                        else {
                                            val target =
                                                if (kind == "Issue") issueDraft else taskDraft
                                            target["_project"] = trackingSpace
                                            target["_drawing"] = draftBinding?.uri.orEmpty()
                                            target["_owner"] = gateway.client?.accountId.orEmpty()
                                            navigate("viewer")
                                            tool = "pin"
                                        }
                                    }
                                ) {
                                    DockLabel(
                                        if (kind == "Görev") "tasks" else "pin",
                                        ui("{{p0}} oluştur", ui(kind)),
                                    )
                                }
                                DockButton("menu", ui("Menü")) { navigate("hub") }
                            }
                            dockPage == "files" -> {
                                DockButton("back", ui("Geri"), modifier = Modifier.weight(1f)) {
                                    back()
                                }
                                DockButton("files", ui("Aç"), modifier = Modifier.weight(1f), enabled = !busy && !saving) {
                                    navigate("viewer")
                                    onOpen()
                                }
                                if (showFolderAction) FolderAction(linkedFolders, !busy && !saving)
                                DockButton("menu", ui("Menü"), modifier = Modifier.weight(1f)) {
                                    navigate("hub")
                                }
                            }
                            else -> {
                                DockButton("back", ui("Geri"), modifier = Modifier.weight(1f)) {
                                    back()
                                }
                                if (dockPage == "cloud")
                                    DockButton(
                                        "up",
                                        ui("Üst klasöre git"),
                                        modifier = Modifier.weight(1f),
                                        enabled = gateway.project != null && !gateway.busy,
                                    ) {
                                        gateway.back()
                                    }
                                DockButton(
                                    "menu",
                                    ui("Menü"),
                                    dockPage == "hub",
                                    modifier = Modifier.weight(1f),
                                ) {
                                    navigate("hub")
                                }
                            }
                        }
                    }
                }
            }
            SnackbarHost(
                snackbar,
                Modifier.align(Alignment.BottomCenter)
                    .imePadding()
                    .padding(
                        horizontal = layout.edge,
                        vertical = layout.dockHeight + layout.dockBottom + 8.dp,
                    ),
            )
            if ((busy && !quietReload) || gateway.openingName.isNotEmpty())
                DrawingLoadingScreen(
                    if (busy) filename else gateway.openingName,
                    if (busy) uiMessage(status) else ui("Dosya indiriliyor…"),
                )
        }
    }
}
