package com.opencadcloud.bench

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

@Composable
internal fun RendererFailureDialog(canClose: Boolean, onRetry: () -> Unit, onClose: () -> Unit) {
    AlertDialog(
        onDismissRequest = {},
        title = { Text("Vulkan 1.1+") },
        text = { Text(ui("Çizim görüntülenemedi. Yeniden deneyin veya çizimi kapatın.")) },
        confirmButton = { TextButton(onClick = onRetry) { Text(ui("Yeniden dene")) } },
        dismissButton = { TextButton(enabled = canClose, onClick = onClose) { Text(ui("Kapat")) } },
    )
}

@Composable
internal fun DrawingReportDialog(
    accuracy: DrawingAccuracy,
    status: String,
    reportText: String?,
    canDecode: Boolean,
    onShare: (() -> Unit)?,
    onDecode: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(ui("Çizim doğruluğu")) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(uiMessage(status))
                if (accuracy.incomplete) Text(ui("Eksik geometri"))
                accuracy.missing.forEach { (kind, count) ->
                    val label = if (kind == "IMAGE_external_pixels") ui("Bağlı görsel yüklenemedi") else kind
                    Text("$label × $count")
                }
                accuracy.missingImages.forEach { name -> Text(name) }
                if (accuracy.substitutions > 0)
                    Text(ui("Yazı tipi değişti") + " · " + accuracy.substitutions)
                if (accuracy.missingGlyphs > 0)
                    Text(ui("Eksik karakterler") + " ≥ " + accuracy.missingGlyphs)
                if (accuracy.droppedSnaps > 0)
                    Text(ui("Eksik yakalama noktaları") + " · " + accuracy.droppedSnaps)
                if (reportText != null) {
                    HorizontalDivider()
                    Text(ui("Motor ölçümleri"))
                    Text(reportText.ifEmpty { ui("Henüz ölçüm yok.") })
                    Text("Vulkan 1.1+")
                }
            }
        },
        confirmButton = {
            if (onShare != null) TextButton(onClick = onShare) { Text(ui("Paylaş")) }
        },
        dismissButton = {
            Row {
                TextButton(onClick = onDecode, enabled = canDecode) { Text(ui("Yeniden çözümle")) }
                TextButton(onClick = onDismiss) { Text(ui("Kapat")) }
            }
        },
    )
}
