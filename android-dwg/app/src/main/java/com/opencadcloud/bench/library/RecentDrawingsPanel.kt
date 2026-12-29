package com.opencadcloud.bench

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal enum class LibraryTab { RECENT, FILES, CLOUD }

@Composable
internal fun AppLogo(modifier: Modifier) {
    val light = MaterialTheme.colorScheme.background.luminance() > .5f
    androidx.compose.foundation.Image(
        androidx.compose.ui.res.painterResource(R.drawable.opencadcloud_mark),
        contentDescription = ui("OpenCadCloud logosu"),
        colorFilter = if (light) ColorFilter.tint(Color.Black) else null,
        modifier = modifier,
    )
}

@Composable
internal fun LibraryHeader(tab: LibraryTab, select: (LibraryTab) -> Unit) {
    val height = LocalWindowInfo.current.containerSize.height
    if (with(LocalDensity.current) { height.toDp() >= 500.dp }) {
        AppLogo(Modifier.fillMaxWidth().height(64.dp))
        Spacer(Modifier.height(12.dp))
    }
    TabRow(selectedTabIndex = tab.ordinal, containerColor = androidx.compose.ui.graphics.Color.Transparent) {
        for (item in LibraryTab.entries) {
            val label = when (item) {
                LibraryTab.RECENT -> ui("Son açılanlar")
                LibraryTab.FILES -> ui("Dosyalar")
                LibraryTab.CLOUD -> ui("Cloud")
            }
            Tab(selected = tab == item, onClick = { select(item) }) {
                Box(Modifier.heightIn(min = 48.dp).padding(horizontal = 4.dp), contentAlignment = Alignment.Center) {
                    Text(label, fontSize = 14.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
    Spacer(Modifier.height(10.dp))
}

private data class RecentListing(
    val rows: List<LocalDrawing>,
    val links: Map<java.io.File, String> = emptyMap(),
    val labels: Map<java.io.File, String> = emptyMap(),
)

@Composable
internal fun DrawingTabs(
    files: List<LocalDrawing>,
    tab: LibraryTab,
    selectTab: (LibraryTab) -> Unit,
    linkedFolders: LinkedFolders,
    filesLocation: FilesLocation,
    openFile: () -> Unit,
    onDocumentOpen: (android.net.Uri, String) -> Unit,
    onOpen: (LocalDrawing) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val context = LocalContext.current
    val layout = LocalAppLayout.current
    val nameFormat = rememberDrawingTimeFormat()
    val recent by produceState(RecentListing(files), tab, files, nameFormat) {
        value = RecentListing(files)
        if (tab != LibraryTab.RECENT || files.isEmpty()) return@produceState
        withContext(Dispatchers.IO) {
            val sync = DrawingSync(context.applicationContext)
            val session = CloudSessionStore(context)
            var previous: Pair<Long, String?>? = null
            while (true) {
                val stamp = sync.linkRevision() to session.sessionRevision()
                if (previous != stamp) {
                    val links = runCatching { sync.recentLinks(files) }
                        .onSuccess { previous = stamp }.getOrDefault(emptyMap())
                    val origins = context.getSharedPreferences("drawing-origins", android.content.Context.MODE_PRIVATE)
                    val originals = mutableMapOf<java.io.File, java.io.File>()
                    val visible = recentRows(files) { file ->
                        val key = android.net.Uri.fromFile(file).toString()
                        // An explicit self-mapping is a writable original, even offline.
                        val origin = origins.getString(key, null) ?: return@recentRows key.takeIf { file in links }
                        val original = context.libraryFile(android.net.Uri.parse(origin)) ?: return@recentRows origin
                        originals[file] = original
                        android.net.Uri.fromFile(original).toString()
                    }
                    // The recent cache is touched on open. Use the saved drawing's time for its label.
                    val labels = mutableMapOf<java.io.File, String>()
                    val rows = visible.map { row ->
                        val original = originals[row.file] ?: return@map row
                        labels[row.file] = original.drawingDisplayName(nameFormat)
                        row.copy(name = original.name)
                    }
                    value = RecentListing(rows, links, labels)
                }
                delay(1500)
            }
        }
    }
    Column(
        Modifier.fillMaxSize().padding(horizontal = 18.dp).padding(top = 18.dp, bottom = layout.contentBottom),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        LibraryHeader(tab, selectTab)
        if (tab == LibraryTab.FILES) {
            BrowserPanes(
                pane = LibraryTab.FILES,
                location =
                    filesLocation.folders.toString() +
                        linkedFolders.path.toString(),
                navigation = {
                    LibraryRow(ui("Dosyalarım"), true) {
                        linkedFolders.home()
                        filesLocation.folders = emptyList()
                    }
                    LinkedRoots(linkedFolders) {
                        filesLocation.folders = emptyList()
                    }
                },
            ) {
                if (filesLocation.folders.isEmpty()) {
                    LinkedFoldersPanel(linkedFolders) { uri, name ->
                        onDocumentOpen(uri, name)
                    }
                }
                if (linkedFolders.path.isEmpty())
                    LocalLibraryPanel(
                        java.io.File(context.filesDir, "drawings"),
                        filesLocation,
                        hasLinkedRoots = linkedFolders.roots.isNotEmpty(),
                        openFile = openFile,
                        addFolder = { linkedFolders.pick() },
                    ) { file ->
                        onOpen(file)
                    }
            }
        } else if (files.isEmpty()) {
            Text(ui("Son açılanlar listesi boş"), color = colors.onSurfaceVariant, modifier = Modifier.padding(16.dp))
        } else LazyColumn(Modifier.fillMaxWidth()) {
            items(recent.rows, key = { it.file.absolutePath }) { file ->
                val labelName = recent.labels[file.file] ?: remember(file, nameFormat) {
                    file.file.drawingDisplayName(nameFormat, file.name)
                }
                DrawingRowActions(remember(file, labelName) { DrawingInfoSource(file.file, labelName) },
                    { onOpen(file) }) { actions ->
                    Row(
                        Modifier.fillMaxWidth()
                            .heightIn(min = 50.dp)
                            .then(actions)
                            .padding(horizontal = 5.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Glyph("file", colors.primary)
                        Spacer(Modifier.width(11.dp))
                        Text(
                            labelName,
                            maxLines = if (labelName == file.name) 1 else 2,
                            overflow = TextOverflow.Ellipsis,
                            fontSize = 13.sp,
                            modifier = Modifier.weight(1f),
                        )
                        Spacer(Modifier.width(8.dp))
                        recent.links[file.file]?.let { expected ->
                            val current by produceState(false, file, expected) {
                                value = expected.isNotEmpty() && withContext(Dispatchers.IO) {
                                    runCatching { CadTextGlyphs.sha256(file.file) == expected }.getOrDefault(false)
                                }
                            }
                            val label = ui("Bulut ve cihaz") + " · " + if (current) ui("Güncel") else ui("Bekliyor")
                            Box(Modifier.semantics { contentDescription = label }) {
                                Glyph("cloud", if (current) Color(0xFF2196F3) else Color(0xFFFF9800))
                            }
                            Spacer(Modifier.width(8.dp))
                        }
                        Glyph("next", colors.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

@Composable
internal fun RowScope.FolderAction(linked: LinkedFolders, enabled: Boolean) {
    DockButton("files", ui("Klasör Ekle"), modifier = Modifier.weight(1f), enabled = enabled) {
        linked.pick()
    }
}
