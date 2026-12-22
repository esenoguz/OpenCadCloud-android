package com.opencadcloud.bench

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class CloudDestination(val project: String, val folder: String = "root")

/** Destination navigation is independent of the cloud browser. */
@Composable
internal fun CloudDestinationPicker(
    client: GatewayClient?,
    filename: String,
    onDismiss: () -> Unit,
    onSelect: (CloudDestination) -> Unit,
    cachedProjects: List<CloudProject>? = null,
) {
    var projects by remember { mutableStateOf(emptyList<CloudProject>()) }
    var project by remember { mutableStateOf<CloudProject?>(null) }
    var folders by remember { mutableStateOf(emptyList<CloudFolder>()) }
    var path by remember { mutableStateOf(emptyList<CloudFolder>()) }
    var expanded by remember { mutableStateOf(false) }
    var selectorWidth by remember { mutableIntStateOf(0) }
    var selectorHeight by remember { mutableIntStateOf(0) }
    val selectorInset = 16.dp
    val density = LocalDensity.current
    var offline by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var retry by remember { mutableIntStateOf(0) }
    LaunchedEffect(client, project, retry) {
        loading = true
        error = null
        offline = false
        folders = emptyList()
        path = emptyList()
        try {
            val c = requireNotNull(client) { ui("Önce giriş yapın.") }
            if (projects.isEmpty()) projects = withContext(Dispatchers.IO) { c.projects() }
            val p =
                project ?: projects.firstOrNull { it.id == "personal" } ?: projects.firstOrNull()
            requireNotNull(p) { ui("Kullanılabilir çalışma alanı bulunamadı.") }
            if (project == null) project = p
            folders = withContext(Dispatchers.IO) { c.folders(p.id) }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            if (e is java.io.IOException && cachedProjects != null && client != null) {
                if (projects.isEmpty()) projects = cachedProjects.ifEmpty {
                    listOf(CloudProject("personal", ui("Kişisel Alan")))
                }
                if (project == null) project = projects.firstOrNull { it.id == "personal" } ?: projects.first()
                offline = true
            } else error = e.message ?: ui("Klasörler alınamadı.")
        }
        loading = false
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.widthIn(max = LocalAppLayout.current.dialogWidth).fillMaxWidth(0.94f),
        properties = DialogProperties(usePlatformDefaultWidth = false),
        containerColor = MaterialTheme.colorScheme.background,
        shape = androidx.compose.foundation.shape.RoundedCornerShape(24.dp),
        title = {
            Column {
                Text(ui("Buluta kaydet"), style = MaterialTheme.typography.titleLarge)
                Text(
                    filename,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        },
        text = {
            Column(Modifier.fillMaxWidth()) {
                Box {
                    OutlinedButton(
                        onClick = { expanded = true },
                        enabled = projects.isNotEmpty(),
                        contentPadding = PaddingValues(horizontal = selectorInset, vertical = 8.dp),
                        modifier =
                            Modifier.fillMaxWidth().onSizeChanged {
                                selectorWidth = it.width
                                selectorHeight = it.height
                            },
                    ) {
                        Text(project?.uiName() ?: ui("Çalışma alanı"), Modifier.weight(1f), maxLines = 1)
                        Text("⌄")
                    }
                    if (expanded)
                        Popup(
                            alignment = Alignment.TopStart,
                            offset =
                                IntOffset(0, selectorHeight + with(density) { 4.dp.roundToPx() }),
                            onDismissRequest = { expanded = false },
                            properties = PopupProperties(focusable = true),
                        ) {
                            Surface(
                                modifier = Modifier.width(with(density) { selectorWidth.toDp() }),
                                shape = androidx.compose.foundation.shape.RoundedCornerShape(16.dp),
                                color = MaterialTheme.colorScheme.background.copy(alpha = 0.90f),
                                border =
                                    BorderStroke(
                                        1.dp,
                                        MaterialTheme.colorScheme.outline.copy(alpha = 0.45f),
                                    ),
                                shadowElevation = 6.dp,
                            ) {
                                Column(
                                    Modifier.heightIn(max = 260.dp)
                                        .verticalScroll(rememberScrollState())
                                ) {
                                    projects.forEachIndexed { index, p ->
                                        if (index > 0)
                                            HorizontalDivider(
                                                Modifier.padding(horizontal = selectorInset),
                                                color =
                                                    MaterialTheme.colorScheme.outline.copy(
                                                        alpha = 0.3f
                                                    ),
                                            )
                                        Row(
                                            Modifier.fillMaxWidth()
                                                .heightIn(min = 44.dp)
                                                .clickable {
                                                    expanded = false
                                                    project = p
                                                }
                                                .padding(
                                                    horizontal = selectorInset,
                                                    vertical = 8.dp,
                                                ),
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Text(
                                                p.uiName(),
                                                Modifier.weight(1f),
                                                style = MaterialTheme.typography.labelLarge,
                                                color = MaterialTheme.colorScheme.primary,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            if (p == project)
                                                Glyph("check", MaterialTheme.colorScheme.primary)
                                        }
                                    }
                                }
                            }
                        }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { path = emptyList() }) { Text(ui("Ana dizin")) }
                    if (path.isNotEmpty()) {
                        Text(" / ")
                        Text(
                            path.last().name,
                            Modifier.weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        TextButton(onClick = { path = path.dropLast(1) }) { Text(ui("Üst klasör")) }
                    }
                }
                HorizontalDivider()
                val parent = path.lastOrNull()?.id ?: "root"
                val children =
                    folders
                        .filter {
                            it.id != "root" &&
                                it.id != parent &&
                                (it.parent == parent || (parent == "root" && it.parent.isEmpty()))
                        }
                        .sortedBy { it.name.lowercase() }
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 260.dp)) {
                    if (loading)
                        item {
                            LinearProgressIndicator(
                                Modifier.fillMaxWidth().padding(vertical = 16.dp)
                            )
                        }
                    else if (offline)
                        item { Text(ui("Çevrimdışı") + " · " + ui("Senkronizasyon bekleniyor")) }
                    else if (error != null)
                        item {
                            Column {
                                Text(uiMessage(error!!))
                                TextButton(onClick = { retry++ }) { Text(ui("Tekrar dene")) }
                            }
                        }
                    else if (children.isEmpty())
                        item {
                            Text(ui("Bu klasörde alt klasör yok."), Modifier.padding(vertical = 24.dp))
                        }
                    else
                        items(children, key = { it.id }) { folder ->
                            Row(
                                Modifier.fillMaxWidth()
                                    .clickable { path = path + folder }
                                    .padding(vertical = 14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Glyph("folder", MaterialTheme.colorScheme.primary)
                                Text(
                                    folder.name,
                                    Modifier.weight(1f).padding(horizontal = 12.dp),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text("›")
                            }
                        }
                }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(ui("Vazgeç")) } },
        confirmButton = {
            Button(
                enabled = !loading && error == null && project != null,
                onClick = {
                    project?.let {
                        onSelect(CloudDestination(it.id, path.lastOrNull()?.id ?: "root"))
                    }
                },
            ) {
                Text(ui("Bu klasöre kaydet"))
            }
        },
    )
}
