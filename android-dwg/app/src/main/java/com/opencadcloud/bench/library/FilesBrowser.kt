package com.opencadcloud.bench

import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

internal class FilesLocation(context: android.content.Context) {
    private val preferences = context.getSharedPreferences("browser-scroll", android.content.Context.MODE_PRIVATE)
    private val root = File(context.filesDir, "drawings")
    private var current by mutableStateOf(
        localFolderPath(root, preferences.getString("local-folder", null).orEmpty())
    )

    var folders: List<File>
        get() = current
        set(value) {
            current = value
            val editor = preferences.edit()
            if (value.isEmpty()) editor.remove("local-folder")
            else editor.putString("local-folder", value.joinToString("/") { it.name })
            editor.apply()
        }

    fun back(): Boolean =
        when {
            folders.isNotEmpty() -> {
                folders = folders.dropLast(1)
                true
            }
            else -> false
        }
}

// Persist only relative folder names. A deleted child returns to its nearest
// existing parent. Avoid creating the library during a normal viewer launch.
internal fun localFolderPath(root: File, relative: String): List<File> {
    if (relative.isEmpty() || !root.isDirectory) return emptyList()
    val result = mutableListOf<File>()
    var parent = runCatching { root.canonicalFile }.getOrNull() ?: return emptyList()
    for (name in relative.split('/')) {
        if (name.isEmpty() || name.startsWith('.') || '\\' in name) break
        if (result.isEmpty() && name.matches(Regex("[a-f0-9]{64}"))) break
        val child = File(parent, name)
        val valid = runCatching {
            child.isDirectory && child.canonicalFile == child
        }.getOrDefault(false)
        if (!valid) break
        result.add(child)
        parent = child
    }
    return result
}

@Composable
internal fun LibraryRow(name: String, folder: Boolean, detail: String = "", source: DrawingInfoSource? = null, onClick: () -> Unit) {
    DrawingRowActions(source, onClick) { actions ->
        Row(
            Modifier.fillMaxWidth()
                .then(actions)
                .heightIn(min = 54.dp)
                .padding(horizontal = 8.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Glyph(if (folder) "files" else "file", MaterialTheme.colorScheme.primary)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(name, maxLines = 2, overflow = TextOverflow.Ellipsis, fontSize = 14.sp)
                if (detail.isNotEmpty())
                    Text(detail, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (folder) {
                Spacer(Modifier.width(8.dp))
                Text("›", color = MaterialTheme.colorScheme.primary)
            }
        }
    }
}

@Composable
internal fun LocalLibraryPanel(
    root: File,
    location: FilesLocation,
    hasLinkedRoots: Boolean,
    openFile: () -> Unit,
    addFolder: () -> Unit,
    onOpen: (LocalDrawing) -> Unit,
) {
    val nameFormat = rememberDrawingTimeFormat()
    val library = remember(root) { DrawingLibrary(root) }
    val context = LocalContext.current
    val session by CloudSessionStore.changes.collectAsState()
    val id = location.folders.lastOrNull()?.let(library::id) ?: "root"
    var ready by remember(id, session) { mutableStateOf(false) }
    var entries by remember(id, session) { mutableStateOf(emptyList<File>()) }
    var error by remember(id, session) { mutableStateOf("") }
    LaunchedEffect(id, session) {
        val revision = session
        while (true) {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val files = library.entries(id)
                    if (id == "root") files + DrawingSync(context).recoveryFiles() else files
                }
            }
            if (revision != CloudSessionStore.changes.value) return@LaunchedEffect
            if (id != "root" && result.exceptionOrNull() is java.io.FileNotFoundException) {
                location.back()
                return@LaunchedEffect
            }
            entries = result.getOrDefault(emptyList())
            ready = true
            error = if (result.isFailure) ui("Klasör okunamadı. Üst klasöre dönebilirsiniz.") else ""
            delay(2000)
        }
    }
    if (id != "root")
        TextButton(onClick = { location.back() }) {
            Glyph("up")
            Spacer(Modifier.width(8.dp))
            Text(location.folders.joinToString(" / ") { it.name })
        }
    if (error.isNotEmpty()) Text(uiMessage(error), color = MaterialTheme.colorScheme.error)
    entries.forEach { file ->
        val label = remember(file, nameFormat) { file.drawingDisplayName(nameFormat) }
        LibraryRow(
            label,
            file.isDirectory,
            if (file.isFile) "${file.length() / 1024} KB" else "",
            if (file.isFile) DrawingInfoSource(file, label) else null,
        ) {
            if (file.isDirectory) location.folders = location.folders + file
            else onOpen(LocalDrawing(file, file.name, file.length()))
        }
    }
    if (id == "root" && !hasLinkedRoots && ready && entries.isEmpty() && error.isEmpty())
        EmptyFolderActions(openFile, addFolder)
}

@Composable
internal fun EmptyFolderActions(openFile: () -> Unit, addFolder: () -> Unit) {
    val openLabel = ui("Dosya Aç")
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Row(
            Modifier.widthIn(max = 348.dp).fillMaxWidth().padding(top = 32.dp, bottom = 16.dp)
                .height(IntrinsicSize.Min),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            @Composable
            fun RowScope.FolderButton(icon: String, label: String, action: () -> Unit) {
                FilledTonalButton(
                    onClick = action,
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                    shape = androidx.compose.foundation.shape.RoundedCornerShape(16.dp),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 15.dp),
                ) {
                    Glyph(icon)
                    Spacer(Modifier.width(8.dp))
                    Text(label, style = MaterialTheme.typography.titleSmall)
                }
            }
            FolderButton("file", openLabel, openFile)
            FolderButton("files", ui("Klasör Ekle"), addFolder)
        }
    }
}

