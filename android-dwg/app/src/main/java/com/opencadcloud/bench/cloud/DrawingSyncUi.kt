package com.opencadcloud.bench

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.*

@Composable
internal fun DrawingSyncStatus(client: GatewayClient?) {
    val context = LocalContext.current.applicationContext
    val sync = remember(context) { DrawingSync(context) }
    val scope = rememberCoroutineScope()
    var status by remember(client) { mutableStateOf("") }
    var conflicts by remember(client) { mutableStateOf(emptyList<SyncConflictEntry>()) }
    var selected by remember(client) { mutableStateOf<SyncConflictEntry?>(null) }
    LaunchedEffect(client, AppLanguage.code) {
        selected = null
        if (client == null) {
            status = ""
            conflicts = emptyList()
            return@LaunchedEffect
        }
        DrawingSync.linkChanges.collect {
            val result = withContext(Dispatchers.IO) { sync.status() to sync.conflicts() }
            status = result.first
            conflicts = result.second
            if (selected != null && conflicts.none { it == selected }) selected = null
        }
    }
    if (status.isNotEmpty()) Text(uiMessage(status), style = MaterialTheme.typography.bodySmall)
    conflicts.forEach { item ->
        TextButton(
            onClick = {
                selected = item
            }
        ) {
            Text(ui("{{p0}} · Sürüm seç", item.name))
        }
    }
    selected?.let { item ->
        var head by remember(item) { mutableStateOf<CloudDrawing?>(null) }
        var error by remember(item) { mutableStateOf("") }
        var working by remember(item) { mutableStateOf(true) }
        LaunchedEffect(item, client) {
            val session = client ?: return@LaunchedEffect
            try {
                head = withContext(Dispatchers.IO) {
                    if (item.linkedFile != null) {
                        session.versionDetails(item.project, session.syncHead(item.project, item.linkedFile))
                    } else matchingDrawing(session.drawings(item.project, item.folder), item.name)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                error = failure.message ?: ui("Sürüm bulunamadı.")
            } finally {
                working = false
            }
        }
        fun resolve(local: Boolean, approved: CloudDrawing?, name: String = "") {
            val session = client ?: return
            working = true
            scope.launch {
                try {
                    withContext(Dispatchers.IO) { sync.resolve(session, item, local, approved, name) }
                    selected = null
                } catch (e: Exception) {
                    error = e.message ?: ui("İşlem tamamlanamadı.")
                } finally {
                    working = false
                }
            }
        }
        RevisionDialog(
            item.name, head, item.linkedFile != null, working, error,
            onDismiss = { selected = null },
            onApprove = { resolve(true, head) },
            onRename = { resolve(true, null, it) },
            onUseCloud = { resolve(false, head) },
        )
    }
}

/** The version on screen is the optimistic concurrency token. Approval never refreshes it. */
@Composable
internal fun RevisionDialog(
    filename: String, head: CloudDrawing?, linked: Boolean, working: Boolean, error: String,
    onDismiss: () -> Unit, onApprove: () -> Unit, onRename: (String) -> Unit,
    onUseCloud: (() -> Unit)? = null,
) {
    var name by remember(filename) { mutableStateOf(filename) }
    val changingName = !linked && name != filename
    AlertDialog(
        onDismissRequest = { if (!working) onDismiss() },
        title = { Text(ui("Sürüm çakışması")) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(filename)
                if (working) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (head != null) {
                    val version = head.number?.let { "V$it" } ?: head.version
                    Text(ui("Bulut sürümü") + " · " + head.name + " · " + version)
                    Text(ui("Onaylarsanız telefondaki çizim yeni sürüm olarak yüklenecek."))
                }
                if (!linked) {
                    OutlinedTextField(
                        name, { name = it }, label = { Text(ui("Yeni dosya adı")) },
                        enabled = !working, singleLine = true, modifier = Modifier.fillMaxWidth(),
                    )
                    TextButton(
                        enabled = !working && validNewDrawingName(name, filename),
                        onClick = { onRename(name) },
                    ) { Text(ui("Farklı adla yükle")) }
                }
                if (error.isNotEmpty()) Text(uiMessage(error), color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = {
            TextButton(enabled = !working && head != null && !changingName, onClick = onApprove) {
                Text(ui("Telefondakini yükle") + (head?.number?.let { " · V${it + 1}" } ?: ""))
            }
        },
        dismissButton = {
            if (linked && onUseCloud != null)
                TextButton(enabled = !working && head != null, onClick = onUseCloud) {
                    Text(ui("Buluttakini kullan"))
                }
            TextButton(enabled = !working, onClick = onDismiss) { Text(ui("Vazgeç")) }
        },
    )
}
