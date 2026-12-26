package com.opencadcloud.bench

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.*

@Composable
internal fun PrecisionSettings(precision: Int, onPrecision: (Int) -> Unit) {
    val locale = java.util.Locale.forLanguageTag(AppLanguage.code)
    val samples = (0..MeasurementUnits.MAX_PRECISION).map { digits ->
        digits to String.format(locale, "%.${digits}f", 1.0)
    }
    var open by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        Text(ui("Ondalık basamak"), Modifier.weight(1f), fontSize = 14.sp)
        Box(Modifier.width(136.dp)) {
            OutlinedButton(onClick = { open = true }, modifier = Modifier.fillMaxWidth()) {
                Text(samples[precision].second, Modifier.weight(1f))
                Glyph("down")
            }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                samples.forEach { (id, label) ->
                    DropdownMenuItem(
                        text = { Text(label) },
                        onClick = {
                            onPrecision(id)
                            open = false
                        },
                        trailingIcon = { if (precision == id) Glyph("check") },
                    )
                }
            }
        }
    }
}
