package com.opencadcloud.bench

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun DrawingSettings(
    recentCount: Int,
    idle: Boolean,
    wifiOnly: Boolean,
    onWifiOnly: (Boolean) -> Unit,
    onBackground: () -> Unit,
    onClearRecent: () -> Unit,
) {
    val context = LocalContext.current
    LanguagePreference()
    val prefs = remember(context) { coordinatePrefs(context) }
    var showZ by remember { mutableStateOf(prefs.getBoolean("showZ", false)) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(ui("Koordinat listesinde Z’yi göster"), Modifier.weight(1f))
        Switch(checked = showZ, onCheckedChange = {
            showZ = it
            prefs.edit().putBoolean("showZ", it).apply()
        })
    }
    var showDefaults by remember { mutableStateOf(false) }
    val title = ui("Varsayılan DWG görüntüleyici")
    Entry(title, ui("Birlikte aç ayarları"), "file") {
        showDefaults = true
    }
    if (showDefaults) AlertDialog(
        onDismissRequest = { showDefaults = false },
        title = { Text(title) },
        text = {
            val app = context.applicationInfo.loadLabel(context.packageManager)
            Text(
                ui("Dosyalar uygulamasında bir DWG açın. Birlikte aç ekranında {{p0}} seçeneğine, ardından varsa Her zaman düğmesine dokunun.", app) +
                    "\n\n" + ui("Başka bir uygulama otomatik açılıyorsa Android Ayarları → Uygulamalar bölümünde o uygulamanın varsayılanlarını temizleyin. Bazı uygulamalar her seferinde seçim ister."),
                modifier = Modifier.verticalScroll(rememberScrollState()),
            )
        },
        confirmButton = {
            TextButton(onClick = { showDefaults = false }) { Text(ui("Tamam")) }
        },
    )
    DrawingStorageEntry(idle = idle)
    val markupOptions = remember {
        context.getSharedPreferences(
            "markup-options",
            android.content.Context.MODE_PRIVATE,
        )
    }
    var instantMarkup by remember {
        mutableStateOf(markupOptions.getBoolean("automatic-save", false))
    }
    Entry(ui("Arka plan"), ui("Çizim arka plan rengi"), "palette") {
        onBackground()
    }
    Entry(
        ui("Son açılanları temizle"),
        if (recentCount == 0) ui("Son açılanlar listesi boş")
        else ui("{{p0}} dosya · DWG dosyaları silinmez", recentCount),
        "trash",
    ) {
        onClearRecent()
    }
    Row(
        Modifier.padding(vertical = 20.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                ui("Sadece Wi-Fi bağlanınca senkronize et"),
                fontSize = 15.sp,
            )
            Text(
                ui(
                    "Otomatik eşitleme yalnızca Wi-Fi üzerinden yapılır. Elle başlattığınız aktarımlar mobil veri kullanabilir."
                ),
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(
            checked = wifiOnly,
            onCheckedChange = {
                onWifiOnly(it)
                SyncNetworkPolicy.setWifiOnly(context, it)
            },
        )
    }
    Row(
        Modifier.fillMaxWidth().padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(ui("Markupları anlık kaydet"), Modifier.weight(1f))
        Switch(
            checked = instantMarkup,
            onCheckedChange = {
                instantMarkup = it
                markupOptions
                    .edit()
                    .putBoolean("automatic-save", it)
                    .apply()
            },
        )
    }
    SupportEntry()
    DeleteAccountEntry()
}
