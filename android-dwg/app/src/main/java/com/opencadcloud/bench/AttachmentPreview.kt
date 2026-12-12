package com.opencadcloud.bench

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
internal fun AttachmentPreview(names: String, uris: String, onRemove: ((String) -> Unit)? = null) {
    val context = LocalContext.current
    val entries =
        remember(names, uris) { names.lines().filter { it.isNotBlank() }.zip(uris.lines()) }
    val photos by
        produceState<List<Pair<String, String>>?>(null, entries) {
            value =
                withContext(Dispatchers.IO) {
                    entries.filter { (name, uri) ->
                        runCatching {
                                context.contentResolver
                                    .getType(Uri.parse(uri))
                                    ?.startsWith("image/") == true
                            }
                            .getOrDefault(false) ||
                            name.substringAfterLast('.').lowercase() in
                                setOf("jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "heif")
                    }
                }
        }
    val images = photos ?: emptyList()
    var page by remember { mutableIntStateOf(0) }
    val lastPage = ((images.size - 1) / 3).coerceAtLeast(0)
    val current = page.coerceIn(0, lastPage)
    LaunchedEffect(lastPage) { page = page.coerceAtMost(lastPage) }
    Column(Modifier.fillMaxWidth().padding(top = 20.dp)) {
        if (images.isNotEmpty()) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                repeat(3) { slot ->
                    val entry = images.getOrNull(current * 3 + slot)
                    if (entry == null) Spacer(Modifier.weight(1f))
                    else
                        key(entry.second) {
                            Column(Modifier.weight(1f)) {
                                val bitmap by
                                    produceState<Bitmap?>(null, entry.second) {
                                        value =
                                            withContext(Dispatchers.IO) {
                                                runCatching {
                                                        val uri = Uri.parse(entry.second)
                                                        val bounds =
                                                            BitmapFactory.Options().apply {
                                                                inJustDecodeBounds = true
                                                            }
                                                        context.contentResolver
                                                            .openInputStream(uri)
                                                            ?.use {
                                                                BitmapFactory.decodeStream(
                                                                    it,
                                                                    null,
                                                                    bounds,
                                                                )
                                                            }
                                                        var sample = 1
                                                        while (
                                                            bounds.outWidth / sample > 384 ||
                                                                bounds.outHeight / sample > 384
                                                        ) sample *= 2
                                                        context.contentResolver
                                                            .openInputStream(uri)
                                                            ?.use {
                                                                BitmapFactory.decodeStream(
                                                                    it,
                                                                    null,
                                                                    BitmapFactory.Options().apply {
                                                                        inSampleSize = sample
                                                                    },
                                                                )
                                                            }
                                                    }
                                                    .getOrNull()
                                            }
                                    }
                                Box(
                                    Modifier.fillMaxWidth()
                                        .aspectRatio(1f)
                                        .border(
                                            1.dp,
                                            MaterialTheme.colorScheme.outlineVariant,
                                            RoundedCornerShape(12.dp),
                                        )
                                        .padding(3.dp)
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(MaterialTheme.colorScheme.surfaceVariant),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    bitmap?.let {
                                        Image(
                                            it.asImageBitmap(),
                                            entry.first,
                                            Modifier.fillMaxSize(),
                                            contentScale = ContentScale.Fit,
                                        )
                                    } ?: Glyph("photo")
                                }
                                if (onRemove != null)
                                    TextButton(
                                        onClick = { onRemove(entry.second) },
                                        modifier = Modifier.align(Alignment.CenterHorizontally),
                                    ) {
                                        Glyph("close")
                                        Text(ui("Kaldır"), fontSize = 10.sp)
                                    }
                                Text(
                                    entry.first,
                                    fontSize = 10.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.padding(top = 4.dp),
                                )
                            }
                        }
                }
            }
            if (images.size > 3)
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center,
                ) {
                    TextButton(onClick = { page = current - 1 }, enabled = current > 0) {
                        Text("‹", fontSize = 22.sp)
                        Text(ui(" Önceki"), fontSize = 11.sp)
                    }
                    Text("${current+1} / ${lastPage+1}", fontSize = 11.sp)
                    TextButton(onClick = { page = current + 1 }, enabled = current < lastPage) {
                        Text(ui("Sonraki"), fontSize = 11.sp)
                        Text("›", fontSize = 22.sp)
                    }
                }
        }
        if (photos != null)
            entries
                .filter { it !in images }
                .forEach { entry ->
                    Surface(
                        Modifier.fillMaxWidth().padding(vertical = 4.dp),
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant,
                    ) {
                        Row(
                            Modifier.padding(start = 16.dp, end = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Glyph("file")
                            Spacer(Modifier.width(12.dp))
                            Text(
                                entry.first,
                                modifier = Modifier.weight(1f),
                                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                                fontSize = 12.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (onRemove != null)
                                IconButton(onClick = { onRemove(entry.second) }) {
                                    Box(
                                        Modifier.semantics {
                                            contentDescription = ui("{{p0}} kaldır", entry.first)
                                        }
                                    ) {
                                        Glyph("close")
                                    }
                                }
                        }
                    }
                }
    }
}
