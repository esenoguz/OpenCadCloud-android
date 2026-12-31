package com.opencadcloud.bench

import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Decode only the visible page, sampled off the UI thread. Original attachments stay intact. */
@Composable
internal fun AttachmentPreview(
    names: String,
    uris: String,
    onEdit: ((String) -> Unit)? = null,
    onRemove: ((String) -> Unit)? = null,
    previews: List<Pair<String, String>>? = null,
    onView: ((String) -> Unit)? = null,
    downloads: Map<String, () -> Unit> = emptyMap(),
    report: (@Composable (String) -> Unit)? = null,
) {
    val context = LocalContext.current
    var viewing by remember(uris) { mutableStateOf<String?>(null) }
    viewing?.let { PhotoViewer(it, { viewing = null }) }
    val entries =
        remember(names, uris) { names.lines().filter { it.isNotBlank() }.zip(uris.lines()) }
    val photos by
        produceState<List<Pair<String, String>>?>(null, entries) {
            value =
                withContext(Dispatchers.IO) {
                    if (previews != null) emptyList()
                    else
                        entries.filter { (name, uri) ->
                            runCatching {
                                    context.contentResolver
                                        .getType(Uri.parse(uri))
                                        ?.startsWith("image/") == true
                                }
                                .getOrDefault(false) ||
                                name.substringAfterLast('.').lowercase() in
                                    setOf(
                                        "jpg",
                                        "jpeg",
                                        "png",
                                        "webp",
                                        "gif",
                                        "bmp",
                                        "heic",
                                        "heif",
                                    )
                        }
                }
        }
    val images = previews ?: photos ?: emptyList()
    var page by remember { mutableIntStateOf(0) }
    val lastPage = ((images.size - 1) / 3).coerceAtLeast(0)
    val current = page.coerceIn(0, lastPage)
    LaunchedEffect(lastPage) { page = page.coerceAtMost(lastPage) }
    val visible = images.drop(current * 3).take(3)
    val documents = if (photos == null) emptyList() else entries.filterNot { it in images }
    val cards = visible + documents
    if (cards.isEmpty()) return
    BoxWithConstraints(Modifier.fillMaxWidth().padding(top = 10.dp)) {
        val columns = if (maxWidth >= 620.dp) 2 else 1
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            cards.chunked(columns).forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    row.forEach { entry ->
                        val (name, uri) = entry
                        val photo = entry in visible
                        val action: (() -> Unit)? = if (photo) {
                            {
                                when {
                                    onEdit != null -> onEdit(uri)
                                    onView != null -> onView(uri)
                                    else -> viewing = uri
                                }
                            }
                        } else downloads[uri]
                        AttachmentCard(
                            name, Modifier.weight(1f), if (photo) uri else null,
                            action, editing = photo && onEdit != null,
                            remove = onRemove?.let { callback -> { callback(uri) } },
                            report = { report?.invoke(uri) },
                        )
                    }
                    if (row.size < columns) Spacer(Modifier.weight(1f))
                }
            }
            if (images.size > 3) {
                Row(Modifier.fillMaxWidth(), Arrangement.Center, Alignment.CenterVertically) {
                    TextButton({ page = current - 1 }, enabled = current > 0) { Text(ui(" Önceki")) }
                    Text("${current + 1} / ${lastPage + 1}")
                    TextButton({ page = current + 1 }, enabled = current < lastPage) { Text(ui("Sonraki")) }
                }
            }
        }
    }
}

internal fun attachmentTitle(name: String): String {
    val number = name.removePrefix("Foto-").removeSuffix(".jpg")
    if (name.startsWith("Foto-") && name.endsWith(".jpg") &&
        number.length >= 12 && number.all { it.isDigit() }
    ) return "Foto · " + number.takeLast(6)
    return name
}

@Composable
internal fun AttachmentCard(
    name: String,
    modifier: Modifier = Modifier,
    photo: String? = null,
    open: (() -> Unit)? = null,
    editing: Boolean = false,
    remove: (() -> Unit)? = null,
    showType: Boolean = true,
    report: (@Composable () -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    Surface(modifier, shape = RoundedCornerShape(16.dp), color = colors.surfaceVariant) {
        val action = if (open == null) Modifier else Modifier.clickable(onClick = open)
        Row(
            Modifier.fillMaxWidth().then(action).padding(10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                Modifier.size(80.dp, 64.dp).clip(RoundedCornerShape(10.dp))
                    .background(colors.primary.copy(alpha = .09f)),
                contentAlignment = Alignment.Center,
            ) {
                if (photo == null) Glyph("file", colors.primary)
                else AttachmentImage(photo, name, 512)
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    if (photo == null) name else attachmentTitle(name),
                    fontSize = 14.sp, fontWeight = FontWeight.Medium,
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
                val type = name.substringAfterLast('.', "").takeIf { it.length in 1..8 }
                if (showType) Text(type?.uppercase(java.util.Locale.ROOT) ?: ui("Dosya"),
                    fontSize = 12.sp, color = colors.onSurfaceVariant)
                report?.invoke()
            }
            if (editing) Glyph("edit", colors.primary)
            else if (open != null && photo == null) Glyph("download", colors.primary)
            if (remove != null) {
                IconButton(remove, Modifier.semantics { contentDescription = ui("{{p0}} kaldır", name) }) {
                    Glyph("close")
                }
            }
        }
    }
}

@Composable
internal fun AttachmentImage(path: String, description: String, limit: Int) {
    val context = LocalContext.current
    key(path, limit) {
        val bitmap by produceState<Bitmap?>(null) {
            value = withContext(Dispatchers.IO) {
                runCatching { readPhoto(context, path, limit) }.getOrNull()
            }
        }
        val image = bitmap
        if (image == null) Glyph("photo", MaterialTheme.colorScheme.primary)
        else Image(image.asImageBitmap(), description, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
    }
}