@Composable
internal fun FilesBarButton(
    icon: String,
    label: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val color =
        if (enabled) MaterialTheme.colorScheme.primary
        else MaterialTheme.colorScheme.onSurface.copy(alpha = .38f)
    Column(
        modifier
            .clickable(enabled = enabled, onClick = onClick)
            .semantics { contentDescription = label }
            .fillMaxHeight(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        DockLabel(icon, label, color)
    }
}

/** Shared secondary dock: same frame for Files and Issue, independent of item count. */
@Composable
internal fun CompactActions(modifier: Modifier, count: Int, content: @Composable RowScope.() -> Unit) {
    val layout = LocalAppLayout.current
    Glass(
        modifier.widthIn(max = layout.dockWidth).padding(horizontal = layout.edge).fillMaxWidth(),
        androidx.compose.foundation.shape.RoundedCornerShape(layout.corner),
    ) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            // Spend the side insets before shrinking a touch target or scrolling.
            val minimum = AppLayoutTokens.MinimumTouch.dp * count
            val labelWidth = layout.minimumActionWidth - layout.actionInset * 2
            val contentWidth = maxOf(maxWidth, minimum, labelWidth * count)
            val inset = minOf(layout.actionInset, (contentWidth - minimum) / 2)
            Box(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
                Row(
                    Modifier.width(contentWidth)
                        .height(layout.actionHeight)
                        .padding(horizontal = inset),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    content = content,
                )
            }
        }
    }
}

/** Independent scroll containers keep long directories usable in a resized window. */
@Composable
internal fun BrowserPanes(
    location: String,
    pane: LibraryTab,
    navigation: @Composable ColumnScope.() -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    val navigationScroll = rememberScrollState()
    val context = androidx.compose.ui.platform.LocalContext.current
    val preferences = remember { context.getSharedPreferences("browser-scroll", android.content.Context.MODE_PRIVATE) }
    val contentScroll = rememberSaveable(location, saver = androidx.compose.foundation.ScrollState.Saver) {
        androidx.compose.foundation.ScrollState(preferences.getInt(location, 0).coerceAtLeast(0))
    }
    DisposableEffect(location, contentScroll) {
        onDispose { preferences.edit().putInt(location, contentScroll.value).apply() }
    }
    val window = LocalAppLayout.current.window
    if (window != WindowLayout.Compact) {
        val cloud = pane == LibraryTab.CLOUD
        val key = if (cloud) "cloudProjects" else "folders"
        var collapsed by rememberSaveable(pane) { mutableStateOf(preferences.getBoolean("${key}Collapsed", false)) }
        var fraction by rememberSaveable(pane) { mutableFloatStateOf(preferences.getFloat("${key}Width", .30f)) }
        val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
        val density = LocalDensity.current
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val usable = maxWidth - 48.dp
            val pixels = with(density) { usable.toPx() }.coerceAtLeast(1f)
            val minimum = (144.dp / usable).coerceIn(.15f, .5f)
            val width = fraction.coerceIn(minimum, .55f)
            val drag = rememberDraggableState { delta ->
                fraction = (fraction.coerceIn(minimum, .55f) + delta / pixels).coerceIn(minimum, .55f)
            }
            Row(Modifier.fillMaxSize()) {
                if (!collapsed) {
                    Column(Modifier.width(usable * width).fillMaxHeight().verticalScroll(navigationScroll),
                        content = navigation)
                }
                Box(Modifier.width(48.dp).fillMaxHeight()
                    .draggable(drag, Orientation.Horizontal, enabled = !collapsed, reverseDirection = rtl,
                        onDragStopped = { preferences.edit().putFloat("${key}Width", fraction).apply() }),
                    contentAlignment = Alignment.Center) {
                    VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    val label = when {
                        cloud && collapsed -> ui("Projeleri aç")
                        cloud -> ui("Projeleri daralt")
                        collapsed -> ui("Klasörleri aç")
                        else -> ui("Klasörleri daralt")
                    }
                    Box(
                        Modifier.size(48.dp).semantics { contentDescription = label }
                            .clickable(role = androidx.compose.ui.semantics.Role.Button) {
                                collapsed = !collapsed
                                preferences.edit().putBoolean("${key}Collapsed", collapsed).apply()
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(Modifier.width(4.dp).height(44.dp).background(
                            MaterialTheme.colorScheme.outline, androidx.compose.foundation.shape.CircleShape))
                    }
                }
                Column(Modifier.weight(1f).fillMaxHeight().verticalScroll(contentScroll), content = content)
            }
        }
    } else {
        Column(Modifier.fillMaxSize().verticalScroll(contentScroll), content = content)
    }
}

@Composable
internal fun rememberFilesLocation(): FilesLocation {
    val context = LocalContext.current.applicationContext
    return remember(context) { FilesLocation(context) }
}

internal val LocalDockSlotWidth = staticCompositionLocalOf<androidx.compose.ui.unit.Dp?> { null }

@Composable
internal fun AdaptiveDockRow(count: Int, content: @Composable RowScope.() -> Unit) {
    val layout = LocalAppLayout.current
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        // Equal slots bring outer actions inward without shrinking touch targets.
        val contentWidth = maxOf(maxWidth * AppLayoutTokens.DockContentFraction,
            AppLayoutTokens.MinimumTouch.dp * count)
        Box(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            contentAlignment = Alignment.Center) {
            CompositionLocalProvider(LocalDockSlotWidth provides (contentWidth / count)) {
                Row(Modifier.width(contentWidth).height(layout.dockHeight),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically, content = content)
            }
        }
    }
}
