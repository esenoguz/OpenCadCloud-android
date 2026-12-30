package com.opencadcloud.bench

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext

private fun Context.openPublicPage(url: String): Boolean {
    // Only fixed public paths. The browser authenticates independently of the app.
    return try {
        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE))
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        false
    }
}

@Composable
private fun PublicLink(label: String, path: String, icon: String = "file") {
    val context = LocalContext.current
    val url = "$CLOUD_ORIGIN/$path"
    var unavailable by remember { mutableStateOf(false) }
    Entry(label, url, icon) { unavailable = !context.openPublicPage(url) }
    if (unavailable) {
        Text(ui("İşlem tamamlanamadı."), color = MaterialTheme.colorScheme.error)
        SelectionContainer { Text(url) }
    }
}

@Composable
internal fun RegistrationLinks() {
    PublicLink(ui("Gizlilik politikası"), "privacy")
    PublicLink(ui("Kullanım koşulları"), "terms")
}

@Composable
internal fun DeleteAccountEntry() {
    PublicLink(ui("Hesabımı sil"), "delete-account", "trash")
}

@Composable
internal fun SupportEntry(dock: Modifier? = null) {
    val support = ui("Destek")
    val licenses = ui("Açık kaynak lisansları")
    val summary = listOf(ui("Gizlilik politikası"), ui("Kullanım koşulları"), licenses).joinToString(" · ")
    var open by remember { mutableStateOf(false) }
    if (dock != null) DockButton("support", support, modifier = dock) { open = true }
    else Entry(support, summary, "files") {
        open = true
    }
    if (open) AlertDialog(
        onDismissRequest = { open = false },
        title = { Text(support) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                SelectionContainer { Text("info@opencadcloud.com") }
                PublicLink(support, "support")
                RegistrationLinks()
                LicenseEntry(licenses)
                DeleteAccountEntry()
            }
        },
        confirmButton = { TextButton(onClick = { open = false }) { Text(ui("Kapat")) } },
    )
}
