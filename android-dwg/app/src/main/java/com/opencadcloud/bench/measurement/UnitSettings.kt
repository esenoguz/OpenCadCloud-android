package com.opencadcloud.bench

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.*

@Composable
internal fun UnitSettings(
    output: Int,
    source: Int,
    dwg: Int,
    onOutput: (Int) -> Unit,
    onSource: (Int) -> Unit,
) {
    Text(ui("Ölçü birimi"), fontSize = 12.sp, modifier = Modifier.padding(top = 10.dp))
    UnitChoice(output, true, onOutput)
    if (dwg == 0) {
        Text(
            ui("Bu DWG’de birim tanımlı değil. Dönüşüm için çizimin kaynak birimini seç."),
            fontSize = 11.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 8.dp),
        )
        Text(ui("Çizimin kaynak birimi"), fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp))
        UnitChoice(source, false, onSource)
    }
}

@Composable
private fun UnitChoice(value: Int, output: Boolean, onChange: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val options =
        listOf(
            0 to if (output) ui("DWG birimi (otomatik)") else ui("Tanımlanmamış"),
            4 to ui("Milimetre (mm)"),
            5 to ui("Santimetre (cm)"),
            6 to ui("Metre (m)"),
            7 to ui("Kilometre (km)"),
            1 to ui("İnç (in)"),
            2 to ui("Feet (ft)"),
        )
    Box(Modifier.fillMaxWidth()) {
        OutlinedButton(onClick = { open = true }, modifier = Modifier.fillMaxWidth()) {
            Text(options.find { it.first == value }?.second ?: ui("DWG birimi"), Modifier.weight(1f))
            Glyph("down")
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            options.forEach { (id, label) ->
                DropdownMenuItem(
                    text = { Text(label) },
                    onClick = {
                        onChange(id)
                        open = false
                    },
                    trailingIcon = { if (value == id) Glyph("check") },
                )
            }
        }
    }
}
