package com.opencadcloud.bench

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp

internal fun markupColor(index: Int) =
    when (index) {
        2 -> Color.Yellow
        3 -> Color.Green
        4 -> Color.Cyan
        5 -> Color.Blue
        6 -> Color.Magenta
        7 -> Color.White
        else -> Color.Red
    }

@Composable
internal fun MarkupColors(selected: Int, enabled: Boolean, onColor: (Int) -> Unit) {
    val chosen = selected
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
        (1..7).forEach { index ->
            Box(
                Modifier.size(40.dp)
                    .padding(5.dp)
                    .border(
                        if (index == selected) 2.dp else 0.dp,
                        MaterialTheme.colorScheme.onSurface,
                        CircleShape,
                    )
                    .padding(4.dp)
                    .background(markupColor(index), CircleShape)
                    .semantics {
                        contentDescription = ui("Markup rengi {{p0}}", index)
                        this.selected = index == chosen
                    }
                    .clickable(enabled = enabled) { onColor(index) }
            )
        }
    }
}

/** Shared compact dock control; the palette exists only while requested. */
@Composable
internal fun DrawingColorButton(selected: Int, enabled: Boolean, onColor: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    TextButton(enabled = enabled, onClick = { open = true }) { DockLabel("palette", ui("Renk")) }
    if (open)
        AlertDialog(
            onDismissRequest = { open = false },
            title = { Text(ui("Renk")) },
            text = {
                MarkupColors(selected, enabled) {
                    onColor(it)
                    open = false
                }
            },
            confirmButton = { TextButton(onClick = { open = false }) { Text(ui("Kapat")) } },
        )
}
