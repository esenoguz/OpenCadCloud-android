package com.opencadcloud.bench

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

internal data class RecordAttachmentTarget(
    val account: String?, val drawing: String?, val revision: String?, val kind: String,
    val editingId: String?, val remoteId: String?, val project: String?,
) : java.io.Serializable

// Read the live draft on each selection. Compose may not recompose between files.
internal fun MutableMap<String, String>.appendRecordFile(uri: String, limit: Int?, name: () -> String): Boolean {
    val files = this["_attachmentUris"].orEmpty().lines().filter(String::isNotBlank)
    if (uri in files) return true
    if (limit != null && files.size >= limit) return false
    val title = name().replace('\r', ' ').replace('\n', ' ').ifBlank { ui("Ek") }
    this["Ekler"] = listOfNotNull(this["Ekler"]?.takeIf(String::isNotEmpty), title).joinToString("\n")
    this["_attachmentUris"] = (files + uri).joinToString("\n")
    return true
}

internal class RecordAttachmentActions(
    val openMenu: () -> Unit,
    val dismissMenu: () -> Unit,
    val edit: (String) -> Unit,
    val remove: (String) -> Unit,
)

@Composable
internal fun rememberRecordAttachments(
    target: RecordAttachmentTarget?,
    recordDraft: MutableMap<String, String>,
    attachmentCount: Int,
    attachmentLimit: Int?,
    onMessage: (String) -> Unit,
): RecordAttachmentActions {
    val context = androidx.compose.ui.platform.LocalContext.current
    val current by rememberUpdatedState(target)
    var attachmentMenu by remember(target) { mutableStateOf(false) }
    var cameraOpen by remember { mutableStateOf(false) }
    var editPhoto by remember { mutableStateOf<String?>(null) }
    var openedFor by rememberSaveable { mutableStateOf<RecordAttachmentTarget?>(null) }
    var pickedFor by rememberSaveable { mutableStateOf<RecordAttachmentTarget?>(null) }
    fun stillOpen() = current != null && openedFor == current
    fun addAttachment(name: String, uri: String) {
        if (!stillOpen()) onMessage(ui("Oturum veya çizim değişti. Eki yeniden seçin."))
        else if (!recordDraft.appendRecordFile(uri, attachmentLimit) { name })
            onMessage(ui("Ek sınırı: {{p0}}", attachmentLimit))
    }
    fun updatePhoto(uri: String, replacement: String?) {
        val names = recordDraft["Ekler"].orEmpty().lines().toMutableList()
        val values = recordDraft["_attachmentUris"].orEmpty().lines().toMutableList()
        val index = values.indexOf(uri)
        if (index !in names.indices) return
        if (replacement == null) {
            names.removeAt(index)
            values.removeAt(index)
        } else {
            names[index] = android.net.Uri.parse(replacement).lastPathSegment ?: "Foto.jpg"
            values[index] = replacement
        }
        recordDraft["Ekler"] = names.joinToString("\n")
        recordDraft["_attachmentUris"] = values.joinToString("\n")
    }
    val permission =
        androidx.activity.compose.rememberLauncherForActivityResult(
            androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
        ) { granted ->
            if (granted && stillOpen()) cameraOpen = true
            else onMessage(ui("Kamera açılamadı. Cihazdan dosya seçebilirsiniz."))
        }
    LaunchedEffect(target) {
        if (!stillOpen()) {
            cameraOpen = false
            editPhoto = null
        }
    }
    if (stillOpen()) {
        if (cameraOpen) {
            PhotoCamera(
                attachmentCount,
                attachmentLimit ?: 10,
                ::addAttachment,
                {
                    cameraOpen = false
                    editPhoto = it
                },
                { cameraOpen = false },
            )
        }
        editPhoto?.let { uri ->
            key(uri) {
                PhotoViewer(
                    uri,
                    { editPhoto = null },
                    { updatePhoto(uri, it) },
                    { updatePhoto(uri, null) },
                )
            }
        }
    }
    val attachments =
        androidx.activity.compose.rememberLauncherForActivityResult(
            androidx.activity.result.contract.ActivityResultContracts.OpenMultipleDocuments()
        ) { uris ->
            val requested = pickedFor
            pickedFor = null
            if (uris.isNotEmpty() && (requested == null || requested != current)) {
                onMessage(ui("Oturum veya çizim değişti. Eki yeniden seçin."))
                return@rememberLauncherForActivityResult
            }
            val resolver = context.contentResolver
            for (uri in uris) {
                val added = recordDraft.appendRecordFile(uri.toString(), attachmentLimit) {
                    runCatching {
                        resolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    runCatching {
                        resolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)
                            ?.use { if (it.moveToFirst()) it.getString(0) else null }
                    }.getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/') ?: ui("Ek")
                }
                if (!added) {
                    onMessage(ui("Ek sınırı: {{p0}}", attachmentLimit))
                    break
                }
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
                            openedFor = current
                            permission.launch(android.Manifest.permission.CAMERA)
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
                            pickedFor = current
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

    return RecordAttachmentActions(
        openMenu = { attachmentMenu = true },
        dismissMenu = { attachmentMenu = false },
        edit = {
            openedFor = current
            editPhoto = it
        },
        remove = { updatePhoto(it, null) },
    )
}
