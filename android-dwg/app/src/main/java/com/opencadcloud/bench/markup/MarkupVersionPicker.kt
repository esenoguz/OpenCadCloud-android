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
) = key(binding) {
    SessionVersionPicker(binding, filename, client, existing, onBack, onImport)
}

@Composable
private fun SessionVersionPicker(
    binding: DraftBinding,
    filename: String,
    client: GatewayClient?,
    existing: List<MarkupEntry>,
    onBack: () -> Unit,
    onImport: (List<MarkupDraft>) -> Unit,
) {
    val context = LocalContext.current.applicationContext
    val store = remember { CloudSessionStore(context) }
    val generation = remember { CloudSessionStore.changes.value }
    val revision = remember { store.sessionRevision() }
    val initialClient = remember { client }
    val observed by CloudSessionStore.changes.collectAsState()
    var access by remember { mutableStateOf<MarkupSession?>(null) }
    if (generation != observed || client !== initialClient || revision != store.sessionRevision()) {
        LaunchedEffect(Unit) { onBack() }
        return
    }
    LaunchedEffect(access) {
        val expires = access?.expires ?: return@LaunchedEffect
        if (expires != Long.MAX_VALUE) {
            delay((expires - System.currentTimeMillis()).coerceAtLeast(0L))
            onBack()
        }
    }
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
        val session = withContext(Dispatchers.IO) { store.markupSession(revision, generation) }
        if (session == null || (client != null && client.accountId != session.owner)) {
            onBack()
            return@LaunchedEffect
        }
        access = session
        val rows = withContext(Dispatchers.IO) {
            if (session.current()) MarkupHistory(context, binding.uri, session.owner)
                .versions(binding.revision) else emptyList()
        }
        if (!session.current()) {
            onBack()
            return@LaunchedEffect
        }
        local = rows
        if (client != null) {
            try {
                val link = withContext(Dispatchers.IO) {
                    DrawingSync(context).markupLink(binding.uri, client.accountId)
                }
                project = link?.first ?: "personal"
                val remote = withContext(Dispatchers.IO) {
                    check(session.current())
                    client.markupVersions(project, link?.second, filename)
                }
                if (session.current()) versions = remote else onBack()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                cloudError = true
            } finally {
                cloudLoading = false
            }
        }
    }
    fun select(load: suspend (MarkupSession) -> List<MarkupEntry>) {
        val session = access ?: return
        if (!session.current()) return onBack()
        if (reading) return
        reading = true
        message = ""
        scope.launch {
            try {
                val entries = load(session)
                val drafts = withContext(Dispatchers.Default) { transferMarkups(entries, existing, binding) }
                ensureActive()
                session.publish {
                    if (drafts.isEmpty()) message = ui("Aktarılacak yeni markup yok.")
                    else onImport(drafts)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (!session.current()) onBack()
                else message = ui("Aktarım tamamlanamadı. DWG dosyasını ve bağlantıyı kontrol edin.")
            } finally { reading = false }
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) select { readTransferSource(context, binding, it, local = uri) }
    }
    AlertDialog(
        properties = DialogProperties(usePlatformDefaultWidth = false),
        modifier = Modifier.widthIn(max = 560.dp).fillMaxWidth(.94f),
        onDismissRequest = onBack,
        title = { Text(ui("Markupları aktar")) },
        text = {
            Column {
                Text(documentLabel(binding.uri, filename, rememberDrawingTimeFormat()), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelLarge)
                Text(ui("Kaynak sürümü seçin. Bulut ve notlar aynı çizim koordinatlarına eklenir."),
                    style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(vertical = 8.dp))
                if (reading) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (message.isNotEmpty()) Text(message, color = MaterialTheme.colorScheme.primary)
                LazyColumn(Modifier.weight(1f, fill = false)) {
                    item { Text(ui("Cihaz"), style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 12.dp)) }
                    items(local, key = { it.name }) { file ->
                        VersionRow("file", date.format(java.util.Date(file.lastModified())), !reading) {
                            select { readTransferSource(context, binding, it, catalog = file) }
                        }
                    }
                    item {
                        VersionRow("files", ui("Cihazdan seç"), access != null && !reading) { picker.launch(arrayOf("*/*")) }
                        HorizontalDivider()
                        Text(ui("Bulut"), style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(vertical = 10.dp))
                        when {
                            client == null -> Text(ui("Dosyalarınızı bulutta yönetmek için giriş yapın."))
                            cloudLoading -> LinearProgressIndicator(Modifier.fillMaxWidth())
                            cloudError -> Text(ui("Bulut sürümlerine ulaşılamadı."))
                            versions.isEmpty() -> Text(ui("Bulutta eşleşen sürüm yok."))
                        }
                    }
                    items(versions, key = { it.version }) { version ->
                        VersionRow("cloud", "V" + version.number + " · " +
                            android.text.format.Formatter.formatFileSize(context, version.size), !reading) {
                            select { readTransferSource(context, binding, it, client = client, project = project, drawing = version) }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onBack) { Text(ui("Geri")) } }
    )
}
