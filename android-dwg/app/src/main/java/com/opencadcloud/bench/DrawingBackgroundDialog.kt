package com.opencadcloud.bench

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.*

internal const val DEFAULT_DRAWING_BACKGROUND = "#273344"

@Composable
internal fun DrawingBackgroundDialog(
    selected: String,
    light: Boolean,
    onTheme: (Boolean) -> Unit,
    onSelect: (String) -> Unit,
    onClose: () -> Unit,
) {
    val choices =
        listOf(
            "theme" to ui("Temaya göre"),
            "#1B1E21" to ui("Koyu gri"),
            "#000000" to ui("Siyah"),
            DEFAULT_DRAWING_BACKGROUND to ui("Gece mavisi"),
            "#FFFFFF" to ui("Beyaz"),
            "#E8EDF3" to ui("Açık gri"),
        )
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(ui("Arka plan rengi")) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(ui("Uygulama görünümü"), style = MaterialTheme.typography.labelLarge)
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    FilterChip(
                        selected = !light,
                        onClick = { onTheme(false) },
                        label = { Text(ui("Koyu")) },
                    )
                    FilterChip(
                        selected = light,
                        onClick = { onTheme(true) },
                        label = { Text(ui("Açık")) },
                    )
                }
                Text(ui("Çizim arka planı"), style = MaterialTheme.typography.labelLarge)
                choices.forEach { (value, name) ->
                    TextButton(onClick = { onSelect(value) }, modifier = Modifier.fillMaxWidth()) {
                        if (value != "theme")
                            Box(
                                Modifier.size(24.dp)
                                    .background(
                                        Color(android.graphics.Color.parseColor(value)),
                                        RoundedCornerShape(6.dp),
                                    )
                                    .border(
                                        1.dp,
                                        MaterialTheme.colorScheme.outline,
                                        RoundedCornerShape(6.dp),
                                    )
                            )
                        Spacer(Modifier.width(12.dp))
                        Text(name, Modifier.weight(1f))
                        if (value == selected) Glyph("check")
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text(ui("Kapat")) } },
    )
}
