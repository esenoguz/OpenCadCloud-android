package com.opencadcloud.bench

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun SyncFlowPage(client: GatewayClient?) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val sync = remember(context) { DrawingSync(context.applicationContext) }
    val dateFormat = remember(androidx.compose.ui.platform.LocalConfiguration.current) {
        java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT)
    }
    val requested = remember { mutableStateListOf<String>() }
    var acting by remember { mutableStateOf<String?>(null) }
    var entries by remember(client) { mutableStateOf(emptyList<SyncFlowEntry>()) }
    var wifiOnly by remember { mutableStateOf(false) }
    var allowed by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf("") }
    LaunchedEffect(client) {
        if (client == null) return@LaunchedEffect
        val attempted = mutableSetOf<Pair<String, String>>()
        snapshotFlow { entries }.collect { list ->
            val missing = list.mapNotNull { item ->
                val version = item.version ?: return@mapNotNull null
                if (!item.synced || version.created != null) return@mapNotNull null
                (item.id to version.id).takeIf { attempted.add(it) }
            }.toMap()
            if (missing.isNotEmpty()) withContext(Dispatchers.IO) {
                runCatching { sync.refreshFlowVersions(client, missing) }
            }
        }
    }
    LaunchedEffect(context) {
        SyncNetworkPolicy.observe(context).collect { network ->
            wifiOnly = network.first
            allowed = network.second
        }
    }
    LaunchedEffect(context, acting, client) {
        if (acting != null || client == null) return@LaunchedEffect
        combine(DrawingSync.linkChanges, DrawingSync.transferChanges, CloudSessionStore.changes) {
            _, _, _ -> Unit
        }.conflate().collect {
            val result = withContext(Dispatchers.IO) { runCatching { sync.flow() } }
            result
                .onSuccess {
                    entries = it
                    failure = ""
                }
                .onFailure {
                    entries = emptyList()
                    failure = ui("Eşitleme kayıtları okunamadı.")
                }
            // Coalesce rapid percentage changes without rereading idle sessions or links.
            if (entries.any { it.state == "uploading" }) delay(200)
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            if (!allowed && wifiOnly) ui("Wi-Fi bekleniyor. Değişiklikler cihazda güvenle saklanıyor.")
            else if (!allowed) ui("Bağlantı bekleniyor. Değişiklikler sırada.")
            else ui("Otomatik eşitleme açık. Dosyaların son durumları aşağıda."),
            style = MaterialTheme.typography.bodyMedium,
        )

        if (failure.isNotEmpty()) Text(uiMessage(failure), color = MaterialTheme.colorScheme.error)
        if (entries.isEmpty() && failure.isEmpty()) Text(ui("Gösterilecek eşitleme kaydı yok."))
        LazyColumn(Modifier.weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(entries, key = { it.id }) { item ->
                OutlinedCard(Modifier.fillMaxWidth()) {
                    Column(
                        Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                        ) {
                            Text(
                                item.name,
                                Modifier.weight(1f),
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 1,
                                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                            )
                            if (item.synced) {
                                Box(Modifier.padding(horizontal = 10.dp, vertical = 6.dp)) {
                                    DockLabel("cloud",
                                        ui("Eşitlendi"),
                                        MaterialTheme.colorScheme.primary)
                                }
                            } else TextButton(
                                enabled =
                                    acting == null && item.id !in requested &&
                                        item.state in setOf("pending", "error", "cancelled"),
                                onClick = {
                                    requested.add(item.id)
                                    scope.launch {
                                        try {
                                            withContext(Dispatchers.IO) {
                                                runCatching { sync.uploadNow(item.id) }
                                            }.onFailure { failure = it.message.orEmpty() }
                                        } finally {
                                            requested.remove(item.id)
                                        }
                                    }
                                },
                            ) {
                                DockLabel("cloud", ui("Şimdi yükle"))
                            }
                        }
                        val status =
                            when {
                                item.state == "uploading" -> ui("Yükleniyor · %{{p0}}", item.percent)
                                item.state == "cancelled" -> ui("İptal edildi · Cihazdaki dosya korunuyor")
                                item.state == "conflict" -> ui("Sürüm çakışması · Bulut ekranından çözün")
                                item.error.isNotEmpty() -> ui("Eşitleme hatası")
                                item.state == "pending" && !allowed && wifiOnly -> ui("Wi-Fi bekliyor")
                                item.state == "pending" && !allowed -> ui("Bağlantı bekliyor")
                                item.state == "pending" -> ui("Yükleme sırasında")
                                else -> ui("Güncel")
                            }
                        Text(
                            buildList {
                                if (!item.synced) add(status)
                                add(android.text.format.Formatter.formatFileSize(context, item.bytes))
                                if (item.synced) {
                                    item.version?.number?.let { add("V$it") }
                                    item.version?.created?.let { add(dateFormat.format(java.util.Date(it))) }
                                }
                            }.joinToString(" · "),
                            style = MaterialTheme.typography.bodySmall,
                        )
                        if (item.state == "uploading")
                            LinearProgressIndicator(
                                progress = { item.percent / 100f },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (item.state in setOf("pending", "error", "uploading", "conflict"))
                                TextButton(
                                    enabled = acting == null,
                                    onClick = {
                                        acting = item.id
                                        scope.launch {
                                            withContext(Dispatchers.IO) {
                                                    runCatching { sync.cancel(item.id) }
                                                }
                                                .onFailure { failure = it.message.orEmpty() }
                                            acting = null
                                        }
                                    },
                                ) {
                                    Text(ui("İptal et"))
                                }
                        }
                        if (item.error.isNotEmpty())
                            Text(
                                uiMessage(item.error),
                                color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodySmall,
                            )
                        if (!item.synced && item.updated > 0)
                            Text(
                                dateFormat.format(java.util.Date(item.updated)),
                                style = MaterialTheme.typography.bodySmall,
                            )
                    }
                }
            }
        }
        OutlinedButton(
            modifier = Modifier.fillMaxWidth(),
            enabled =
                acting == null &&
                    entries.any { it.state in setOf("synced", "cancelled") && it.error.isEmpty() },
            onClick = {
                acting = "clear"
                scope.launch {
                    withContext(Dispatchers.IO) {
                            runCatching {
                                sync.clearFinishedFlow()
                            }
                        }
                        .onSuccess { entries = it }
                        .onFailure { failure = ui("Kayıtlar temizlenemedi.") }
                    acting = null
                }
            },
        ) {
            Text(ui("Tamamlananları / iptal edilenleri temizle"))
        }
    }
}
