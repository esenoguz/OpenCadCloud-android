package com.opencadcloud.bench

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun SyncFlowPage() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var acting by remember { mutableStateOf<String?>(null) }
    var entries by remember { mutableStateOf(emptyList<SyncFlowEntry>()) }
    var wifiOnly by remember { mutableStateOf(false) }
    var allowed by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf("") }
    LaunchedEffect(Unit) {
        while (true) {
            val result = withContext(Dispatchers.IO) { runCatching { DrawingSync(context).flow() } }
            result
                .onSuccess {
                    entries = it
                    failure = ""
                }
                .onFailure { failure = ui("Eşitleme kayıtları okunamadı.") }
            wifiOnly = SyncNetworkPolicy.wifiOnly(context)
            allowed = SyncNetworkPolicy.allows(context)
            delay(1000)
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
        entries.forEach { item ->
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
                        TextButton(
                            enabled =
                                acting == null &&
                                    item.state in setOf("pending", "error", "cancelled"),
                            onClick = {
                                acting = item.id
                                scope.launch {
                                    withContext(Dispatchers.IO) {
                                            runCatching { DrawingSync(context).retry(item.id) }
                                        }
                                        .onFailure { failure = it.message.orEmpty() }
                                    acting = null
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
                        "$status · ${android.text.format.Formatter.formatFileSize(context, item.bytes)}",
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
                                                runCatching { DrawingSync(context).cancel(item.id) }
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
                    if (item.updated > 0)
                        Text(
                            java.text.DateFormat.getDateTimeInstance(
                                    java.text.DateFormat.SHORT,
                                    java.text.DateFormat.SHORT,
                                )
                                .format(java.util.Date(item.updated)),
                            style = MaterialTheme.typography.bodySmall,
                        )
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
                                DrawingSync(context).apply { clearFinishedFlow() }.flow()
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
