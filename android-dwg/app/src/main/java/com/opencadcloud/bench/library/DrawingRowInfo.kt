package com.opencadcloud.bench

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract.Document
import android.text.format.DateFormat
import androidx.compose.foundation.combinedClickable
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.platform.ViewConfiguration
import java.io.File
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class DrawingInfoSource(val uri: Uri, val name: String, val bytes: Long) {
    constructor(file: File, label: String) : this(Uri.fromFile(file), label, file.length())

    fun read(context: Context): List<Pair<String, String>> {
        val origin = context.getSharedPreferences("drawing-origins", Context.MODE_PRIVATE)
            .getString(uri.toString(), null)?.let(Uri::parse) ?: uri
        val resolver = context.contentResolver
        var modified = 0L
        var sourceName: String? = null
        if (origin.scheme == "content") runCatching {
            resolver.query(origin, arrayOf(Document.COLUMN_DISPLAY_NAME, Document.COLUMN_LAST_MODIFIED),
                null, null, null)?.use {
                if (it.moveToFirst()) {
                    sourceName = it.getString(0)
                    modified = it.getLong(1)
                }
            }
        }
        val local = if (uri.scheme == "file") File(requireNotNull(uri.path)) else null
        val recent = local?.parentFile?.parentFile?.name == "recent-drawings"
        if (origin.scheme == "file" && (origin != uri || !recent)) {
            modified = origin.path?.let { File(it).lastModified() } ?: 0L
        }
        val location = when {
            origin.authority == "com.android.externalstorage.documents" ->
                android.provider.DocumentsContract.getDocumentId(origin).replace("primary:", "/storage/emulated/0/")
            origin.scheme == "file" -> origin.path.orEmpty()
            else -> Uri.decode(origin.toString())
        }
        val version = runCatching {
            resolver.openInputStream(uri)?.use { stream ->
                val header = ByteArray(6)
                java.io.DataInputStream(stream).readFully(header)
                dwgVersion(String(header, Charsets.US_ASCII))
            }
        }.getOrNull()
        return buildList {
            add("Dosya adı" to name)
            sourceName?.takeIf { it != name }?.let { add("Kaynak dosya adı" to it) }
            add("Konum" to location)
            fun timestamp(value: Long): String {
                val date = Date(value)
                return DateFormat.getDateFormat(context).format(date) + " " +
                    DateFormat.getTimeFormat(context).format(date)
            }
            add("Son kayıt tarihi" to (if (modified > 0) timestamp(modified) else ui("Bilgi yok")))
            if (recent) local?.lastModified()?.takeIf { it > 0 }?.let {
                add("Son açılış" to timestamp(it))
            }
            add("Dosya türü" to "DWG")
            add("DWG sürümü" to (version ?: ui("Bilgi yok")))
            add("Boyut" to android.text.format.Formatter.formatFileSize(context, bytes))
            addAll(runCatching { DrawingSync(context).details(origin) }.getOrDefault(emptyList()))
        }
    }
}

internal fun dwgVersion(signature: String): String {
    val year = when (signature) {
        "AC1006" -> "R10"
        "AC1009" -> "R11/R12"
        "AC1012" -> "R13"
        "AC1014" -> "R14"
        "AC1015" -> 2000
        "AC1018" -> 2004
        "AC1021" -> 2007
        "AC1024" -> 2010
        "AC1027" -> 2013
        "AC1032" -> 2018
        else -> return signature
    }
    return "$year ($signature)"
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
internal fun DrawingRowActions(source: DrawingInfoSource?, open: () -> Unit,
    content: @Composable (Modifier) -> Unit) {
    val context = LocalContext.current
    val standard = LocalViewConfiguration.current
    val hold = remember(standard) {
        object : ViewConfiguration by standard {
            override val longPressTimeoutMillis = 500L
        }
    }
    var show by remember(source) { mutableStateOf(false) }
    if (show && source != null) {
        val info by produceState<Result<List<Pair<String, String>>>?>(null, source) {
            value = withContext(Dispatchers.IO) { runCatching { source.read(context) } }
        }
        DrawingInfoDialog(info) { show = false }
    }
    CompositionLocalProvider(LocalViewConfiguration provides (if (source == null) standard else hold)) {
        content(Modifier.combinedClickable(
            onClick = open,
            onLongClickLabel = if (source != null) ui("Dosya bilgileri") else null,
            onLongClick = if (source == null) null else ({ show = true }),
        ))
    }
}
