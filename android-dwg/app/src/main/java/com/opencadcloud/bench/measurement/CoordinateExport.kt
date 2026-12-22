package com.opencadcloud.bench

import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Use the displayed order and precision, including changes not yet committed to the DWG. */
internal class CoordinateExport(private val rows: List<List<String>>) {
    init {
        require(rows.isNotEmpty() && rows.size <= 255)
        require(rows.withIndex().all { (index, row) ->
            row.size == rows.first().size && row.size in 3..4 && row.first() == (index+1).toString() &&
                row.slice(1..2).all { it.toDoubleOrNull()?.isFinite() == true } &&
                (row.size == 3 || row[3] == "—" || row[3].toDoubleOrNull()?.isFinite() == true)
        })
    }

    // NCN Y (east) = DWG X, NCN X (north) = DWG Y. A 2-D pick has no surveyed elevation.
    fun ncn() = rows.joinToString("\r\n", postfix = "\r\n") { it.take(3).joinToString(" ") + " " + (it.getOrNull(3)?.takeUnless { z -> z == "—" } ?: "0.0000") }

    private val table get() = listOf(listOf("No", "X", "Y", "Z").take(rows.first().size)) + rows

    fun text() = table.joinToString("\r\n") { it.joinToString("\t") }

    fun message(): String {
        val cells = table
        val widths = cells.first().indices.map { i -> cells.maxOf { it[i].length } }
        val body = cells.joinToString("\n") { row ->
            row.indices.joinToString(" | ") { i -> row[i].padStart(widths[i]) }
        }
        return body
    }
}

@Composable
internal fun CoordinateExportMenu(rows: List<List<String>>, handle: Long?, enabled: Boolean) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val title = photoLabel("Dışa aktar", "Export")
    var expanded by remember { mutableStateOf(false) }
    var pending by rememberSaveable { mutableStateOf<String?>(null) }
    var writing by remember { mutableStateOf(false) }
    fun notify(text: String) = Toast.makeText(context, text, Toast.LENGTH_SHORT).show()
    val failed = photoLabel("Dosya kaydedilemedi.", "Could not save file.")
    val saved = photoLabel("Koordinatlar kaydedildi.", "Coordinates saved.")
    val destination = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri ->
        val content = pending
        pending = null
        if (uri != null && content != null) {
            writing = true
            scope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        checkNotNull(context.contentResolver.openOutputStream(uri, "wt")).use {
                            it.write(content.toByteArray(Charsets.UTF_8))
                        }
                    }
                    notify(saved)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    notify(failed)
                } finally {
                    writing = false
                }
            }
        }
    }
    fun export(ext: String, data: String) {
        pending = data
        val name = photoLabel("Koordinatlar", "Coordinates") +
            (handle?.let { "_"+it.toString(16).uppercase() } ?: "")
        try {
            destination.launch("$name.$ext")
        } catch (_: Exception) {
            pending = null
            notify(failed)
        }
    }
    Box {
        TextButton(
            onClick = { expanded = true },
            enabled = enabled && rows.isNotEmpty() && pending == null && !writing,
            contentPadding = PaddingValues(horizontal = 6.dp),
        ) {
            Box(Modifier.size(18.dp)) { Glyph("download") }
            Spacer(Modifier.width(4.dp))
            Text(title, fontSize = 12.sp)
        }
        DropdownMenu(expanded, { expanded = false }, Modifier.widthIn(min = 240.dp, max = 310.dp)) {
            @Composable fun option(label: String, hint: String, action: (CoordinateExport) -> Unit) {
                DropdownMenuItem(
                    text = {
                        Column(Modifier.padding(vertical = 5.dp)) {
                            Text(label, style = MaterialTheme.typography.titleSmall)
                            Text(hint, style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    },
                    onClick = {
                        expanded = false
                        try {
                            action(CoordinateExport(rows))
                        } catch (_: Exception) {
                            notify(photoLabel("Dışa aktarılamadı.", "Export failed."))
                        }
                    },
                )
            }
            option(photoLabel("Netcad olarak kaydet (.ncn)", "Save as Netcad (.ncn)"),
                if (rows.any { it.size == 3 || it.last() == "—" }) photoLabel("No Y X Z · Eksik veya gizli kotlar 0 yazılır", "No Y X Z · Hidden or missing heights become 0") else photoLabel("Boşluklu · No Y X Z", "Space separated · No Y X Z")) {
                export("ncn", it.ncn())
            }
            option(photoLabel("Metin olarak kaydet (.txt)", "Save as text (.txt)"),
                photoLabel("Sekmeli · No, X, Y", "Tab separated · No, X, Y") + if (rows.firstOrNull()?.size==4) ", Z" else "") {
                export("txt", it.text() + "\r\n")
            }
            option(photoLabel("Metin olarak paylaş", "Share as text"),
                photoLabel("Uygulama seç", "Choose an app")) {
                val share = Intent(Intent.ACTION_SEND).setType("text/plain")
                    .putExtra(Intent.EXTRA_TEXT, it.message())
                context.startActivity(Intent.createChooser(share, title))
            }
        }
    }
}
