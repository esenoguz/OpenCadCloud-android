package com.opencadcloud.bench

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal data class ReplyFile(val name: String, val uri: String)

internal fun replyFiles(draft: Map<String, String>): List<ReplyFile> {
    val files = JSONArray(draft["files"] ?: "[]")
    return List(files.length()) { index ->
        val entry = files.getJSONObject(index)
        ReplyFile(entry.getString("name"), entry.getString("uri"))
    }
}

internal fun setReplyFiles(draft: MutableMap<String, String>, files: List<ReplyFile>) {
    draft["files"] =
        JSONArray()
            .apply { files.forEach { put(JSONObject().put("name", it.name).put("uri", it.uri)) } }
            .toString()
}

internal fun replyKey(draft: MutableMap<String, String>, text: String): String {
    val signature = JSONArray().put(text).put(draft["files"].orEmpty()).toString()
    if (draft["submitted"] != signature || draft["requestId"].isNullOrEmpty()) {
        draft["submitted"] = signature
        draft["requestId"] = java.util.UUID.randomUUID().toString().replace("-", "")
    }
    return draft.getValue("requestId")
}

@Composable
internal fun ActivityReply(
    record: LocalRecord,
    client: GatewayClient?,
    draft: MutableMap<String, String>,
    limit: Int,
    busy: Boolean,
    setBusy: (Boolean) -> Unit,
    onError: (String) -> Unit,
    sent: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val enabled =
        !busy && client != null && client.accountId == record.owner && record.remote.isNotBlank()
    var menu by remember { mutableStateOf(false) }
    var camera by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<String?>(null) }
    val files = remember(draft["files"]) { replyFiles(draft) }
    val text = draft["text"].orEmpty()
    fun add(name: String, uri: String) {
        val current = replyFiles(draft)
        if (current.size >= limit) {
            onError(ui("Ek sınırı: {{p0}}", limit))
            return
        }
        if (current.none { it.uri == uri })
            setReplyFiles(
                draft,
                current + ReplyFile(name.replace(Regex("[\\r\\n]"), " ").ifBlank { "File" }, uri),
            )
    }
    fun replace(uri: String, next: String?) {
        draft.remove("upload:$uri")
        setReplyFiles(
            draft,
            files.mapNotNull {
                if (it.uri != uri) it
                else
                    next?.let { value ->
                        ReplyFile(Uri.parse(value).lastPathSegment ?: "Photo.jpg", value)
                    }
            },
        )
    }
    val picker =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            for (uri in uris) {
                if (replyFiles(draft).size >= limit) {
                    onError(ui("Ek sınırı: {{p0}}", limit))
                    break
                }
                runCatching {
                    context.contentResolver.takePersistableUriPermission(
                        uri,
                        android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION,
                    )
                }
                val name =
                    runCatching {
                            context.contentResolver
                                .query(
                                    uri,
                                    arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),
                                    null,
                                    null,
                                    null,
                                )
                                ?.use { if (it.moveToFirst()) it.getString(0) else null }
                        }
                        .getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/') ?: "File"
                add(name, uri.toString())
            }
        }
    val permission =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
            if (it) camera = true
            else onError(ui("Kamera açılamadı. Cihazdan dosya seçebilirsiniz."))
        }
    if (menu)
        AlertDialog(
            onDismissRequest = { menu = false },
            title = { Text(ui("Foto / dosya ekle")) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(
                        {
                            menu = false
                            permission.launch(android.Manifest.permission.CAMERA)
                        },
                        Modifier.fillMaxWidth(),
                    ) {
                        Glyph("photo")
                        Spacer(Modifier.width(8.dp))
                        Text(ui("Kamera ile çek"))
                    }
                    OutlinedButton(
                        {
                            menu = false
                            picker.launch(arrayOf("*/*"))
                        },
                        Modifier.fillMaxWidth(),
                    ) {
                        Glyph("attach")
                        Spacer(Modifier.width(8.dp))
                        Text(ui("Dosya veya fotoğraf seç"))
                    }
                }
            },
            confirmButton = { TextButton({ menu = false }) { Text(ui("Vazgeç")) } },
        )
    if (camera)
        PhotoCamera(
            files.size,
            limit,
            ::add,
            {
                camera = false
                editing = it
            },
            { camera = false },
        )
    editing?.let { uri ->
        PhotoViewer(uri, { editing = null }, { replace(uri, it) }, { replace(uri, null) })
    }
    OutlinedTextField(
        value = text,
        onValueChange = { draft["text"] = it },
        label = { Text(ui("Yeni yanıt")) },
        modifier = Modifier.fillMaxWidth(),
        enabled = enabled,
    )
    if (files.isNotEmpty())
        AttachmentPreview(
            files.joinToString("\n") { it.name },
            files.joinToString("\n") { it.uri },
            onEdit = if (enabled) ({ editing = it }) else null,
            onRemove = if (enabled) ({ replace(it, null) }) else null,
        )
    Row(
        Modifier.fillMaxWidth().padding(top = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Button(
            modifier = Modifier.weight(1f).heightIn(min = 52.dp),
            enabled = enabled && files.size <= limit && (text.isNotBlank() || files.isNotEmpty()),
            onClick = {
                val active = client ?: return@Button
                val request = replyKey(draft, text)
                val version = record.fields["_version"].orEmpty()
                setBusy(true)
                onError("")
                scope.launch {
                    try {
                        val maxBytes =
                            if (files.isEmpty()) 0L
                            else
                                withContext(Dispatchers.IO) {
                                    minOf(
                                        AttachmentCopy.MAX_BYTES,
                                        active.attachmentLimit(record.project),
                                    )
                                }
                        val attachments =
                            files.map { file ->
                                val key = "upload:${file.uri}"
                                draft[key]?.let { JSONObject(it) }
                                    ?: withContext(Dispatchers.IO) {
                                            check(active.accountId == record.owner)
                                            val temp =
                                                File.createTempFile(
                                                    "reply-",
                                                    ".bin",
                                                    context.cacheDir,
                                                )
                                            try {
                                                val source =
                                                    requireNotNull(
                                                        context.contentResolver.openInputStream(
                                                            Uri.parse(file.uri)
                                                        )
                                                    )
                                                source.use { input ->
                                                    temp.outputStream().use {
                                                        AttachmentCopy.copy(input, it, maxBytes)
                                                    }
                                                }
                                                active.uploadRecordAttachment(
                                                    record.kind,
                                                    record.project,
                                                    record.remote,
                                                    file.name,
                                                    temp,
                                                    version,
                                                )
                                            } finally {
                                                temp.delete()
                                            }
                                        }
                                        .also { draft[key] = it.toString() }
                            }
                        withContext(Dispatchers.IO) {
                            check(active.accountId == record.owner)
                            active.appendRecordEvent(
                                record.kind,
                                record.project,
                                record.remote,
                                text,
                                version,
                                request,
                                attachments,
                            )
                        }
                        draft.clear()
                        sent()
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        onError(e.message ?: ui("Kaydedilemedi."))
                    } finally {
                        setBusy(false)
                    }
                }
            },
        ) {
            Glyph("check")
            Spacer(Modifier.width(6.dp))
            Text(ui("Yanıt gönder"))
        }
        OutlinedButton(
            { menu = true },
            modifier = Modifier.weight(1f).heightIn(min = 52.dp),
            enabled = enabled && files.size < limit,
            contentPadding = PaddingValues(horizontal = 8.dp),
        ) {
            Glyph("attach")
            Spacer(Modifier.width(6.dp))
            Text(
                ui("Dosya/fotoğraf ekle") +
                    if (files.isEmpty()) "" else " · ${files.size}/$limit"
            )
        }
    }
}
