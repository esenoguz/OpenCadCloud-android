package com.opencadcloud.bench

import androidx.compose.foundation.layout.*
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
    var status by remember { mutableStateOf("") }
    var conflicts by remember { mutableStateOf(emptyList<SyncConflictEntry>()) }
    var selected by remember { mutableStateOf<SyncConflictEntry?>(null) }
    var name by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    var working by remember { mutableStateOf(false) }
    LaunchedEffect(client) {
        selected = null
        if (client == null) {
            status = ""
            conflicts = emptyList()
            return@LaunchedEffect
        }
        while (isActive) {
            val result = withContext(Dispatchers.IO) { sync.status() to sync.conflicts() }
            status = result.first
            conflicts = result.second
            delay(5000)
        }
    }
    if (status.isNotEmpty()) Text(uiMessage(status), style = MaterialTheme.typography.bodySmall)
    conflicts.forEach { item ->
        TextButton(
            onClick = {
                selected = item
                name = item.name
                error = ""
            }
        ) {
            Text(ui("{{p0}} · Sürüm seç", item.name))
        }
    }
    selected?.let { item ->
        fun resolve(local: Boolean) {
            val session = client ?: return
            working = true
            scope.launch {
                try {
                    withContext(Dispatchers.IO) { sync.resolve(session, item.id, local, name) }
                    selected = null
                } catch (e: Exception) {
                    error = e.message ?: ui("İşlem tamamlanamadı.")
                } finally {
                    working = false
                }
            }
        }
        AlertDialog(
            onDismissRequest = { if (!working) selected = null },
            title = { Text(ui("İki sürüm de korundu")) },
            text = {
                Column {
                    Text(ui("{{p0}}: telefonda ve bulutta değişiklik var.", item.name))
                    if (!item.linked)
                        OutlinedTextField(
                            name,
                            { name = it },
                            label = { Text(ui("Yeni dosya adı")) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    if (error.isNotEmpty()) Text(uiMessage(error), color = MaterialTheme.colorScheme.error)
                }
            },
            confirmButton = {
                TextButton(enabled = !working, onClick = { resolve(true) }) {
                    Text(if (item.linked) ui("Telefondakini yükle") else ui("Farklı adla yükle"))
                }
            },
            dismissButton = {
                if (item.linked)
                    TextButton(enabled = !working, onClick = { resolve(false) }) {
                        Text(ui("Buluttakini kullan"))
                    }
                else TextButton(onClick = { selected = null }) { Text(ui("Geri")) }
            },
        )
    }
}
