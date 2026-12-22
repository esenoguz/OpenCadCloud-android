package com.opencadcloud.bench

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import java.io.File
import kotlinx.coroutines.*

internal fun transferText(tr: String, en: String) = if (AppLanguage.code == "tr") tr else en

@Composable
private fun VersionRow(icon: String, title: String, enabled: Boolean, action: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(enabled = enabled, onClick = action)
        .heightIn(min = 48.dp).padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Glyph(icon, MaterialTheme.colorScheme.primary)
        Spacer(Modifier.width(12.dp))
        Text(title, Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
        Glyph("next", MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun MarkupVersionPicker(
    binding: DraftBinding,
    filename: String,
    client: GatewayClient?,
    existing: List<MarkupEntry>,
    onBack: () -> Unit,
    onImport: (List<MarkupDraft>) -> Unit,
) = key(binding, client) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val date = remember { java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.MEDIUM) }
    var local by remember { mutableStateOf(emptyList<File>()) }
    var project by remember { mutableStateOf("personal") }
    var versions by remember { mutableStateOf(emptyList<CloudDrawing>()) }
    var cloudLoading by remember { mutableStateOf(client != null) }
    var cloudError by remember { mutableStateOf(false) }
    var reading by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    LaunchedEffect(binding, client) {
        local = withContext(Dispatchers.IO) {
            MarkupHistory(context.noBackupFilesDir, binding.uri, markupOwner(context)).versions(binding.revision)
        }
        if (client != null) {
            try {
                val link = withContext(Dispatchers.IO) {
                    DrawingSync(context).markupLink(binding.uri, client.accountId)
                }
                project = link?.first ?: "personal"
                versions = withContext(Dispatchers.IO) {
                    client.markupVersions(project, link?.second, filename)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                cloudError = true
            } finally {
                cloudLoading = false
            }
        }
    }
    fun select(load: suspend () -> List<MarkupEntry>) {
        if (reading) return
        reading = true
        message = ""
        scope.launch {
            try {
                val entries = load()
                val drafts = withContext(Dispatchers.Default) { transferMarkups(entries, existing, binding) }
                if (drafts.isEmpty()) message = transferText("Aktarılacak yeni markup yok.", "No new markups to import.")
                else onImport(drafts)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                message = transferText("Aktarım tamamlanamadı. DWG dosyasını ve bağlantıyı kontrol edin.",
                    "Import failed. Check the DWG and connection.")
            } finally { reading = false }
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) select { readTransferSource(context, binding, local = uri) }
    }
    AlertDialog(
        properties = DialogProperties(usePlatformDefaultWidth = false),
        modifier = Modifier.widthIn(max = 560.dp).fillMaxWidth(.94f),
        onDismissRequest = onBack,
        title = { Text(transferText("Markupları aktar", "Import markups")) },
        text = {
            Column {
                Text(filename, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelLarge)
                Text(transferText("Kaynak sürümü seçin. Bulut ve notlar aynı çizim koordinatlarına eklenir.",
                    "Select a source version. Clouds and notes keep their drawing coordinates."),
                    style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(vertical = 8.dp))
                if (reading) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (message.isNotEmpty()) Text(message, color = MaterialTheme.colorScheme.primary)
                LazyColumn(Modifier.weight(1f, fill = false)) {
                    item { Text(ui("Cihaz"), style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 12.dp)) }
                    items(local, key = { it.name }) { file ->
                        VersionRow("file", date.format(java.util.Date(file.lastModified())), !reading) {
                            select { readTransferSource(context, binding, catalog = file) }
                        }
                    }
                    item {
                        VersionRow("files", ui("Cihazdan seç"), !reading) { picker.launch(arrayOf("*/*")) }
                        HorizontalDivider()
                        Text(ui("Bulut"), style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(vertical = 10.dp))
                        when {
                            client == null -> Text(ui("Dosyalarınızı bulutta yönetmek için giriş yapın."))
                            cloudLoading -> LinearProgressIndicator(Modifier.fillMaxWidth())
                            cloudError -> Text(transferText("Bulut sürümlerine ulaşılamadı.", "Cloud versions unavailable."))
                            versions.isEmpty() -> Text(transferText("Bulutta eşleşen sürüm yok.", "No matching cloud version."))
                        }
                    }
                    items(versions, key = { it.version }) { version ->
                        VersionRow("cloud", "V" + version.number + " · " +
                            android.text.format.Formatter.formatFileSize(context, version.size), !reading) {
                            select { readTransferSource(context, binding, client = client, project = project, drawing = version) }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onBack) { Text(ui("Geri")) } }
    )
}
