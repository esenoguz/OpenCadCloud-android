package com.opencadcloud.bench

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

@Composable
internal fun rememberSnapOptions(): MutableState<SnapOptions> {
    val context = LocalContext.current
    return remember {
        mutableStateOf(
            SnapOptions(
                SnapMode.entries
                    .filter {
                        val default = it != SnapMode.TANGENT && it != SnapMode.QUADRANT
                        context.getSharedPreferences("object-snap", 0).getBoolean(it.name, default)
                    }
                    .toSet()
            )
        )
    }
}

@Composable
internal fun SnapSettings(
    options: SnapOptions,
    onChange: (SnapOptions) -> Unit,
    onClose: () -> Unit,
    measurementSettings: (@Composable () -> Unit)? = null,
) {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val landscapeTablet = LocalAppLayout.current.window != WindowLayout.Compact &&
        configuration.screenWidthDp > configuration.screenHeightDp
    val title = ui(if (measurementSettings == null) "Snap ayarları" else "Ayarlar")
    fun toggle(mode: SnapMode, enabled: Boolean) {
        context.getSharedPreferences("object-snap", 0).edit().putBoolean(mode.name, enabled).apply()
        val selected = if (enabled) options.enabled + mode else options.enabled - mode
        onChange(SnapOptions(selected))
    }
    if (landscapeTablet) {
        Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            Surface(
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 16.dp)
                    .widthIn(max = 860.dp).fillMaxWidth().heightIn(max = 560.dp)
                    .semantics { paneTitle = title },
                shape = MaterialTheme.shapes.extraLarge,
                color = MaterialTheme.colorScheme.surface,
            ) {
                Column(Modifier.padding(horizontal = 24.dp, vertical = 12.dp)) {
                    // Only the settings scroll. The confirmation stays within reach at large font sizes.
                    BoxWithConstraints(Modifier.weight(1f, fill = false).fillMaxWidth()) {
                        val largeText = LocalDensity.current.fontScale > 1.2f
                        val columns = if (maxWidth >= 720.dp && !largeText) 3 else 2
                        Column(Modifier.verticalScroll(rememberScrollState())) {
                            if (measurementSettings != null) {
                                measurementSettings()
                                HorizontalDivider(Modifier.padding(vertical = 10.dp))
                            }
                            Text(
                                ui("Snap ayarları"),
                                Modifier.padding(vertical = 6.dp).semantics { heading() },
                                style = MaterialTheme.typography.titleMedium,
                            )
                            SnapGrid(options, columns, ::toggle)
                        }
                    }
                    TextButton(onClick = onClose, modifier = Modifier.align(Alignment.End)) {
                        Text(ui("Tamam"))
                    }
                }
            }
        }
        return
    }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (measurementSettings != null) {
                    measurementSettings()
                    HorizontalDivider(Modifier.padding(vertical = 10.dp))
                    Text(ui("Snap ayarları"))
                }
                SnapGrid(options, 1, ::toggle)
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text(ui("Tamam")) } },
    )
}

@Composable
private fun SnapGrid(options: SnapOptions, columns: Int, toggle: (SnapMode, Boolean) -> Unit) {
    for (row in SnapMode.entries.chunked(columns)) {
        Row(Modifier.fillMaxWidth()) {
            for (mode in row) {
                val checked = mode in options
                Row(
                    Modifier.weight(1f).heightIn(min = 48.dp)
                        .toggleable(checked, role = Role.Checkbox, onValueChange = { toggle(mode, it) }),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.width(44.dp), contentAlignment = Alignment.Center) {
                        Checkbox(checked, onCheckedChange = null)
                    }
                    SnapSymbol(mode)
                    Text(
                        ui(mode.label),
                        Modifier.padding(horizontal = 6.dp),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
            repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
        }
    }
}
