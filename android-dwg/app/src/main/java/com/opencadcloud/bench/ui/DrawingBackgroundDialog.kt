package com.opencadcloud.bench

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

internal enum class DrawingTheme(val lightUi: Boolean, val lightCanvas: Boolean) {
    DARK(false, false),
    LIGHT(true, true),
    MIXED(true, false);

    fun label() = when (this) {
        DARK -> ui("Koyu")
        LIGHT -> ui("Açık")
        MIXED -> "Mixed"
    }
}

@Composable
internal fun DrawingBackgroundDialog(theme: DrawingTheme, onTheme: (DrawingTheme) -> Unit, onClose: () -> Unit) {
    AlertDialog(
        onDismissRequest = onClose,
        title = { SettingsDialogTitle(ui("Uygulama görünümü"), onClose) },
        text = {
            Column(Modifier.selectableGroup()) {
                for (option in DrawingTheme.entries) {
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .selectable(theme == option, role = Role.RadioButton) { onTheme(option) },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = theme == option, onClick = null)
                        Spacer(Modifier.width(12.dp))
                        Text(option.label())
                    }
                }
            }
        },
        confirmButton = {},
    )
}
