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
internal fun RecordDetails(record: LocalRecord, client: GatewayClient?, outbox: RecordOutbox) {
    var recovery by remember(record.id, client) { mutableStateOf<List<LocalRecord>?>(null) }
    var activity by remember(record.id, client) { mutableStateOf(false) }
    var remote by remember(record.id, client) { mutableStateOf<JSONObject?>(null) }
    val replyDraft =
        rememberRecordDraft(
            "reply:${record.owner}:${record.project}:${record.remote.ifBlank { record.id }}"
        )
    var message by remember(record.id, client) { mutableStateOf(replyDraft["text"].orEmpty()) }
    SideEffect { replyDraft["text"] = message }
    var error by remember(record.id, client) { mutableStateOf("") }
    var busy by remember(record.id, client) { mutableStateOf(false) }
    var revision by remember(record.id, client) { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
    val context = androidx.compose.ui.platform.LocalContext.current
    var principals by
        remember(record.project, client) { mutableStateOf<List<RecordPrincipal>>(emptyList()) }
    fun openAttachment(attachment: JSONObject) {
        val activeClient = client ?: return
        scope.launch {
            busy = true
            try {
                val file =
                    withContext(Dispatchers.IO) {
                        val directory =
                            java.io
                                .File(
                                    context.cacheDir,
                                    "shared-drawings/${java.util.UUID.randomUUID()}",
                                )
                                .apply { mkdirs() }
                        val name =
                            attachment
                                .optString("name", "attachment")
                                .substringAfterLast('/')
                                .substringAfterLast('\\')
                                .ifBlank { "attachment" }
                        java.io.File(directory, name).also {
                            activeClient.downloadAttachment(
                                record.project,
                                attachment.getString("id"),
                                it,
                            )
                        }
                    }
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
    ) {
        if (connected) {
            busy = true
            try {
                principals =
                    withContext(Dispatchers.IO) {
                        runCatching { client!!.recordChoices(record.project).principals }
                            .getOrDefault(emptyList())
                    }
                remote =
                    withContext(Dispatchers.IO) {
                        client!!.readRecord(
                            record.kind,
                            record.project,
                            record.remote,
                            record.fields["_version"].orEmpty(),
                        )
                    }
            } catch (e: Exception) {
                error = e.message.orEmpty()
            } finally {
                busy = false
            }
        }
    }
    if (record.phase == "uncertain" && client != null) {
        TextButton(
            enabled = !busy,
            onClick = {
                scope.launch {
                    busy = true
                    try {
                        recovery =
                            withContext(Dispatchers.IO) {
                                client.listRecords(record.kind, record.project)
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
    recovery?.let { candidates ->
        fun resolve(target: LocalRecord?) {
            scope.launch {
                busy = true
                try {
                    outbox.reconcile(client!!, record.id, target)
                    recovery = null
                    outbox.sync(client)
                } catch (e: Exception) {
                    error = e.message.orEmpty()
                } finally {
                    busy = false
                }
            }
        }
        AlertDialog(
            onDismissRequest = { if (!busy) recovery = null },
            title = { Text(ui("Sunucudaki kayıtla eşleştir")) },
            text = {
                androidx.compose.foundation.lazy.LazyColumn(Modifier.heightIn(max = 320.dp)) {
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
                    Text(ui("Listede yok; yeni kayıt oluştur"))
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
    if (!activity) {
        val fields =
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
        fields.chunked(2).forEach { pair ->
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
        remote?.optJSONArray("attachments")?.let { attachments ->
            for (i in 0 until attachments.length()) TextButton(
                enabled = !busy,
                onClick = { openAttachment(attachments.getJSONObject(i)) },
            ) {
                Text(attachments.getJSONObject(i).optString("name"))
            }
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
                        val attachments = event.optJSONArray("attachments")
                        if (attachments != null)
                            for (j in 0 until attachments.length()) TextButton(
                                enabled = !busy,
                                onClick = { openAttachment(attachments.getJSONObject(j)) },
                            ) {
                                Glyph("attachment")
                                Text(
                                    attachments.getJSONObject(j).optString("name"),
                                    fontSize = 12.sp,
                                )
                            }
                    }
                }
            }
        OutlinedTextField(
            value = message,
            onValueChange = { message = it },
            label = { Text(ui("Yeni yanıt")) },
            modifier = Modifier.fillMaxWidth(),
            enabled = connected && !busy,
        )
        Button(
            enabled = connected && !busy && message.isNotBlank(),
            onClick = {
                busy = true
                error = ""
                val text = message
                if (replyDraft["submitted"] != text) {
                    replyDraft["submitted"] = text
                    replyDraft["requestId"] =
                        java.util.UUID.randomUUID().toString().replace("-", "")
                }
                val requestId = replyDraft.getValue("requestId")
                scope.launch {
                    try {
                        withContext(Dispatchers.IO) {
                            client!!.appendRecordEvent(
                                record.kind,
                                record.project,
                                record.remote,
                                text,
                                record.fields["_version"].orEmpty(),
                                requestId,
                            )
                        }
                        message = ""
                        replyDraft.remove("submitted")
                        replyDraft.remove("requestId")
                        revision++
                    } catch (e: Exception) {
                        error = e.message.orEmpty()
                    } finally {
                        busy = false
                    }
                }
            },
        ) {
            Glyph("check")
            Spacer(Modifier.width(8.dp))
            Text(ui("Yanıt gönder"))
        }
        if (!connected) Text(ui("Senkronizasyon için giriş yapın"), fontSize = 12.sp)
    }
}
