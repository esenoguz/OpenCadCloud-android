package com.opencadcloud.bench

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Read-only properties and server-owned activity; drafts are never posted as remote records. */
@Composable
internal fun RecordDetails(
    record: LocalRecord,
    client: GatewayClient?,
    outbox: RecordOutbox,
    drawing: DraftBinding?,
    onVisit: ((PinTarget) -> Unit)?,
    online: Boolean,
) {
    // A reconnect or a different pending receipt requires a fresh review.
    var revision by remember(record.id, client) { mutableIntStateOf(0) }
    var recovery by remember(record, client, online, revision) {
        mutableStateOf<List<LocalRecord>?>(null)
    }
    var activity by remember(record.id, client) { mutableStateOf(false) }
    val uncertain = record.phase == "uncertain"
    var remote by remember(record.id, client, record.remote, record.phase, record.fields["_version"],
        uncertain && online, if (uncertain) revision else 0) { mutableStateOf<JSONObject?>(null) }
    val replyDraft =
        rememberRecordDraft(
            "reply:${record.owner}:${record.project}:${record.remote.ifBlank { record.id }}"
        )
    var attachmentLimit by remember(record.project, client) { mutableIntStateOf(10) }
    var error by remember(record.id, client) { mutableStateOf("") }
    var busy by remember(record.id, client) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val context = androidx.compose.ui.platform.LocalContext.current
    var principals by
        remember(record.project, client) { mutableStateOf<List<RecordPrincipal>>(emptyList()) }
    fun openAttachment(attachment: JSONObject) {
        val activeClient = client ?: return
        scope.launch {
            busy = true
            try {
                openSharedAttachment(
                    context.cacheDir,
                    attachment.optString("name", "attachment"),
                    download = { file ->
                        activeClient.downloadAttachment(record.project, attachment.getString("id"), file)
                    },
                ) { file ->
                    val uri =
                        androidx.core.content.FileProvider.getUriForFile(
                            context,
                            "${context.packageName}.files",
                            file,
                        )
                    context.startActivity(
                        android.content.Intent.createChooser(
                            android.content
                                .Intent(android.content.Intent.ACTION_VIEW)
                                .setDataAndType(
                                    uri,
                                    attachment.optString("mime", "application/octet-stream"),
                                )
                                .addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION),
                            ui("Aç"),
                        )
                    )
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                error = e.message.orEmpty()
            } finally {
                busy = false
            }
        }
    }

    val connected = client != null && record.remote.isNotBlank() && record.owner == client.accountId
    LaunchedEffect(
        record.id,
        record.remote,
        record.phase,
        record.fields["_version"],
        client,
        revision,
        online,
    ) {
        if (connected && online) {
            busy = true
            try {
                principals =
                    withContext(Dispatchers.IO) {
                            runCatching { client!!.recordChoices(record.project) }.getOrNull()
                        }
                        .let { choices ->
                            attachmentLimit = choices?.attachmentCount ?: 10
                            choices?.principals.orEmpty()
                        }
                remote =
                    withContext(Dispatchers.IO) {
                        client!!.readRecord(
                            record.kind,
                            record.project,
                            record.remote,
                            record.fields["_version"].orEmpty(),
                        ).also {
                            if (uncertain) AttachmentReview.capture(record, it)
                        }
                    }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: java.net.UnknownHostException) {
                error = ui("Sunucu bulunamadı. Adresi ve bağlantını kontrol et.")
            } catch (e: Exception) {
                error = e.message.orEmpty()
            } finally {
                busy = false
            }
        }
    }
    val knownRecord = record.remote.isNotBlank()
    val canReview = uncertain && online && client != null && record.owner == client.accountId
    if (uncertain && client != null && record.owner == client.accountId) {
        TextButton(
            enabled = !busy && canReview,
            onClick = {
                if (knownRecord && remote == null) {
                    error = ""
                    revision++
                } else if (knownRecord) {
                    // A lost attachment receipt can never justify creating or choosing a new record.
                    recovery = emptyList()
                } else scope.launch {
                    busy = true
                    try {
                        recovery =
                            withContext(Dispatchers.IO) {
                                record.recoveryCandidates(client)
                            }
                    } catch (e: Exception) {
                        error = e.message.orEmpty()
                    } finally {
                        busy = false
                    }
                }
            },
        ) {
            Text(ui("Sunucu kaydını kontrol et"))
        }
    }
    if (canReview) recovery?.let { candidates ->
        fun resolve(target: LocalRecord?) {
            val review = if (knownRecord) {
                val item = remote ?: return
                AttachmentReview.capture(record, item)
            } else null
            scope.launch {
                busy = true
                try {
                    error = ""
                    outbox.reconcile(client!!, record.id, target, review)
                    recovery = null
                    outbox.sync(client)
                } catch (_: ReviewChanged) {
                    recovery = null
                    error = ui("Sunucu kaydını kontrol et")
                    revision++
                } catch (e: Exception) {
                    error = e.message.orEmpty()
                } finally {
                    busy = false
                }
            }
        }
        AlertDialog(
            onDismissRequest = { if (!busy) recovery = null },
            title = { Text(if (knownRecord) ui("Sunucu kaydını kontrol et") else ui("Sunucudaki kayıtla eşleştir")) },
            text = {
                androidx.compose.foundation.lazy.LazyColumn(Modifier.heightIn(max = 320.dp)) {
                    if (knownRecord) {
                        val index = record.fields["_attachmentUris"].orEmpty().lines()
                            .filter(String::isNotBlank).indexOfFirst { it !in record.uploaded }
                        val name = record.fields["Ekler"].orEmpty().lines().getOrNull(index)
                        item {
                            Text(ui("Yanıt alınamadı; tekrar gönderilmedi."))
                            if (!name.isNullOrBlank()) Text(name)
                            Text(ui("Ekler"), style = MaterialTheme.typography.titleMedium)
                        }
                        val attachments = remote?.optJSONArray("attachments")
                        items(attachments?.length() ?: 0) { i ->
                            Text(attachments!!.getJSONObject(i).optString("name"))
                        }
                    }
                    items(candidates.size) { i ->
                        val candidate = candidates[i]
                        TextButton(enabled = !busy, onClick = { resolve(candidate) }) {
                            Text("#${candidate.number} ${candidate.fields["Başlık"].orEmpty()}")
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(enabled = !busy, onClick = { resolve(null) }) {
                    Text(if (knownRecord) ui("Yeniden dene") else ui("Listede yok; yeni kayıt oluştur"))
                }
            },
            dismissButton = {
                TextButton(enabled = !busy, onClick = { recovery = null }) { Text(ui("Vazgeç")) }
            },
        )
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(
            selected = !activity,
            onClick = { activity = false },
            label = { Text(ui("Detaylar")) },
        )
        FilterChip(
            selected = activity,
            onClick = { activity = true },
            label = { Text(ui("Aktivite")) },
        )
        if (onVisit != null) relatedName(record)?.let { name ->
            AssistChip(
                enabled = !busy,
                modifier = Modifier.weight(1f, fill = false),
                onClick = {
                    busy = true
                    error = ""
                    scope.launch {
                        var result: PinTarget? = null
                        try {
                            withContext(Dispatchers.IO) {
                                result =
                                    resolvePin(context.applicationContext, record, client, drawing)
                            }
                            onVisit(requireNotNull(result))
                            result = null
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            error =
                                e.message ?: ui("Çizim açılamadı")
                        } finally {
                            result?.clearTemp()
                            busy = false
                        }
                    }
                },
                leadingIcon = { Glyph("pin") },
                label = {
                    Text(
                        ui("İlgili doküman: {{p0}}", name),
                        maxLines = 2,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    )
                },
            )
        }
    }
    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
    if (error.isNotBlank()) {
        Text(uiMessage(error), color = MaterialTheme.colorScheme.error)
        TextButton(
            onClick = {
                error = ""
                revision++
            }
        ) {
            Text(ui("Yeniden dene"))
        }
    }
    val kind = when (record.kind) {
        "Görev" -> "task"
        "Not" -> "note"
        else -> "issue"
    }
    val version = if (kind == "issue") record.fields["_version"].orEmpty() else ""
    if (!activity) {
        if (connected && client != null) {
            val title = remote?.optString("title").orEmpty().ifBlank { record.fields["Başlık"].orEmpty() }
            ReportContent(client, record.project, ReportTarget(kind, record.remote, title, version))
        }
        val localNote = record.kind == "Not" && record.remote.isBlank()
        val fields = if (localNote) {
            listOf("Başlık" to "", "Not metni" to "")
        } else {
            listOf(
                "Başlık" to "title",
                "Açıklama" to "description",
                "Öncelik" to "priority",
                "Şirket" to "company",
                "Tür" to "type",
                "Konum" to "location",
                "Konum ayrıntıları" to "locationDetails",
                "Atananlar" to "",
                "Başlangıç tarihi" to "startDate",
                "Son tarih" to "due",
            )
        }
        fields.chunked(if (localNote) 1 else 2).forEach { pair ->
            Row(
                Modifier.fillMaxWidth().padding(vertical = 5.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                pair.forEach { (label, key) ->
                    val value =
                        if (label == "Atananlar" && remote != null) {
                            val values = remote!!.optJSONArray("assignments")
                            (0 until (values?.length() ?: 0))
                                .map { i ->
                                    val a = values!!.getJSONObject(i)
                                    principals
                                        .firstOrNull {
                                            it.type == a.optString("type") &&
                                                it.id == a.optString("id")
                                        }
                                        ?.label ?: a.optString("id")
                                }
                                .joinToString(", ")
                        } else if (key.isNotBlank() && remote?.has(key) == true)
                            remote!!.optString(key)
                        else if (label == "Atananlar" && record.project == "personal" &&
                            record.fields[label] == "Çevrimdışı") ui("Hesabım")
                        else record.fields[label].orEmpty()
                    Surface(
                        Modifier.weight(1f),
                        shape = MaterialTheme.shapes.medium,
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = .35f),
                    ) {
                        Column(Modifier.padding(12.dp)) {
                            Text(
                                ui(label),
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Spacer(Modifier.height(6.dp))
                            Text(value.ifBlank { ui("Belirtilmedi") }, fontSize = 14.sp)
                        }
                    }
                }
            }
        }
        val names = record.fields["Ekler"].orEmpty()
        val uris = record.fields["_attachmentUris"].orEmpty()
        val items = remote?.optJSONArray("attachments")
        val documents = remember(items, record.uploaded, names, uris) {
            val shown = names.lines().filter { it.isNotBlank() }.zip(uris.lines()).map { it.second }
            linkedDocuments(items, record.uploaded).filterKeys { it in shown }
        }
        if (uris.isNotBlank() || (items?.length() ?: 0) > 0) {
            Text(ui("Ekler"), Modifier.padding(top = 12.dp), style = MaterialTheme.typography.titleMedium)
        }
        if (uris.isNotBlank()) {
            val downloads = mutableMapOf<String, () -> Unit>()
            if (connected && online && items != null) {
                val byId = (0 until items.length()).map { items.getJSONObject(it) }.associateBy { it.optString("id") }
                documents.forEach { (uri, id) ->
                    byId[id]?.let { item -> downloads[uri] = { openAttachment(item) } }
                }
            }
            AttachmentPreview(names, uris, downloads = downloads)
        }
        if (items != null) {
            ServerAttachments(
                items, record, client, ::openAttachment, local = true,
                hiddenDocuments = documents.values,
            )
        }
    } else {
        val events = remote?.optJSONArray("events")
        if (events == null || events.length() == 0) Text(ui("Henüz kayıt yok."))
        if (events != null)
            for (i in 0 until events.length()) {
                val event = events.getJSONObject(i)
                Surface(
                    Modifier.fillMaxWidth().padding(vertical = 5.dp),
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = .35f),
                ) {
                    Column(Modifier.padding(12.dp)) {
                        Text(
                            event.optString("author") + " · " + event.optString("at"),
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(event.optString("text"))
                        if (connected && client != null && kind != "note") {
                            val label = event.optString("author") + " · " + event.optString("text")
                            ReportContent(client, record.project, ReportTarget(
                                "comment", event.optString("id"), label, version, kind, record.remote,
                            ))
                        }
                        val attachments = event.optJSONArray("attachments")
                        if (attachments != null)
                            ServerAttachments(attachments, record, client, ::openAttachment)
                    }
                }
            }
        key(record.owner, record.project, record.remote) {
            ActivityReply(
                record,
                client,
                replyDraft,
                attachmentLimit,
                busy,
                { busy = it },
                { error = it },
                { revision++ },
            )
        }
        if (!connected) Text(ui("Senkronizasyon için giriş yapın"), fontSize = 12.sp)
    }
}
