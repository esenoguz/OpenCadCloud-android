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

internal class RecordAttachmentActions(
    val openMenu: () -> Unit,
    val dismissMenu: () -> Unit,
    val edit: (String) -> Unit,
    val remove: (String) -> Unit,
)

@Composable
internal fun rememberRecordAttachments(
    identity: String,
    page: String,
    draftKind: String,
    draftFor: (String) -> MutableMap<String, String>,
    attachmentCount: Int,
    attachmentLimit: Int,
    onMessage: (String) -> Unit,
): RecordAttachmentActions {
    val context = androidx.compose.ui.platform.LocalContext.current
    val currentIdentity by rememberUpdatedState(identity)
    val recordDraft = draftFor(draftKind)
    var attachmentMenu by remember { mutableStateOf(false) }
    var cameraOpen by remember { mutableStateOf(false) }
    var editPhoto by remember { mutableStateOf<String?>(null) }
    var attachmentIdentity by rememberSaveable { mutableStateOf("") }
    var attachmentKind by rememberSaveable { mutableStateOf("Issue") }
    // A document picker can finish after a tab switch. Keep its original draft and verify the
    // account and drawing before writing.
    fun addAttachment(name: String, uri: String) {
        if (attachmentIdentity != currentIdentity) {
            onMessage(ui("Oturum veya çizim değişti. Eki yeniden seçin."))
            return
        }
        val draft = draftFor(attachmentKind)
        draft["Ekler"] =
            listOfNotNull(draft["Ekler"]?.takeIf { it.isNotEmpty() }, name).joinToString("\n")
        draft["_attachmentUris"] =
            listOfNotNull(draft["_attachmentUris"]?.takeIf { it.isNotEmpty() }, uri)
                .joinToString("\n")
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
            if (granted && attachmentIdentity == currentIdentity) cameraOpen = true
            else onMessage(ui("Kamera açılamadı. Cihazdan dosya seçebilirsiniz."))
        }
    LaunchedEffect(currentIdentity, page, draftKind) {
        if (page != "new" || attachmentIdentity != currentIdentity || attachmentKind != draftKind) {
            cameraOpen = false
            editPhoto = null
        }
    }
    if (page == "new" && attachmentIdentity == currentIdentity && attachmentKind == draftKind) {
        if (cameraOpen) {
            PhotoCamera(
                attachmentCount,
                attachmentLimit,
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

    return RecordAttachmentActions(
        openMenu = { attachmentMenu = true },
        dismissMenu = { attachmentMenu = false },
        edit = {
            attachmentIdentity = currentIdentity
            attachmentKind = draftKind
            editPhoto = it
        },
        remove = { updatePhoto(it, null) },
    )
}
