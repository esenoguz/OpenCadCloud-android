package com.opencadcloud.bench

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

@Composable
internal fun PhotoSourceDialog(dismiss: () -> Unit, capture: () -> Unit, pick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(ui("Fotoğraf ekle")) },
        text = {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(ui("Bu konuma bir veya daha fazla fotoğraf ekleyin."))
                PhotoSourceOption(ui("Kameradan"), colors.primaryContainer, capture) {
                    val ink = LocalContentColor.current
                    Canvas(Modifier.size(26.dp)) {
                        val s = size.minDimension / 24f
                        drawRoundRect(
                            ink, Offset(2 * s, 6 * s), Size(20 * s, 15 * s), CornerRadius(3 * s),
                        )
                        drawRoundRect(
                            ink, Offset(8 * s, 3 * s), Size(8 * s, 6 * s), CornerRadius(2 * s),
                        )
                        val lens = Offset(12 * s, 13 * s)
                        drawCircle(colors.primaryContainer, 5 * s, lens)
                        drawCircle(ink, 3 * s, lens)
                    }
                }
                PhotoSourceOption(ui("Galeriden"), colors.secondaryContainer, pick) { Glyph("photo") }
            }
        },
        confirmButton = { TextButton(dismiss) { Text(ui("Vazgeç")) } },
    )
}

@Composable
private fun PhotoSourceOption(
    label: String, tint: Color, onClick: () -> Unit, icon: @Composable () -> Unit,
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surface,
    ) {
        Row(
            Modifier.fillMaxWidth().padding(12.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Surface(shape = CircleShape, color = tint) {
                Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) { icon() }
            }
            Text(label, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
        }
    }
}
