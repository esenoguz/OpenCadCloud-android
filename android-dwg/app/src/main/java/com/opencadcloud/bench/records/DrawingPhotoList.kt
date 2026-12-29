package com.opencadcloud.bench

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

@Composable
internal fun DrawingPhotoList(
    photos: List<DrawingPhoto>, busy: Boolean, atPoint: Boolean, dismiss: () -> Unit,
    status: String?,
    showAll: () -> Unit, add: () -> Unit, edit: (DrawingPhoto) -> Unit,
    share: (List<DrawingPhoto>) -> Unit, remove: (DrawingPhoto) -> Unit,
    locate: (DrawingPhoto) -> Unit,
) {
    val selected = remember { mutableStateListOf<String>() }
    val chosen = photos.filter { it.id in selected }
    var deleting by remember { mutableStateOf<DrawingPhoto?>(null) }
    val target = deleting?.takeIf { photo -> photos.any { it.id == photo.id && it.path == photo.path } }
    if (target != null) {
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text(ui("Fotoğraf silinsin mi?")) },
            text = { AttachmentCard(target.coordinates(), photo = target.path, showType = false) },
            dismissButton = { TextButton({ deleting = null }) { Text(ui("Vazgeç")) } },
            confirmButton = {
                TextButton({
                    deleting = null
                    selected.remove(target.id)
                    remove(target)
                }, enabled = !busy) {
                    Text(ui("Fotoğrafı sil"), color = MaterialTheme.colorScheme.error)
                }
            },
        )
        return
    }
    val window = LocalWindowInfo.current.containerSize
    val twoColumns = window.height > 0 && window.width > window.height && photos.size > 1
    val maxHeight = with(LocalDensity.current) {
        if (window.height > 0) window.height.toDp() * .92f else 480.dp
    }
    val colors = MaterialTheme.colorScheme
    Dialog(onDismissRequest = dismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            modifier = Modifier.widthIn(max = if (twoColumns) 920.dp else 540.dp)
                .fillMaxWidth(.95f).heightIn(max = maxHeight),
            shape = RoundedCornerShape(26.dp),
            color = colors.surface,
        ) {
            Column(Modifier.padding(horizontal = 18.dp, vertical = 14.dp)) {
                PhotoListHeader(photos.size, chosen.size, busy, status, atPoint, showAll, add, dismiss) {
                    share(chosen)
                }
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                Spacer(Modifier.height(10.dp))
                LazyVerticalGrid(
                    columns = GridCells.Fixed(if (twoColumns) 2 else 1),
                    modifier = Modifier.weight(1f, fill = false),
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    items(photos, key = { it.id }) { item ->
                        PhotoTile(
                            item, item.id in selected, busy,
                            select = { if (it) selected.add(item.id) else selected.remove(item.id) },
                            edit = { edit(item) }, locate = { locate(item) }, delete = { deleting = item },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PhotoTile(
    item: DrawingPhoto, selected: Boolean, busy: Boolean, select: (Boolean) -> Unit,
    edit: () -> Unit, locate: () -> Unit, delete: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val coordinates = item.coordinates()
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = if (selected) colors.primaryContainer else colors.surfaceVariant,
        border = if (selected) BorderStroke(2.dp, colors.primary) else null,
    ) {
        Column {
            Box(
                Modifier.fillMaxWidth().aspectRatio(1.85f).clickable(enabled = !busy, onClick = edit),
                contentAlignment = Alignment.Center,
            ) {
                AttachmentImage(item.path, coordinates, 1024)
                Box(
                    Modifier.align(Alignment.TopStart).padding(8.dp)
                        .background(colors.surface.copy(alpha = .94f), CircleShape),
                ) {
                    Checkbox(selected, select, enabled = !busy)
                }
            }
            Row(
                Modifier.fillMaxWidth().padding(start = 16.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(coordinates, Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
                IconButton(locate, Modifier.semantics { contentDescription = ui("Çizimde göster") }, enabled = !busy) {
                    Glyph("pin", colors.primary)
                }
                IconButton(delete, Modifier.semantics { contentDescription = ui("Fotoğrafı sil") }, enabled = !busy) {
                    Glyph("trash", colors.error)
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PhotoListHeader(
    count: Int, selected: Int, busy: Boolean, status: String?, atPoint: Boolean,
    showAll: () -> Unit, add: () -> Unit, dismiss: () -> Unit, share: () -> Unit,
) {
    val heading: @Composable (Modifier) -> Unit = { modifier ->
        Row(modifier, verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(ui("Fotoğraflar") + " ($count)", style = MaterialTheme.typography.titleLarge)
                if (status != null && !busy) {
                    Text(ui(status), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            if (atPoint) TextButton(showAll, enabled = !busy) { Text(ui("Tümü")) }
        }
    }
    val actions: @Composable (Modifier) -> Unit = { modifier ->
        FlowRow(
            modifier,
            horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End),
        ) {
            if (atPoint) {
                FilledTonalButton(add, enabled = !busy, contentPadding = PaddingValues(horizontal = 12.dp)) {
                    Glyph("photo")
                    Spacer(Modifier.width(6.dp))
                    Text(ui("Fotoğraf ekle"))
                }
            }
            Button(share, enabled = selected > 0 && !busy, contentPadding = PaddingValues(horizontal = 12.dp)) {
                Glyph("share")
                Spacer(Modifier.width(6.dp))
                Text(ui("Paylaş") + if (selected > 0) " ($selected)" else "")
            }
            TextButton(dismiss, enabled = !busy) { Text(ui("Bitti")) }
        }
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        if (maxWidth >= 640.dp) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                heading(Modifier.weight(1f))
                actions(Modifier.widthIn(max = this@BoxWithConstraints.maxWidth * .62f))
            }
        } else {
            Column {
                heading(Modifier.fillMaxWidth())
                actions(Modifier.fillMaxWidth())
            }
        }
    }
}

private fun DrawingPhoto.coordinates() = "X ${"%.2f".format(x)}\nY ${"%.2f".format(y)}"
