package com.opencadcloud.bench

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract as Documents
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

internal data class LinkedDocument(
    val uri: Uri,
    val name: String,
    val folder: Boolean,
    val bytes: Long = 0,
)

internal class LinkedFolders(private val context: Context) {
    private val prefs = context.getSharedPreferences("linked-folders", Context.MODE_PRIVATE)
    var roots by mutableStateOf(prefs.getStringSet("uris", emptySet())!!.sorted().map(Uri::parse))
        private set

    var path by mutableStateOf(runCatching {
        val saved = org.json.JSONArray(prefs.getString("path", "[]"))
        List(saved.length()) { index -> saved.getJSONObject(index).let {
            LinkedDocument(Uri.parse(it.getString("uri")), it.getString("name"), true)
        } }.takeWhile { item -> roots.any { root ->
            root.authority == item.uri.authority &&
                Documents.getTreeDocumentId(root) == Documents.getTreeDocumentId(item.uri)
        } }
    }.getOrDefault(emptyList()))
        private set

    var error by mutableStateOf("")
    var pick: () -> Unit = {}

    fun add(uri: Uri) {
        try {
            context.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION,
            )
            // A provider may grant only read access. Keep browsing available in that case.
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
            }
            roots = (roots + uri).distinct()
            prefs.edit().putStringSet("uris", roots.map { it.toString() }.toSet()).apply()
            path = emptyList()
            rememberPath()
            error = ""
        } catch (e: Exception) {
            error = ui("Klasöre kalıcı erişim alınamadı. Lütfen yeniden seçin.")
        }
    }

    private fun rememberPath() {
        val saved = org.json.JSONArray()
        path.forEach { saved.put(org.json.JSONObject().put("uri", it.uri.toString()).put("name", it.name)) }
        prefs.edit().putString("path", saved.toString()).apply()
    }

    fun enter(item: LinkedDocument) {
        if (path.any { it.uri == item.uri }) return
        path = path + item
        rememberPath()
        error = ""
    }

    /** Unlink only: retain provider grants used by recent drawings and shortcuts. */
    fun removeCurrentRoot() {
        val current = path.firstOrNull()?.uri ?: return
        val treeId = Documents.getTreeDocumentId(current)
        roots =
            roots.filterNot {
                it.authority == current.authority && Documents.getTreeDocumentId(it) == treeId
            }
        prefs.edit().putStringSet("uris", roots.map { it.toString() }.toSet()).apply()
        path = emptyList()
        rememberPath()
        error = ""
    }

    fun up() {
        path = path.dropLast(1)
        rememberPath()
        error = ""
    }

    fun home() { path = emptyList(); rememberPath(); error = "" }

    fun selectRoot(item: LinkedDocument) { path = listOf(item); rememberPath(); error = "" }

    fun entries(atPath: List<LinkedDocument> = path): List<LinkedDocument> {
        val resolver = context.contentResolver
        if (atPath.isEmpty())
            return roots.map { tree ->
                val uri =
                    Documents.buildDocumentUriUsingTree(tree, Documents.getTreeDocumentId(tree))
                val name =
                    runCatching {
                            resolver
                                .query(
                                    uri,
                                    arrayOf(Documents.Document.COLUMN_DISPLAY_NAME),
                                    null,
                                    null,
                                    null,
                                )
                                ?.use { if (it.moveToFirst()) it.getString(0) else null }
                        }
                        .getOrNull()
                LinkedDocument(uri, name ?: ui("Klasör (erişim iznini yenileyin)"), true)
            }
        val parent = atPath.last().uri
        val children =
            Documents.buildChildDocumentsUriUsingTree(parent, Documents.getDocumentId(parent))
        return buildList {
                resolver
                    .query(
                        children,
                        arrayOf(
                            Documents.Document.COLUMN_DOCUMENT_ID,
                            Documents.Document.COLUMN_DISPLAY_NAME,
                            Documents.Document.COLUMN_MIME_TYPE,
                            Documents.Document.COLUMN_SIZE,
                        ),
                        null,
                        null,
                        null,
                    )
                    ?.use { c ->
                        while (c.moveToNext()) {
                            val name = c.getString(1) ?: ui("Dosya")
                            val folder = c.getString(2) == Documents.Document.MIME_TYPE_DIR
                            if (folder || name.endsWith(".dwg", true))
                                add(
                                    LinkedDocument(
                                        Documents.buildDocumentUriUsingTree(parent, c.getString(0)),
                                        name,
                                        folder,
                                        c.getLong(3),
                                    )
                                )
                        }
                    } ?: error(ui("Klasör okunamadı"))
            }
            .sortedWith(
                compareByDescending<LinkedDocument> { it.folder }.thenBy { it.name.lowercase() }
            )
    }
}

@Composable
internal fun rememberLinkedFolders(onAdded: () -> Unit): LinkedFolders {
    val context = LocalContext.current
    val state = remember { LinkedFolders(context.applicationContext) }
    val picker =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) {
            if (it != null) {
                state.add(it)
                if (state.error.isEmpty()) onAdded()
            }
        }
    SideEffect { state.pick = { picker.launch(null) } }
    return state
}

@Composable
internal fun LinkedFoldersPanel(state: LinkedFolders, openFile: () -> Unit, onOpen: (Uri, String) -> Unit) {
    var items by remember(state.roots, state.path) { mutableStateOf(emptyList<LinkedDocument>()) }
    var loading by remember { mutableStateOf(true) }
    LaunchedEffect(state.roots, state.path) {
        items = emptyList()
        loading = true
        while (true) {
            val result = withContext(Dispatchers.IO) { runCatching { state.entries() } }
            result
                .onSuccess {
                    items = it
                    state.error = ""
                }
                .onFailure {
                    items = emptyList()
                    state.error =
                        ui("Klasör okunamıyor. Taşınmış veya erişim izni kaldırılmış olabilir; Klasör Ekle ile yeniden seçin.")
                }
            loading = false
            delay(2000)
        }
    }
    if (state.path.isNotEmpty()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            TextButton(onClick = state::up, modifier = Modifier.weight(1f)) {
                Glyph("up")
                Spacer(Modifier.width(8.dp))
                Text(state.path.joinToString(" / ") { it.name })
            }
            TextButton(onClick = state::removeCurrentRoot) { Text(ui("Klasörü kaldır")) }
        }
    }
    if (state.error.isNotEmpty()) Text(uiMessage(state.error), color = MaterialTheme.colorScheme.error)
    if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
    items.forEach { item ->
        LibraryRow(item.name, item.folder, if (item.folder) "" else "${item.bytes / 1024} KB") {
            if (item.folder) state.enter(item) else onOpen(item.uri, item.name)
        }
    }
    if (!loading && state.path.isNotEmpty() && items.isEmpty() && state.error.isEmpty())
        EmptyFolderActions(openFile) { state.pick() }
}

@Composable
internal fun LinkedRoots(state: LinkedFolders, onSelect: () -> Unit) {
    var roots by remember { mutableStateOf(emptyList<LinkedDocument>()) }
    LaunchedEffect(state.roots) {
        roots = withContext(Dispatchers.IO) { runCatching { state.entries(emptyList()) }.getOrDefault(emptyList()) }
    }
    roots.forEach { root ->
        LibraryRow(root.name, true) { state.selectRoot(root); onSelect() }
    }
}
