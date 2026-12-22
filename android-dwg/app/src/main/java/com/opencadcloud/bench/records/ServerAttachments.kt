package com.opencadcloud.bench

import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal fun isPhotoAttachment(item: JSONObject) =
    item.optString("mime").startsWith("image/", true) ||
        item.optString("name").substringAfterLast('.').lowercase() in
            setOf("jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "heif")

/** Fetch only visible photos. Never reuse cache paths across records or accounts. */
@Composable
internal fun ServerAttachments(
    items: JSONArray,
    record: LocalRecord,
    client: GatewayClient?,
    open: (JSONObject) -> Unit,
    local: Boolean = false,
) {
    val context = LocalContext.current
    val attachments =
        remember(items, record) {
            val known =
                if (local)
                    record.uploaded
                        .mapNotNull { (uri, meta) ->
                            val id = runCatching { JSONObject(meta).getString("id") }.getOrNull()
                            id?.takeIf { File(Uri.parse(uri).path.orEmpty()).isFile }
                        }
                        .toSet()
                else emptySet()
            List(items.length()) { items.getJSONObject(it) }
                .filter { !isPhotoAttachment(it) || it.optString("id") !in known }
        }
    val photos = attachments.filter(::isPhotoAttachment)
    var page by remember(items) { mutableIntStateOf(0) }
    var retry by remember(items) { mutableIntStateOf(0) }
    if (client != null && photos.isNotEmpty() && client.accountId == record.owner) {
        val visible = photos.chunked(3)
        val current = page.coerceAtMost(visible.lastIndex)
        key(client, record.owner, record.project, items, current, retry) {
            val files = remember { mutableStateListOf<Pair<String, String>>() }
            var selected by remember { mutableStateOf<File?>(null) }
            var original by remember { mutableStateOf<File?>(null) }
            var failed by remember { mutableStateOf(false) }
            var loading by remember { mutableStateOf(true) }
            val dir = remember {
                File(context.cacheDir, "record-preview/${java.util.UUID.randomUUID()}")
            }
            LaunchedEffect(Unit) {
                try {
                    for ((index, item) in visible[current].withIndex()) {
                        val target = File(dir, "$index")
                        try {
                            withContext(Dispatchers.IO) {
                                check(client.accountId == record.owner)
                                dir.mkdirs()
                                try {
                                    client.downloadAttachment(
                                        record.project,
                                        item.getString("id"),
                                        target,
                                        thumbnail = true,
                                    )
                                } catch (e: GatewayFailure) {
                                    if (e.status !in listOf(400, 404, 415, 422)) throw e
                                    client.downloadAttachment(
                                        record.project,
                                        item.getString("id"),
                                        target,
                                    )
                                }
                            }
                            val name =
                                item.optString("name").replace(Regex("[\\r\\n]"), " ").ifBlank {
                                    "Photo"
                                }
                            files.add(name to target.absolutePath)
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            failed = true
                        }
                    }
                    loading = false
                    kotlinx.coroutines.awaitCancellation()
                } finally {
                    withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                        dir.listFiles()?.forEach { it.delete() }
                        dir.delete()
                    }
                }
            }
            if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            selected?.let { preview ->
                val index = preview.name.toInt()
                val item = visible[current][index]
                LaunchedEffect(preview) {
                    val full = File.createTempFile("full-", ".img", dir)
                    try {
                        withContext(Dispatchers.IO) {
                            check(client.accountId == record.owner)
                            client.downloadAttachment(record.project, item.getString("id"), full)
                        }
                        original = full
                        kotlinx.coroutines.awaitCancellation()
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        failed = true
                    } finally {
                        full.delete()
                    }
                }
                PhotoViewer(
                    (original ?: preview).absolutePath,
                    {
                        selected = null
                        original = null
                    },
                )
            }
            if (files.isNotEmpty())
                AttachmentPreview(
                    "",
                    "",
                    previews = files.toList(),
                    onView = { path -> selected = File(path) },
                )
            if (failed) TextButton({ retry++ }) { Text(ui("Yeniden dene")) }
        }
        if (visible.size > 1)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton({ page = current - 1 }, enabled = current > 0) { Text(ui(" Önceki")) }
                Text("${current+1} / ${visible.size}", Modifier.padding(top = 12.dp))
                TextButton({ page = current + 1 }, enabled = current < visible.lastIndex) {
                    Text(ui("Sonraki"))
                }
            }
    }
    attachments.filterNot(::isPhotoAttachment).forEach { item ->
        TextButton({ open(item) }) { Text(item.optString("name")) }
    }
}
