package com.opencadcloud.bench

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

@Composable
internal fun DrawingFileActions(
    modifier: Modifier,
    loaded: Boolean,
    enabled: Boolean,
    onOpen: () -> Unit,
    onLayers: () -> Unit,
    onSave: () -> Unit,
    onUpload: () -> Unit,
    onShare: () -> Unit,
    onShareLink: () -> Unit,
    onPinShortcut: () -> Unit,
) {
    val drawingEnabled = loaded && enabled
    CompactActions(modifier) {
        FilesBarButton("files", ui("Aç"), Modifier.weight(1f), enabled, onOpen)
        if (loaded) {
            FilesBarButton("layers", ui("Katmanlar"), Modifier.weight(1f), enabled, onLayers)
        }
        FilesBarButton("save", ui("Kaydet"), Modifier.weight(1f), drawingEnabled, onSave)
        FilesBarButton("cloud", ui("Buluta yükle"), Modifier.weight(1f), drawingEnabled, onUpload)
        FilesBarButton("share", ui("Paylaş"), Modifier.weight(1f), drawingEnabled, onShare)
        FilesBarButton("link", ui("Link paylaş"), Modifier.weight(1f), drawingEnabled, onShareLink)
        FilesBarButton("home", ui("Kısayol"), Modifier.weight(1f), drawingEnabled, onPinShortcut)
    }
}
