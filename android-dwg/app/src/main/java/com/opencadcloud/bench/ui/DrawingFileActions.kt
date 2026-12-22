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
    onEdit: () -> Unit,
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
            FilesBarButton("line", ui("Çizim"), Modifier.weight(1f), enabled, onEdit)
        }
        FilesBarButton("save", ui("Kaydet"), Modifier.weight(1f), drawingEnabled, onSave)
        FilesBarButton("cloud", ui("Buluta yükle"), Modifier.weight(1f), drawingEnabled, onUpload)
        FilesBarButton("share", ui("Paylaş"), Modifier.weight(1f), drawingEnabled, onShare)
        FilesBarButton("link", ui("Link paylaş"), Modifier.weight(1f), drawingEnabled, onShareLink)
        FilesBarButton("home", ui("Kısayol"), Modifier.weight(1f), drawingEnabled, onPinShortcut)
    }
}
