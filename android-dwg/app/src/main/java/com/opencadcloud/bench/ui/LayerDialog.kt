package com.opencadcloud.bench

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.selection.triStateToggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties

@Composable
private fun LayerRow(
    label: String, checked: Boolean, modifier: Modifier = Modifier,
    mixed: Boolean = false, detail: String? = null, change: (Boolean) -> Unit,
) {
    val state = if (mixed) ToggleableState.Indeterminate else ToggleableState(checked)
    Row(modifier.fillMaxWidth().triStateToggleable(state) { change(!checked) }
        .heightIn(min = 48.dp).padding(horizontal = if (detail == null) 8.dp else 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(if (detail == null) 14.dp else 8.dp)) {
        TriStateCheckbox(state, onClick = null)
        if (detail == null) Text(label, style = MaterialTheme.typography.bodyMedium)
        else Column {
            Text(label, style = MaterialTheme.typography.labelLarge)
            Text(detail, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

internal class HiddenDraftActions(
    private val layers: List<DwgLayer>,
    private val visibility: LayerVisibility,
    private val dismiss: () -> Unit,
    private val reveal: (LayerVisibility) -> Unit,
) {
    @Composable fun Cancel() {
        TextButton(dismiss) { Text(ui("Vazgeç")) }
    }

    @Composable fun Show() {
        Button({ reveal(visibility.change(layers, true)) }) { Text(ui("Göster")) }
    }
}

// Keep the editor mounted while visibility changes. Its journal remains untouched
// until the new scene and snap index have been presented together.
@Composable
internal fun HiddenDraftDialog(
    layers: List<DwgLayer>,
    visibility: LayerVisibility,
    layerIds: Set<String>,
    dismiss: () -> Unit,
    reveal: (LayerVisibility) -> Unit,
) {
    val targets = layers.filter { it.id in layerIds }
    if (targets.isEmpty() || targets.size != layerIds.size) {
        UnreadableDraftDialog(dismiss)
        return
    }
    val actions = HiddenDraftActions(targets, visibility, dismiss, reveal)
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(ui("Taslaklar")) },
        text = { Text(targets.joinToString(", ") { it.name }) },
        dismissButton = { actions.Cancel() },
        confirmButton = { actions.Show() },
    )
}

@Composable
internal fun LayerDialog(
    layers: List<DwgLayer>, current: LayerVisibility,
    dismiss: () -> Unit, onLayerPreview: (LayerVisibility) -> Unit, apply: (LayerVisibility) -> Unit,
) {
    var value by remember(current) { mutableStateOf(current) }
    var query by remember { mutableStateOf("") }
    fun preview(next: LayerVisibility) {
        value = next
        onLayerPreview(next)
    }
    val filtered = remember(layers, query) { layers.matchingLayers(query) }
    val count = remember(layers, value) { layers.count(value::visible) }
    val window = LocalWindowInfo.current.containerSize
    val landscape = window.height > 0 && window.width > window.height
    AlertDialog(
        onDismissRequest = dismiss,
        properties = DialogProperties(usePlatformDefaultWidth = !landscape, decorFitsSystemWindows = false),
        modifier = Modifier.safeDrawingPadding().then(
            if (landscape) Modifier.widthIn(max = 1120.dp).fillMaxWidth(.94f) else Modifier
        ),
        title = { Row(verticalAlignment = Alignment.CenterVertically) {
            Text(ui("Katmanlar"), Modifier.weight(1f))
            TextButton({ preview(LayerVisibility()); query = "" }) { Text(ui("Varsayılan")) }
        } },
        text = {
            Column {
                Row(
                    Modifier.fillMaxWidth().padding(bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    OutlinedTextField(
                        query, { query = it }, Modifier.weight(1f),
                        placeholder = { Text(ui("Katman ara"), style = MaterialTheme.typography.bodyMedium) },
                        singleLine = true,
                    )
                    LayerRow(
                        ui("Tüm katmanlar"), count == layers.size, mixed = count > 0 && count < layers.size,
                        modifier = Modifier.weight(1f), detail = "DWG  $count/${layers.size}",
                    ) { preview(value.change(layers, it)) }
                }
                HorizontalDivider()
                LazyVerticalGrid(
                    columns = GridCells.Fixed(if (landscape) 3 else 1),
                    modifier = Modifier.heightIn(max = 440.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    if (query.isBlank()) {
                        item(key = "issues") {
                            LayerRow(ui("Issue"), value.issues) { value = value.copy(issues = it) }
                        }
                        item(key = "tasks") {
                            LayerRow(ui("Görev"), value.tasks) { value = value.copy(tasks = it) }
                        }
                        item(key = "photos") {
                            LayerRow(ui("Fotoğraf pinleri"), value.photos) { value = value.copy(photos = it) }
                        }
                        item(key = "divider", span = { GridItemSpan(maxLineSpan) }) {
                            HorizontalDivider()
                        }
                    }
                    items(filtered, key = { it.id }) { layer ->
                        LayerRow(layer.name, value.visible(layer)) {
                            preview(value.change(listOf(layer), it))
                        }
                    }
                }
            }
        },
        dismissButton = { TextButton(dismiss) { Text(ui("Vazgeç")) } },
        confirmButton = { Button({ apply(value) }) { Text(ui("Uygula")) } },
    )
}
