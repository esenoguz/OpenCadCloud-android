package com.opencadcloud.bench

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

@Composable
internal fun rememberSnapOptions(): MutableState<SnapOptions> {
    val context = LocalContext.current
    return remember {
        mutableStateOf(
            SnapOptions(
                SnapMode.entries
                    .filter {
                        context.getSharedPreferences("object-snap", 0).getBoolean(it.name, true)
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
) {
    val context = LocalContext.current
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(ui("Snap ayarları")) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                SnapMode.entries.forEach { mode ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            mode in options,
                            { checked ->
                                context
                                    .getSharedPreferences("object-snap", 0)
                                    .edit()
                                    .putBoolean(mode.name, checked)
                                    .apply()
                                onChange(
                                    SnapOptions(
                                        if (checked) options.enabled + mode
                                        else options.enabled - mode
                                    )
                                )
                            },
                        )
                        SnapSymbol(mode)
                        Text(ui(mode.label), Modifier.padding(start = 4.dp))
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text(ui("Tamam")) } },
    )
}
