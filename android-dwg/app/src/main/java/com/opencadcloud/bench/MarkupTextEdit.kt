package com.opencadcloud.bench

import android.graphics.Paint
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.zIndex
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import kotlin.math.*

internal fun MarkupDraft.moveBy(dx: Double, dy: Double) = copy(
    start = MeasurePoint(start.x + dx, start.y + dy),
    end = MeasurePoint(end.x + dx, end.y + dy),
)

internal fun MarkupDraft.dragCorner(corner: Int, dx: Double, dy: Double, minSize: Double): MarkupDraft {
    val left = min(start.x, end.x)
    val right = max(start.x, end.x)
    val bottom = min(start.y, end.y)
    val top = max(start.y, end.y)
    val west = corner % 2 == 0
    val north = corner < 2
    val minW = min(minSize, right - left)
    val minH = min(minSize, top - bottom)
    return copy(
        start = MeasurePoint(if (west) min(left + dx, right - minW) else left,
            if (north) bottom else min(bottom + dy, top - minH)),
        end = MeasurePoint(if (west) right else max(right + dx, left + minW),
            if (north) max(top + dy, bottom + minH) else top),
    )
}

// Same 24-column layout and model-space scale as the Vulkan label.
internal fun MarkupDraft.hitsLabel(camera: DrawingTransform, x: Float, y: Float,
    slop: Float, measure: (String) -> Float): Boolean {
    val a = camera.screen(start)
    val b = camera.screen(end)
    val cx = (a.x + b.x) / 2
    val cy = (a.y + b.y) / 2
    val w = abs(b.x - a.x)
    val h = abs(b.y - a.y)
    if (note.isBlank() || w <= 0 || h <= 0 || abs(x - cx) > w / 2 + slop ||
        abs(y - cy) > h / 2 + slop) return false
    val lines = MarkupLines(note)
    val widths = lines.display.split('\n').map(measure)
    val widest = widths.max().coerceAtLeast(1f)
    val scale = min(lines.fit(w, h) / MARKUP_EM, w * .8 / widest)
    val step = MARKUP_LINE * scale
    val left = cx - widest * scale / 2
    return widths.indices.any { i ->
        widths[i] > 0 && abs(y - (cy + (i - (lines.rows - 1) * .5) * step)) <= step / 2 + slop &&
            x >= left - slop && x <= left + widths[i] * scale + slop
    }
}

private data class TextTarget(val draft: MarkupDraft, val entry: MarkupEntry?, val index: Int = -1)

@Composable
internal fun MarkupTextEdit(
    view: DrawingView,
    binding: DraftBinding?,
    saving: Boolean,
    onList: ((Result<List<MarkupEntry>>) -> Unit) -> Unit,
    onChange: (MarkupEntry, MeasurePoint?, MeasurePoint?, String, Int, Boolean, (String?) -> Unit) -> Unit,
    pending: MutableList<MarkupDraft>? = null,
    previews: List<MarkupDraft> = emptyList(),
    onReload: () -> Unit = {},
): (Float, Float) -> Unit {
    var target by remember { mutableStateOf<TextTarget?>(null) }
    val paint = remember { Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = MARKUP_FONT } }
    val slop = with(LocalDensity.current) { 8.dp.toPx() }
    val currentBinding by rememberUpdatedState(binding)
    val hold: (Float, Float) -> Unit = hold@{ x, y ->
        if (saving || target != null) return@hold
        val camera = view.transform
        fun hit(d: MarkupDraft) = d.hitsLabel(camera, x, y, slop) { paint.measureText(it) }
        val index = pending?.indexOfLast { hit(it) } ?: -1
        if (index >= 0) {
            target = TextTarget(pending!![index], null, index)
            return@hold
        }
        fun select(entries: List<MarkupEntry>) {
            if (camera != view.transform || binding != currentBinding) return
            for (entry in entries.asReversed()) {
                val bounds = entry.bounds ?: continue
                val draft = MarkupDraft(bounds.first, bounds.second, entry.note, entry.color)
                if (hit(draft)) {
                    target = TextTarget(draft, entry)
                    break
                }
            }
        }
        val trace = BuildConfig.DEBUG && android.util.Log.isLoggable("OccCatalog", android.util.Log.DEBUG)
        val started = if (trace) System.nanoTime() else 0L
        onList { result ->
            result.onSuccess { select(it) }
            if (trace) android.util.Log.d("OccCatalog",
                "hit=" + (target != null) + " ok=" + result.isSuccess +
                    " lookupUs=" + (System.nanoTime() - started) / 1000)
        }
    }
    val latest by rememberUpdatedState(hold)
    DisposableEffect(view) {
        val listener: (Float, Float) -> Unit = { x, y -> latest(x, y) }
        view.onMarkupHold = listener
        onDispose { if (view.onMarkupHold === listener) view.onMarkupHold = null }
    }
    target?.let { selected ->
        var draft by remember(selected) { mutableStateOf(selected.draft) }
        var problem by remember(selected) { mutableStateOf<String?>(null) }
        val stroke = with(LocalDensity.current) { 2.dp.toPx() }
        val restore by rememberUpdatedState(previews)
        var submitting by remember(selected) { mutableStateOf(false) }
        val cancel = { if (!saving && !submitting) target = null }
        val save: () -> Unit = submit@{
            if (saving || submitting) return@submit
            val updated = draft.copy(note = draft.note.trim())
            val entry = selected.entry
            if (entry == null) {
                if (pending?.getOrNull(selected.index) == selected.draft) pending[selected.index] = updated
                target = null
            } else {
                val resize = updated.start != selected.draft.start || updated.end != selected.draft.end
                submitting = true
                view.releaseMarkupCamera()
                onChange(entry, updated.start.takeIf { resize }, updated.end.takeIf { resize },
                    updated.note, updated.color, false) { error ->
                    submitting = false
                    problem = error
                    if (error == null) {
                        target = null
                        onReload()
                    }
                }
            }
        }
        DisposableEffect(view) { onDispose { view.setMarkup(restore, stroke) } }
        val placeholder = ui("Notunuzu yazın…")
        LaunchedEffect(view, draft, previews) {
            val others = previews.filterNot { it === selected.draft || (selected.entry != null && it == selected.draft) }
            val preview = draft.copy(note = draft.note.ifEmpty { placeholder })
            view.setMarkup(others + preview, stroke, selected.entry?.handle)
        }
        androidx.activity.compose.BackHandler(onBack = cancel)
        Box(Modifier.fillMaxSize().zIndex(10f)) {
            if (submitting) LinearProgressIndicator()
            else InlineMarkupEditor(view, draft.start, draft.end, draft.note, draft.color,
                { draft = draft.copy(color = it) }, saving, problem,
                { draft = draft.copy(note = it) }, { draft = it }, cancel, save,
                null, null, save, selected.entry?.let { selected.draft })
        }
    }
    return hold
}
