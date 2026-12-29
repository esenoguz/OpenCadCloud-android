package com.opencadcloud.bench

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

@Composable
internal fun DrawingFileActions(
    modifier: Modifier,
    loaded: Boolean,
    hasSource: Boolean,
    enabled: Boolean,
    onOpen: () -> Unit,
    onLayers: () -> Unit,
    onSave: () -> Unit,
    onUpload: () -> Unit,
    onShare: () -> Unit,
    onShareLink: () -> Unit,
    onPinShortcut: () -> Unit,
    hasLocalCopy: Boolean = false,
    canCopy: Boolean = false,
    hasSavedCopy: Boolean = false,
) {
    val drawingEnabled = loaded && (hasSource || hasSavedCopy) && enabled
    val copyEnabled = loaded && enabled && (hasSource || canCopy)
    val shortcutEnabled = loaded && enabled && (hasSource || hasLocalCopy || hasSavedCopy)
    CompactActions(modifier, count = if (loaded) 7 else 6) {
        FilesBarButton("files", ui("Aç"), Modifier.weight(1f), enabled, onOpen)
        if (loaded) {
            FilesBarButton("layers", ui("Katmanlar"), Modifier.weight(1f), enabled, onLayers)
        }
        FilesBarButton("save", ui("Kaydet"), Modifier.weight(1f), copyEnabled, onSave)
        FilesBarButton("cloud", ui("Buluta yükle"), Modifier.weight(1f), drawingEnabled, onUpload)
        FilesBarButton("share", ui("Paylaş"), Modifier.weight(1f), copyEnabled, onShare)
        FilesBarButton("link", ui("Link paylaş"), Modifier.weight(1f), drawingEnabled, onShareLink)
        FilesBarButton("home", ui("Kısayol"), Modifier.weight(1f), shortcutEnabled, onPinShortcut)
    }
}
