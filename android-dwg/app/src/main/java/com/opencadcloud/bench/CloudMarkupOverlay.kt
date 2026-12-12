package com.opencadcloud.bench

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlin.math.*

data class MarkupEntry(
    val handle: String,
    val note: String,
    val rect: List<Double>,
    val bounds: Pair<MeasurePoint, MeasurePoint>? = null,
    val color: Int = 1,
    val createdAt: Long = 0,
)

/** Unescape only the format emitted by our writer; escaped literal controls stay literal. */
internal fun markupPlainText(value: String): String {
    val text =
        value.removePrefix("{\\fArial|b0|i0;\\W1;\\Q0;").removePrefix("\\pxqc;").removeSuffix("}")
    return buildString {
        var i = 0
        while (i < text.length) {
            val c = text[i++]
            if (c == '\\' && i < text.length) {
                val next = text[i++]
                val unicode =
                    if (next == 'U' && i + 5 <= text.length && text[i] == '+')
                        text.substring(i + 1, i + 5).toIntOrNull(16)
                    else null
                if (unicode != null) {
                    append(unicode.toChar())
                    i += 5
                } else append(if (next == 'P') '\n' else next)
            } else append(c)
        }
    }
}

/** Selection is stored in drawing space; the persisted entities use original DWG coordinates. */
@Composable
internal fun CloudMarkupOverlay(
    view: DrawingView,
    binding: DraftBinding?,
    saving: Boolean,
    onClose: () -> Unit,
    onSave: (MeasurePoint, MeasurePoint, String, Int, (String?) -> Unit) -> Unit,
    onList: ((Result<List<MarkupEntry>>) -> Unit) -> Unit,
    onChange:
        (
            MarkupEntry, MeasurePoint?, MeasurePoint?, String, Int, Boolean, (String?) -> Unit,
        ) -> Unit,
    onUploadCloud: () -> Unit,
    onBatchSave: (List<MarkupDraft>, (String?) -> Unit) -> Unit,
    onPendingSave: ((((String?) -> Unit) -> Unit)?) -> Unit,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val preferences = remember {
        context.getSharedPreferences("markup-options", android.content.Context.MODE_PRIVATE)
    }
    var autoSave by remember { mutableStateOf(preferences.getBoolean("automatic-save", false)) }
    val journal = rememberDraftJournal(binding, "markup")
    val restored = remember(journal) { journal?.restore() }
    val pending = remember(binding?.uri, binding?.frame) {
        mutableStateListOf<MarkupDraft>().apply {
            runCatching {
                val values = restored?.optJSONArray("pending") ?: return@runCatching emptyList<MarkupDraft>()
                require(values.length() <= 256)
                (0 until values.length()).map { DraftSession.markup(values.getJSONObject(it)) }
            }.getOrNull()?.let { addAll(it) }
        }
    }
    val restoredPoints = remember(journal) {
        runCatching { DraftSession.points(restored?.optJSONArray("points"), 2) }.getOrDefault(emptyList())
    }
    val committed = remember { mutableStateListOf<MarkupDraft>() }
    var writing by remember { mutableStateOf(false) }
    var saveRequested by remember { mutableStateOf(false) }
    var uploadRequested by remember { mutableStateOf(false) }
    var discard by remember { mutableStateOf(false) }
    var start by remember(binding?.uri, binding?.frame) { mutableStateOf(restoredPoints.getOrNull(0)) }
    var end by remember(binding?.uri, binding?.frame) { mutableStateOf(restoredPoints.getOrNull(1)) }
    var dialog by remember(binding?.uri, binding?.frame) { mutableStateOf(restoredPoints.size == 2) }
    var color by remember(binding?.uri, binding?.frame) { mutableStateOf(restored?.optInt("color", 1)?.coerceIn(1, 7) ?: 1) }
    var note by remember(binding?.uri, binding?.frame) { mutableStateOf(restored?.optString("note") ?: "") }
    var error by remember { mutableStateOf<String?>(null) }
    var placing by remember { mutableStateOf(false) }
    var listOpen by remember { mutableStateOf(false) }
    var listLoading by remember { mutableStateOf(false) }
    var entries by remember { mutableStateOf(emptyList<MarkupEntry>()) }
    var listError by remember { mutableStateOf<String?>(null) }
    var editing by remember(binding?.uri, binding?.frame) {
        mutableStateOf(runCatching {
            val value = restored?.optJSONObject("editing") ?: return@runCatching null
            val rect = value.getJSONArray("rect")
            require(rect.length() == 4)
            MarkupEntry(value.getString("handle"), value.getString("note"),
                (0..3).map { rect.getDouble(it) },
                restoredPoints.takeIf { it.size == 2 }?.let { it[0] to it[1] },
                value.getInt("color"), value.optLong("createdAt"))
        }.getOrNull())
    }
    SideEffect {
        val state = org.json.JSONObject()
            .put("pending", org.json.JSONArray().also { a -> pending.forEach { a.put(DraftSession.markup(it)) } })
            .put("points", DraftSession.points(listOfNotNull(start, end)))
            .put("note", note).put("color", color)
        editing?.let {
            state.put("editing", org.json.JSONObject().put("handle", it.handle).put("note", it.note)
                .put("rect", org.json.JSONArray(it.rect)).put("color", it.color).put("createdAt", it.createdAt))
        }
        journal?.write(state)
    }
    var viewing by remember { mutableStateOf<MarkupEntry?>(null) }
    var visibleSize by remember { mutableStateOf(IntSize.Zero) }
    var footer by remember { mutableStateOf(0) }
    var deleting by remember { mutableStateOf<MarkupEntry?>(null) }
    var camera by remember { mutableStateOf(view.transform) }
    SideEffect {
        onPendingSave(
            if (pending.isEmpty() && start == null && note.isBlank()) null
            else
                { done ->
                    val a = start
                    val b = end
                    val entry = editing
                    if ((a != null || b != null) && (a == null || b == null || note.isBlank()))
                        done(ui("Markup bulutunu ve notunu tamamlayın."))
                    else if (entry != null)
                        onChange(entry, a, b, note.trim(), color, false) { problem ->
                            if (problem == null) {
                                editing = null
                                start = null
                                end = null
                                note = ""
                            }
                            done(problem)
                        }
                    else {
                        val batch =
                            pending.toList() +
                                if (a != null && b != null)
                                    listOf(MarkupDraft(a, b, note.trim(), color))
                                else emptyList()
                        if (batch.isEmpty()) done(null)
                        else
                            onBatchSave(batch) { problem ->
                                if (problem == null) {
                                    pending.clear()
                                    start = null
                                    end = null
                                    note = ""
                                }
                                done(problem)
                            }
                    }
                }
        )
    }
    fun stageCurrent() {
        val a = start
        val b = end
        if (a != null && b != null && note.isNotBlank())
            pending.add(MarkupDraft(a, b, note.trim(), color))
        dialog = false
        start = null
        end = null
        note = ""
        viewing = null
        error = null
    }
    fun savePending(upload: Boolean = false) {
        saveRequested = true
        uploadRequested = uploadRequested || upload
        error = null
    }
    fun addNext() {
        stageCurrent()
        placing = true
        if (autoSave) savePending()
    }
    fun closeMarkup() {
        if (pending.isNotEmpty() || note.isNotBlank()) discard = true else onClose()
    }
    LaunchedEffect(saving, writing, pending.size, saveRequested, autoSave) {
        if (
            !saving &&
                !writing &&
                pending.isNotEmpty() &&
                error == null &&
                (autoSave || saveRequested)
        ) {
            val snapshot = pending.toList()
            writing = true
            onBatchSave(snapshot) { problem ->
                writing = false
                if (problem == null) {
                    acknowledgeMarkupBatch(pending, snapshot)
                    committed.addAll(snapshot)
                    if (pending.isEmpty()) {
                        saveRequested = false
                        if (uploadRequested) {
                            uploadRequested = false
                            onUploadCloud()
                        }
                    }
                } else {
                    error = problem
                    saveRequested = false
                }
            }
        }
    }
    androidx.activity.compose.BackHandler { if (!saving) closeMarkup() }
    DisposableEffect(view) {
        view.onCameraChanged = { camera = view.transform }
        onDispose { view.onCameraChanged = null }
    }
    val cancellation = remember { GestureCancellation() }
    val inline = dialog && editing == null
    val layout = LocalAppLayout.current
    viewing?.bounds?.let { (a, b) -> MarkupFocus(view, a, b, visibleSize, footer.toFloat(), false) }
    Box(Modifier.fillMaxSize().onSizeChanged { visibleSize = it }) {
        Canvas(
            Modifier.fillMaxSize()
                .padding(bottom = layout.contentBottom)
                .then(
                    if (placing)
                        Modifier.trackCancellation(cancellation).pointerInput(view) {
                            detectDragGestures(
                                onDragStart = {
                                    start = view.transform.model(it.x, it.y)
                                    end = start
                                    error = null
                                },
                                onDragEnd = {
                                    if (cancellation.cancelled) { start = null; end = null }
                                    val a = start
                                    val b = end
                                    if (
                                        a != null &&
                                            b != null &&
                                            abs(a.x - b.x) > 1e-10 &&
                                            abs(a.y - b.y) > 1e-10
                                    ) {
                                        placing = false
                                        dialog = true
                                    }
                                },
                                onDragCancel = {
                                    start = null
                                    end = null
                                },
                            ) { change, _ ->
                                change.consume()
                                end = view.transform.model(change.position.x, change.position.y)
                            }
                        }
                    else Modifier
                )
        ) {
            val previews = committed.toList() + pending.toList()
            val clouds =
                previews.map { it.start to it.end } +
                    listOfNotNull(start?.let { a -> end?.let { a to it } })
            clouds.forEachIndexed { index, points ->
                val a = camera.screen(points.first)
                val b = camera.screen(points.second)
                run {
                    val left = min(a.x, b.x).toFloat()
                    val top = min(a.y, b.y).toFloat()
                    val w = abs(a.x - b.x).toFloat()
                    val h = abs(a.y - b.y).toFloat()
                    val path = Path()
                    path.moveTo(left, top)
                    fun edge(x: Float, y: Float, dx: Float, dy: Float, nx: Float, ny: Float) {
                        for (i in 0..7) {
                            val t = (i + .5f) / 8
                            val depth = hypot(dx, dy) / 8 * .42f
                            path.quadraticTo(
                                x + dx * t + nx * depth,
                                y + dy * t + ny * depth,
                                x + dx * (i + 1) / 8,
                                y + dy * (i + 1) / 8,
                            )
                        }
                    }
                    edge(left, top, w, 0f, 0f, -1f)
                    edge(left + w, top, 0f, h, 1f, 0f)
                    edge(left + w, top + h, -w, 0f, 0f, 1f)
                    edge(left, top + h, 0f, -h, -1f, 0f)
                    path.close()
                    drawPath(
                        path,
                        markupColor(previews.getOrNull(index)?.color ?: color),
                        style = Stroke(2.dp.toPx()),
                    )
                }
            }
        }
        (committed.toList() + pending.toList()).forEach { draft ->
            MarkupPendingNote(draft, camera)
        }
        if (placing && start == null)
            Surface(
                Modifier.align(Alignment.Center).padding(horizontal = layout.edge),
                shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.surface.copy(alpha = .92f),
            ) {
                Text(
                    ui("Bulut oluşturmak için alanı sürükleyin"),
                    Modifier.padding(16.dp),
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                )
            }
        if (!inline)
            Glass(
                Modifier.align(Alignment.BottomCenter)
                    .widthIn(max = layout.dockWidth)
                    .padding(horizontal = layout.edge, vertical = layout.dockBottom)
                    .fillMaxWidth()
                    .onSizeChanged { footer = it.height },
            ) {
                Column(
                    Modifier.padding(12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        error
                            ?: if (viewing != null) ui("Markup görüntüleniyor")
                            else if (saving) ui("İşlem sürüyor…")
                            else if (placing) ui("Bulut için bir alan sürükleyin")
                            else ui("Yeni bir bulut ve not ekleyin")
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        TextButton(
                            onClick = { closeMarkup() },
                            enabled = !saving,
                            modifier = Modifier.weight(1f),
                        ) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Glyph("back")
                                Text(ui("Geri"))
                            }
                        }
                        TextButton(
                            onClick = {
                                listOpen = true
                                listLoading = true
                                listError = null
                                onList { result ->
                                    listLoading = false
                                    result
                                        .onSuccess { entries = it }
                                        .onFailure { listError = it.message ?: ui("Liste okunamadı.") }
                                }
                            },
                            enabled = !saving && pending.isEmpty(),
                            modifier = Modifier.weight(1f),
                        ) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Glyph("menu")
                                Text(ui("Markuplar"))
                            }
                        }
                        TextButton(
                            onClick = { savePending() },
                            enabled = !saving && pending.isNotEmpty(),
                            modifier = Modifier.weight(1f),
                        ) {
                            DockLabel("save", "Kaydet (${pending.size})")
                        }
                        TextButton(
                            onClick = {
                                viewing = null
                                editing = null
                                start = null
                                end = null
                                note = ""
                                color = 1
                                error = null
                                placing = true
                            },
                            modifier = Modifier.weight(1f),
                        ) {
                            DockLabel("cloud", ui("Markup ekle"))
                        }
                    }
                }
            }
    }
    if (inline && start != null && end != null)
        InlineMarkupEditor(
            view,
            camera,
            start!!,
            end!!,
            note,
            color,
            { color = it },
            false,
            error,
            { note = it },
            {
                dialog = false
                start = null
                end = null
                note = ""
                error = null
            },
            {
                stageCurrent()
                placing = false
                savePending()
            },
            {
                stageCurrent()
                placing = false
                savePending(true)
            },
            { addNext() },
            {
                stageCurrent()
                placing = false
                if (autoSave) savePending()
            },
        )
    if (discard)
        AlertDialog(
            onDismissRequest = { discard = false },
            title = { Text(ui("Kaydedilmemiş markuplar var")) },
            text = { Text(ui("Çıkarsanız kaydedilmemiş bulutlar silinir.")) },
            confirmButton = {
                TextButton(
                    onClick = {
                        discard = false
                        onPendingSave(null)
                        onClose()
                    }
                ) {
                    Text(ui("Değişiklikleri bırak"))
                }
            },
            dismissButton = { TextButton(onClick = { discard = false }) { Text(ui("Devam et")) } },
        )
    if (dialog && editing != null)
        Dialog(
            onDismissRequest = { if (!saving) dialog = false },
            properties = DialogProperties(usePlatformDefaultWidth = false),
        ) {
            Surface(
                Modifier.padding(horizontal = layout.edge)
                    .widthIn(max = layout.dockWidth)
                    .fillMaxWidth(),
                shape = MaterialTheme.shapes.extraLarge,
                color = MaterialTheme.colorScheme.surface,
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            if (editing == null) ui("Bulut notu") else ui("Markup düzenle"),
                            Modifier.weight(1f),
                            style = MaterialTheme.typography.titleLarge,
                        )
                        IconButton(onClick = { dialog = false }, enabled = !saving) {
                            Glyph("close")
                        }
                    }
                    OutlinedTextField(
                        value = note,
                        onValueChange = {
                            if (
                                it.toByteArray(Charsets.UTF_8).size <= 2048 &&
                                    !it.contains('\u0000')
                            )
                                note = it
                        },
                        modifier = Modifier.fillMaxWidth(),
                        placeholder = { Text(ui("Notunuzu yazın…")) },
                        minLines = 2,
                        maxLines = 4,
                        enabled = !saving,
                    )
                    error?.let {
                        Text(
                            uiMessage(it),
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (editing != null)
                            TextButton(
                                onClick = {
                                    dialog = false
                                    start = null
                                    end = null
                                    placing = true
                                },
                                enabled = !saving,
                            ) {
                                Text(ui("Bulutu yeniden çiz"))
                            }
                        else
                            Text(
                                ui("Yazı buluta sığdırılır."),
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.weight(1f),
                            )
                        DrawingColorButton(color, !saving) { color = it }
                        TextButton(
                            enabled = note.isNotBlank() && !saving,
                            onClick = {
                                val complete: (String?) -> Unit = { problem ->
                                    if (problem == null) {
                                        committed.clear()
                                        onUploadCloud()
                                        dialog = false
                                        start = null
                                        end = null
                                        note = ""
                                        placing = false
                                        error = null
                                        editing = null
                                    } else error = problem
                                }
                                editing?.let {
                                    onChange(it, start, end, note.trim(), color, false, complete)
                                } ?: onSave(start!!, end!!, note.trim(), color, complete)
                            },
                        ) {
                            DockLabel("cloud", ui("Buluta kaydet"))
                        }
                        Button(
                            enabled = note.isNotBlank() && !saving,
                            onClick = {
                                val complete: (String?) -> Unit = { problem ->
                                    if (problem == null) {
                                        committed.clear()
                                        dialog = false
                                        start = null
                                        end = null
                                        note = ""
                                        placing = false
                                        error = null
                                        editing = null
                                    } else error = problem
                                }
                                editing?.let {
                                    onChange(it, start, end, note.trim(), color, false, complete)
                                } ?: onSave(start!!, end!!, note.trim(), color, complete)
                            },
                        ) {
                            Text(if (saving) ui("Kaydediliyor…") else ui("Kaydet"))
                        }
                    }
                }
            }
        }
    if (listOpen)
        AlertDialog(
            properties = DialogProperties(usePlatformDefaultWidth = false),
            modifier = Modifier.widthIn(max = 640.dp).fillMaxWidth(.94f),
            onDismissRequest = { listOpen = false },
            title = { Text(ui("Markuplar")) },
            text = {
                when {
                    listLoading -> Text(ui("DWG içindeki markuplar okunuyor…"))
                    listError != null -> Text(uiMessage(listError!!))
                    entries.isEmpty() -> Text(ui("Bu dosyada OpenCadCloud ile eklenmiş markup yok."))
                    else ->
                        LazyColumn(Modifier.heightIn(max = layout.contentBottom * 4)) {
                            itemsIndexed(entries, key = { _, entry -> entry.handle }) { index, entry
                                ->
                                Row(
                                    Modifier.fillMaxWidth()
                                        .clickable(enabled = !saving && entry.bounds != null) {
                                            viewing = entry
                                            start = null
                                            end = null
                                            placing = false
                                            dialog = false
                                            listOpen = false
                                        }
                                        .padding(vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            "${index+1}. ${entry.note}",
                                            maxLines = 1,
                                            overflow =
                                                androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            if (entry.createdAt > 0)
                                                java.text.DateFormat.getDateTimeInstance(
                                                        java.text.DateFormat.MEDIUM,
                                                        java.text.DateFormat.SHORT,
                                                    )
                                                    .format(java.util.Date(entry.createdAt * 1000))
                                            else ui("Tarih bilgisi yok"),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    Row {
                                        IconButton(
                                            enabled = !saving,
                                            onClick = {
                                                viewing = null
                                                editing = entry
                                                note = entry.note
                                                color = entry.color
                                                start = null
                                                end = null
                                                error = null
                                                listOpen = false
                                                dialog = true
                                            },
                                        ) {
                                            Glyph("edit")
                                        }
                                        IconButton(
                                            enabled = !saving,
                                            onClick = { deleting = entry },
                                        ) {
                                            Glyph("trash")
                                        }
                                    }
                                }
                                HorizontalDivider()
                            }
                        }
                }
            },
            confirmButton = { TextButton(onClick = { listOpen = false }) { Text(ui("Geri")) } },
        )
    deleting?.let { entry ->
        AlertDialog(
            onDismissRequest = { if (!saving) deleting = null },
            title = { Text(ui("Markup silinsin mi?")) },
            text = { Text(ui("Seçilen bulut ve not aynı DWG’den kaldırılacak.")) },
            confirmButton = {
                TextButton(
                    enabled = !saving,
                    onClick = {
                        onChange(entry, null, null, "", entry.color, true) { problem ->
                            deleting = null
                            if (problem == null) {
                                committed.clear()
                                entries = entries.filterNot { it.handle == entry.handle }
                                if (viewing?.handle == entry.handle) viewing = null
                            } else listError = problem
                        }
                    },
                ) {
                    Text(if (saving) ui("Siliniyor…") else ui("Sil"))
                }
            },
            dismissButton = {
                TextButton(enabled = !saving, onClick = { deleting = null }) { Text(ui("Vazgeç")) }
            },
        )
    }
}
