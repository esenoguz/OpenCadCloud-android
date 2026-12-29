package com.opencadcloud.bench

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun CoordinateImportButton(
    frame: List<Double>, existing: Int, enabled: Boolean, append: (List<MeasurePoint>) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var reading by remember { mutableStateOf(false) }
    var previews by remember { mutableStateOf(emptyList<CoordinateImport.Preview>()) }
    val title = ui("İçe aktar") + " · NCN / CSV"
    fun report(text: String) = Toast.makeText(context, text, Toast.LENGTH_LONG).show()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null && enabled) {
            reading = true
            scope.launch {
                try {
                    previews = withContext(Dispatchers.IO) {
                        checkNotNull(context.contentResolver.openInputStream(uri)).use {
                            CoordinateImport.read(it, frame, existing)
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: CoordinateImport.InvalidRow) {
                    report(ui("Koordinat geçersiz.") + " · #${e.line}")
                } catch (_: CoordinateImport.TooManyRows) {
                    report(ui("En fazla") + " ${255-existing} " + ui("nokta"))
                } catch (_: CoordinateImport.FileTooLarge) {
                    report(ui("En fazla") + " ${CoordinateImport.MAX_BYTES / 1024} KiB")
                } catch (_: Exception) {
                    report(ui("Önizleme hazırlanamadı."))
                } finally {
                    reading = false
                }
            }
        }
    }
    IconButton(
        modifier = Modifier.semantics { contentDescription = title },
        enabled = enabled && !reading && existing < 255,
        onClick = {
            try {
                // NCN has no reliably registered Android MIME type.
                picker.launch(arrayOf("*/*"))
            } catch (_: Exception) {
                report(ui("Dosya açılamadı."))
            }
        },
    ) {
        if (reading) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
        else Box(Modifier.size(18.dp).rotate(180f)) { Glyph("download") }
    }
    if (previews.isEmpty()) return
    var selection by remember(previews) { mutableIntStateOf(if (previews.size == 1) 0 else -1) }
    val current = previews.getOrNull(selection)
    fun dismiss() { previews = emptyList() }
    AlertDialog(
        onDismissRequest = ::dismiss,
        title = { Text(title) },
        text = {
            Column {
                if (previews.size > 1) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        previews.forEachIndexed { i, preview ->
                            FilterChip(selection == i, { selection = i }, { Text(preview.columns) })
                        }
                    }
                }
                if (current != null) {
                    Text(ui("önizleme") + " · ${current.rows.size} " + ui("nokta"),
                        style = MaterialTheme.typography.titleSmall)
                    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 320.dp)) {
                        items(current.rows.size) { i ->
                            val row = current.rows[i]
                            val (x,y) = row.point.absoluteXY(frame)
                            val no = (existing + i + 1).toString()
                            val id = row.sourceNo?.takeIf { it != no }?.let { "$it → $no" } ?: no
                            Text("No  $id", Modifier.padding(top = 6.dp), color = MaterialTheme.colorScheme.primary)
                            Text("X  ${xyValue(x)}   Y  ${xyValue(y)}   Z  ${row.point.z?.let(::xyValue) ?: "—"}",
                                style = MaterialTheme.typography.bodySmall)
                            HorizontalDivider(Modifier.padding(top = 6.dp))
                        }
                    }
                }
            }
        },
        dismissButton = { TextButton(onClick = ::dismiss) { Text(ui("İptal")) } },
        confirmButton = {
            TextButton(enabled = enabled && current != null, onClick = {
                if (current != null) {
                    dismiss()
                    append(current.rows.map { it.point })
                }
            }) { Text(ui("Taslağa ekle")) }
        },
    )
}
