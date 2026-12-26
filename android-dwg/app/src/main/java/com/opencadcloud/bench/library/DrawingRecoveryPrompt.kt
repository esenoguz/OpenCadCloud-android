package com.opencadcloud.bench

import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun DrawingRecoveryPrompt(onRecovered: () -> Unit, account: String? = null) {
    val app = LocalContext.current.applicationContext
    val owner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    var resume by remember { mutableIntStateOf(0) }
    val changes by DrawingRecovery.changes.collectAsState()
    var items by remember(account) { mutableStateOf(emptyList<DrawingRecovery>()) }
    var restoring by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) resume++
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(resume, changes, account) {
        items = withContext(Dispatchers.IO) { DrawingRecovery.available(app) }
        failed = false
    }
    val item = items.firstOrNull() ?: return
    val stamp = DateFormat.getDateTimeInstance().format(Date(item.file.lastModified()))
    val later = { if (!restoring) { items = items.drop(1); failed = false } }
    AlertDialog(
        onDismissRequest = later,
        title = { Text(ui("DWG kurtarma")) },
        text = {
            Column {
                Text(if (item.original) ui("Kayıt öncesi yedek")
                    else ui("Son düzenlenmiş kopya"))
                Text(stamp)
                Text(ui("Dosyalarım’a ayrı bir kopya eklenecek. Kaynak dosya değişmeyecek."))
                if (item.digest == null) Text(ui("Eski yedeğin özgün içerikle eşleşmesi doğrulanamıyor."))
                if (failed) Text(ui("Kopya kurtarılamadı. Yedek korundu."))
                if (restoring) LinearProgressIndicator()
            }
        },
        confirmButton = {
            TextButton(enabled = !restoring, onClick = {
                restoring = true
                scope.launch {
                    val success = withContext(Dispatchers.IO) { runCatching { item.recover(app) }.isSuccess }
                    restoring = false
                    failed = !success
                    if (success) {
                        items = items - item
                        onRecovered()
                        Toast.makeText(app, ui("Kopya Dosyalarım’a eklendi."),
                            Toast.LENGTH_LONG).show()
                    }
                }
            }) { Text(ui("Kopyayı kurtar")) }
        },
        dismissButton = {
            TextButton(enabled = !restoring, onClick = later) { Text(ui("Daha sonra")) }
        },
    )
}
