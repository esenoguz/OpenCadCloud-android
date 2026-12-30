package com.opencadcloud.bench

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
    val point = camera.model(x, y)
    val dx = camera.pixels(point.x - (start.x + end.x) / 2)
    val dy = camera.pixels((start.y + end.y) / 2 - point.y)
    val w = camera.pixels(abs(end.x - start.x))
    val h = camera.pixels(abs(end.y - start.y))
    if (note.isBlank() || w <= 0 || h <= 0 || abs(dx) > w / 2 + slop ||
        abs(dy) > h / 2 + slop) return false
    val lines = MarkupLines(note)
    val widths = lines.display.split('\n').map(measure)
    val widest = widths.max().coerceAtLeast(1f)
    val scale = min(lines.fit(w, h) / MARKUP_EM, w * .8 / widest)
    val step = MARKUP_LINE * scale
    val left = -widest * scale / 2
    return widths.indices.any { i ->
        widths[i] > 0 && abs(dy - (i - (lines.rows - 1) * .5) * step) <= step / 2 + slop &&
            dx >= left - slop && dx <= left + widths[i] * scale + slop
    }
}

private data class TextTarget(val draft: MarkupDraft, val entry: MarkupEntry?, val index: Int = -1)

// A newly saved batch can still be shown by the preview layer while its DWG is pending.
// The catalog returns ordered corners, regardless of the direction of the original drag.
internal fun MarkupEntry.matchesPreview(draft: MarkupDraft): Boolean {
    val (a, b) = bounds ?: return false
    if (mtext != draft.mtext || note != draft.note || color != draft.color) return false
    val u = draft.start
    val v = draft.end
    return abs(a.x - min(u.x, v.x)) < 1e-10 && abs(b.x - max(u.x, v.x)) < 1e-10 &&
        abs(a.y - min(u.y, v.y)) < 1e-10 && abs(b.y - max(u.y, v.y)) < 1e-10
}

@Composable
internal fun markupTextEdit(
    view: DrawingView,
    binding: DraftBinding?,
    saving: Boolean,
    onList: ((Result<List<MarkupEntry>>) -> Unit) -> Unit,
    onChange: (MarkupEntry, MeasurePoint?, MeasurePoint?, String, Int, Boolean, (String?) -> Unit) -> Unit,
    pending: MutableList<MarkupDraft>? = null,
    previews: List<MarkupDraft> = emptyList(),
    mtext: Boolean = false,
    hiddenHandle: String? = null,
    onReload: () -> Unit = {},
): (Float, Float) -> Unit {
    var target by remember(binding) { mutableStateOf<TextTarget?>(null) }
    val slop = with(LocalDensity.current) { 8.dp.toPx() }
    val currentBinding by rememberUpdatedState(binding)
    val blocked by rememberUpdatedState(saving)
    val hold: (Float, Float) -> Unit = hold@{ x, y ->
        if (saving || target != null) return@hold
        val camera = view.transform
        val point = camera.model(x, y)
        fun hit(d: MarkupDraft): Boolean {
            val a = d.start
            val b = d.end
            val left = min(a.x, b.x)
            val right = max(a.x, b.x)
            val top = min(a.y, b.y)
            val bottom = max(a.y, b.y)
            val margin = camera.modelLength(slop.toDouble()) + max(right - left, bottom - top) * .027
            return point.x in (left - margin)..(right + margin) &&
                point.y in (top - margin)..(bottom + margin)
        }
        val index = pending?.indexOfLast { hit(it) } ?: -1
        if (index >= 0) {
            target = TextTarget(pending!![index], null, index)
            return@hold
        }
        fun select(entries: List<MarkupEntry>) {
            if (blocked || camera != view.transform || binding != currentBinding || target != null) return
            for (entry in entries.asReversed()) {
                // The viewer accepts both kinds. An active tool only edits its own objects.
                if (pending != null && entry.mtext != mtext) continue
                val bounds = entry.bounds ?: continue
                val draft = MarkupDraft(bounds.first, bounds.second, entry.note, entry.color, entry.mtext)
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
            if (!BuildConfig.PRODUCTION && trace) android.util.Log.d("OccCatalog",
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
    // One publisher owns both the ordinary tool previews and long-press edits.
    // Never enqueue a clear between replacing the preview and unhiding the DWG entity.
    val stroke = with(LocalDensity.current) { 2.dp.toPx() }
    DisposableEffect(view) { onDispose { view.setMarkup(emptyList(), 0f) } }
    if (target == null) {
        LaunchedEffect(view, previews, stroke, hiddenHandle) {
            view.setMarkup(previews, stroke, hiddenHandle)
        }
    }
    target?.let { selected ->
        var draft by remember(selected) { mutableStateOf(selected.draft) }
        var problem by remember(selected) { mutableStateOf<String?>(null) }
        var confirmDelete by remember(selected) { mutableStateOf(false) }
        var submitting by remember(selected) { mutableStateOf(false) }
        val cancel = { if (!saving && !submitting) target = null }
        val save: () -> Unit = submit@{
            if (saving || submitting) return@submit
            val updated = if (draft.mtext) draft else draft.copy(note = draft.note.trim())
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
        val placeholder = ui("Notunuzu yazın…")
        LaunchedEffect(view, draft, previews, stroke, placeholder) {
            val others = previews.filterNot { it === selected.draft ||
                (selected.entry?.matchesPreview(it) == true && pending?.none { item -> item === it } != false)
            }
            val preview = draft.copy(
                note = draft.note.ifEmpty { placeholder },
                hideFrame = selected.entry?.standalone == true,
            )
            view.setMarkup(others + preview, stroke, selected.entry?.handle)
        }
        androidx.activity.compose.BackHandler(onBack = cancel)
        Box(Modifier.fillMaxSize().zIndex(10f)) {
            InlineMarkupEditor(view, draft.start, draft.end, draft.note, draft.color,
                { draft = draft.copy(color = it) }, saving || submitting, problem,
                { draft = draft.copy(note = it) }, { draft = it }, cancel, save,
                null, null, save, selected.entry?.let { selected.draft },
                mtext = draft.mtext, onDelete = { confirmDelete = true })
        }
        if (confirmDelete) {
            AlertDialog(
                onDismissRequest = { confirmDelete = false },
                title = { Text(if (draft.mtext) ui("MText silinsin mi?")
                    else ui("Markup silinsin mi?")) },
                dismissButton = {
                    TextButton(onClick = { confirmDelete = false }) { Text(ui("Vazgeç")) }
                },
                confirmButton = {
                    TextButton(enabled = !saving && !submitting, onClick = {
                        confirmDelete = false
                        val entry = selected.entry
                        if (entry == null) {
                            if (pending?.getOrNull(selected.index) == selected.draft)
                                pending.removeAt(selected.index)
                            target = null
                        } else {
                            submitting = true
                            view.releaseMarkupCamera()
                            onChange(entry, null, null, "", entry.color, true) { error ->
                                submitting = false
                                problem = error
                                if (error == null) {
                                    target = null
                                    onReload()
                                }
                            }
                        }
                    }) { Text(ui("Sil")) }
                },
            )
        }
    }
    return hold
}
