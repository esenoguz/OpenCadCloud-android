package com.opencadcloud.bench

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp

@Composable
internal fun DrawingBackgroundDialog(light: Boolean, onTheme: (Boolean) -> Unit, onClose: () -> Unit) {
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(ui("Uygulama görünümü")) },
        text = {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                FilterChip(!light, { onTheme(false) }, { Text(ui("Koyu")) })
                FilterChip(light, { onTheme(true) }, { Text(ui("Açık")) })
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text(ui("Kapat")) } },
    )
}
