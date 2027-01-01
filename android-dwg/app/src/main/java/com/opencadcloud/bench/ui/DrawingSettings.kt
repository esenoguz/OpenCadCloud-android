package com.opencadcloud.bench

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun DrawingSettings(
    theme: DrawingTheme,
    recentCount: Int,
    idle: Boolean,
    clearSceneCache: suspend () -> Unit,
    pen: PenPreferences,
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
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(ui("Kalem basıncı"), Modifier.weight(1f))
        Switch(checked = pen.pressureEnabled, onCheckedChange = { pen.togglePressure() })
    }
    DrawingStorageEntry(idle = idle, clearSceneCache = clearSceneCache)
    val markupOptions = remember {
        context.getSharedPreferences(
            "markup-options",
            android.content.Context.MODE_PRIVATE,
        )
    }
    var instantMarkup by remember {
        mutableStateOf(markupOptions.getBoolean("automatic-save", false))
    }
    Entry(ui("Uygulama görünümü"), theme.label(), "palette") {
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
    Text(ui("Gizlilik"), Modifier.padding(top = 12.dp), style = MaterialTheme.typography.titleMedium)
    var reports by remember { mutableStateOf(AnonymousDwg.enabled) }
    Row(
        Modifier.fillMaxWidth().toggleable(value = reports, role = Role.Switch) {
            AnonymousDwg.setEnabled(context, it)
            reports = it
        }.padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(ui("Anonim hata raporları gönder"))
            Text(
                ui("DWG sorunlarını çözmek için teknik veriler otomatik gönderilir. Çizimler ve kişisel bilgiler rapora eklenmez."),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(checked = reports, onCheckedChange = null)
    }
    SupportEntry()
    DeleteAccountEntry()
}

@Composable
internal fun SettingsDialogTitle(label: String, onClose: () -> Unit) {
    val close = ui("Kapat")
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterStart) {
        Text(label, Modifier.fillMaxWidth().absolutePadding(right = 52.dp))
        IconButton(
            onClick = onClose,
            modifier = Modifier.align(AbsoluteAlignment.CenterRight)
                .semantics { contentDescription = close },
        ) { Glyph("close") }
    }
}
