package com.opencadcloud.bench

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource

@Composable
internal fun RendererFailureDialog(canClose: Boolean, onRetry: () -> Unit, onClose: () -> Unit) {
    AlertDialog(
        onDismissRequest = {},
        title = { Text("Vulkan 1.1+") },
        text = { Text(stringResource(R.string.vulkan_render_failed)) },
        confirmButton = { TextButton(onClick = onRetry) { Text(ui("Yeniden dene")) } },
        dismissButton = { TextButton(enabled = canClose, onClick = onClose) { Text(ui("Kapat")) } },
    )
}

@Composable
internal fun DrawingReportDialog(
    status: String,
    reportText: String,
    canDecode: Boolean,
    onShare: () -> Unit,
    onDecode: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(ui("Motor ölçümleri")) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(uiMessage(status))
                Text(
                    "\nYazılar sistem fontuyla çizilir. Özel SHX/TTF görünümü, satır stilleri ve bazı CAD nesneleri henüz birebir desteklenmiyor.\n"
                )
                Text(reportText.ifEmpty { "Henüz ölçüm yok." })
                Text("Vulkan 1.1+")
            }
        },
        confirmButton = { TextButton(onClick = onShare) { Text(ui("Paylaş")) } },
        dismissButton = {
            Row {
                TextButton(onClick = onDecode, enabled = canDecode) { Text(ui("Yeniden çözümle")) }
                TextButton(onClick = onDismiss) { Text(ui("Kapat")) }
            }
        },
    )
}
