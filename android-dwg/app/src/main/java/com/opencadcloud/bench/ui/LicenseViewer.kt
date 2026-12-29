package com.opencadcloud.bench

import android.content.res.AssetManager
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val LICENSE_INDEX = "licenses/INDEX.txt"

private fun licenseTitle(path: String): String =
    if (path == LICENSE_INDEX) ui("Lisans dizini") else path

@Composable
internal fun LicenseEntry(label: String) {
    var open by remember { mutableStateOf(false) }
    Entry(label, "OpenCadCloud", "files") { open = true }
    if (!open) return

    var document by remember { mutableStateOf<String?>(null) }
    val back = { if (document == null) open = false else document = null }
    AlertDialog(
        onDismissRequest = back,
        title = { Text(document?.let(::licenseTitle) ?: label, style = MaterialTheme.typography.titleMedium) },
        text = {
            key(document) {
                LicenseContent(document) { document = it }
            }
        },
        confirmButton = {
            TextButton(onClick = back) { Text(if (document == null) ui("Kapat") else ui("Geri")) }
        },
    )
}

@Composable
private fun LicenseContent(document: String?, select: (String) -> Unit) {
    val assets = LocalContext.current.assets
    val rows by produceState<List<String>?>(null, document) {
        value = withContext(Dispatchers.IO) {
            try {
                if (document == null) assets.licenseFiles() else assets.licenseText(document)
            } catch (_: IOException) {
                emptyList()
            }
        }
    }
    val content = rows
    when {
        content == null -> CircularProgressIndicator()
        content.isEmpty() -> Text(ui("Dosya açılamadı."))
        else -> LazyColumn(Modifier.fillMaxWidth().heightIn(max = 480.dp)) {
            if (document == null) {
                items(content, key = { it }) { path ->
                    TextButton(onClick = { select(path) }, modifier = Modifier.fillMaxWidth()) {
                        Text(licenseTitle(path), Modifier.fillMaxWidth())
                    }
                }
            } else {
                items(content) { block ->
                    Text(block, style = MaterialTheme.typography.bodyMedium.copy(textDirection = TextDirection.Ltr))
                }
            }
        }
    }
}

private fun AssetManager.licenseFiles(): List<String> = buildList {
    for (directory in listOf("licenses", "licenses/rust", "fonts")) {
        for (file in list(directory).orEmpty()) {
            if (file.substringAfterLast('.') !in setOf("txt", "md", "html")) continue
            add("$directory/$file")
        }
    }
    add("ezdxf-MIT.txt")
    add("Tianzheng-NOTICE.txt")
}.sortedBy { it != LICENSE_INDEX }

// The bundled Rust HTML uses decimal character references and preformatted license text.
// Keep line breaks and external reference URLs without executing HTML or loading a WebView.
private val reference = Regex("""<a href="(https?://[^"]+)">([^<]+)</a>""")
private val tag = Regex("<[^>]+>")
private val decimalEntity = Regex("""&#(\d+);""")

private fun rustNoticeLine(line: String): String {
    val links = reference.replace(line) {
        val (url, label) = it.destructured
        if (label == url) label else "$label ($url)"
    }
    return decimalEntity.replace(tag.replace(links, "")) {
        String(Character.toChars(it.groupValues[1].toInt()))
    }
}

private fun AssetManager.licenseText(path: String): List<String> = buildList {
    val html = path.endsWith(".html")
    val block = StringBuilder()
    open(path).bufferedReader().useLines { lines ->
        for (line in lines) {
            if (block.isNotEmpty()) block.append('\n')
            block.append(if (html) rustNoticeLine(line) else line)
            // Keep Compose text layouts small even for long standard library notices.
            if (block.length >= 1600) {
                addAll(block.chunked(3200))
                block.clear()
            }
        }
    }
    if (block.isNotEmpty()) add(block.toString())
}
