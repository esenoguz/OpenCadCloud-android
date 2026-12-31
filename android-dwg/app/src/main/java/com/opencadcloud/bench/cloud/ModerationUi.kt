package com.opencadcloud.bench

import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*

internal data class ReportTarget(
    val kind: String,
    val id: String,
    val label: String,
    val version: String = "",
    val parent: String = "",
    val resource: String = "",
)

@Composable
internal fun CloudPeople(client: GatewayClient, project: String) {
    key(client, client.accountId, project) {
        var show by remember { mutableStateOf(false) }
        TextButton({ show = true }) { Text(ui("Kişiler")) }
        if (show) PeopleDialog(client, project) { show = false }
    }
}

@Composable
private fun PeopleDialog(client: GatewayClient, project: String, dismiss: () -> Unit) {
    var blocked by remember { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    var query by remember { mutableStateOf("") }
    var people by remember(blocked, retry) { mutableStateOf<List<RecordPrincipal>?>(null) }
    var failed by remember(blocked, retry) { mutableStateOf(false) }
    LaunchedEffect(blocked, retry) {
        try {
            people = withContext(Dispatchers.IO) {
                if (blocked) client.blockedUsers(project) else client.moderationUsers(project)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed = true
        }
    }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(if (blocked) ui("Engellenen kullanıcılar") else ui("Kişiler")) },
        text = {
            Column {
                TextButton({
                    blocked = !blocked
                    query = ""
                }) {
                    Text(if (blocked) ui("Geri") else ui("Engellenen kullanıcılar"))
                }
                if (failed) {
                    Text(ui("Kişiler alınamadı."), color = MaterialTheme.colorScheme.error)
                    TextButton({ retry++ }) { Text(ui("Yeniden dene")) }
                } else if (people == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                else {
                    OutlinedTextField(query, { query = it }, singleLine = true, label = { Text(ui("Ara")) })
                    val rows = people.orEmpty().filter { it.label.contains(query, ignoreCase = true) }
                    if (rows.isEmpty()) Text(ui("Henüz kayıt yok."), Modifier.padding(top = 12.dp))
                    LazyColumn(Modifier.heightIn(max = 320.dp)) {
                        items(rows, key = { it.id }) { person ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(person.label, Modifier.weight(1f))
                                PersonActions(client, project, person.id, person.label, blocked) {
                                    people = people.orEmpty().filterNot { it.id == person.id }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(dismiss) { Text(ui("Kapat")) } },
    )
}

@Composable
internal fun PersonActions(
    client: GatewayClient,
    project: String,
    user: String,
    name: String,
    blocked: Boolean = false,
    onChanged: () -> Unit,
) {
    if (user.isBlank() || user == client.accountId) return
    key(client, client.accountId, project, user, blocked) {
        var menu by remember { mutableStateOf(false) }
        var reporting by remember { mutableStateOf<Boolean?>(null) }
        val action = if (blocked) ui("Engeli kaldır") else ui("Kullanıcıyı engelle")
        Box {
            IconButton({ menu = true }, Modifier.semantics { contentDescription = ui("İşlemler") + " · " + name }) {
                Glyph("menu")
            }
            DropdownMenu(menu, { menu = false }) {
                DropdownMenuItem(text = { Text(ui("Şikâyet et")) }, onClick = { menu = false; reporting = true })
                DropdownMenuItem(text = { Text(action) }, onClick = { menu = false; reporting = false })
            }
        }
        reporting?.let { report ->
            ModerationDialog(
                client, project, ReportTarget("user", user, name),
                block = if (report) null else !blocked,
                dismiss = { reporting = null },
                onChanged = onChanged,
            )
        }
    }
}

@Composable
internal fun ReportContent(client: GatewayClient, project: String, target: ReportTarget) {
    if (target.id.isBlank()) return
    key(client, client.accountId, project, target) {
        var open by remember { mutableStateOf(false) }
        if (target.kind == "file") {
            val description = ui("Şikâyet et") + " · " + target.label
            IconButton({ open = true }, Modifier.semantics { contentDescription = description }) {
                Glyph("flag", MaterialTheme.colorScheme.onSurfaceVariant)
            }
        } else TextButton({ open = true }) { Text(ui("Şikâyet et")) }
        if (open) ModerationDialog(client, project, target, dismiss = { open = false })
    }
}

@Composable
private fun ModerationDialog(
    client: GatewayClient,
    project: String,
    target: ReportTarget,
    block: Boolean? = null,
    dismiss: () -> Unit,
    onChanged: () -> Unit = {},
) {
    val owner = client.accountId
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var reason by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val action = when (block) {
        true -> ui("Kullanıcıyı engelle")
        false -> ui("Engeli kaldır")
        null -> ui("Şikâyet et")
    }
    fun submit() {
        if (busy) return
        val details = reason.trim()
        busy = true
        failed = false
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    check(owner.isNotBlank() && client.accountId == owner)
                    if (block != null) client.setUserBlocked(project, target.id, block)
                    else client.reportContent(project, target.kind, target.id, details,
                        target.version, target.parent, target.resource)
                }
                val status = when (block) {
                    true -> ui("Kullanıcı engellendi.")
                    false -> ui("Engel kaldırıldı.")
                    null -> ui("Şikâyet gönderildi.")
                }
                Toast.makeText(context, status, Toast.LENGTH_SHORT).show()
                dismiss()
                if (block != null) onChanged()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                failed = true
            } finally {
                busy = false
            }
        }
    }
    AlertDialog(
        onDismissRequest = { if (!busy) dismiss() },
        title = { Text(action) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(target.label, maxLines = 3, overflow = TextOverflow.Ellipsis)
                if (block == null) OutlinedTextField(
                    reason, { reason = it }, enabled = !busy, minLines = 2, maxLines = 5,
                    label = { Text(ui("Şikâyet nedeni")) },
                    supportingText = { Text("${reason.trim().length} / 1000") },
                    isError = reason.trim().length > 1000,
                )
                if (block == true) Text(ui("Engelleme özel mesajları ve fotoğraf gönderimini durdurur."))
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (failed) Text(ui("İşlem tamamlanamadı."), color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = {
            Button(::submit, enabled = !busy && (block != null || reason.trim().length in 1..1000)) {
                Text(if (block == null) ui("Gönder") else action)
            }
        },
        dismissButton = { TextButton(dismiss, enabled = !busy) { Text(ui("Vazgeç")) } },
    )
}
