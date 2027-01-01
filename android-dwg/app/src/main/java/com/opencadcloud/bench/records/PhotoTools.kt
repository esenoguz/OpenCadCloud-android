package com.opencadcloud.bench

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.FileProvider
import androidx.exifinterface.media.ExifInterface
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun photoFile(context: Context, temporary: Boolean = false): File {
    if (temporary) return DrawingPhotoScratch.create(context.cacheDir)
    val folder = File(context.filesDir, "attachments")
    return File.createTempFile("Foto-", ".jpg", folder.apply { mkdirs() })
}

internal fun photoUri(context: Context, file: File) =
    FileProvider.getUriForFile(context, "${context.packageName}.files", file).toString()

internal fun readPhoto(context: Context, value: String, limit: Int): Bitmap {
    val uri = if (value.startsWith("/")) Uri.fromFile(File(value)) else Uri.parse(value)
    fun stream() =
        if (uri.scheme == "file") File(requireNotNull(uri.path)).inputStream()
        else requireNotNull(context.contentResolver.openInputStream(uri))
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    stream().use { BitmapFactory.decodeStream(it, null, options) }
    require(options.outWidth > 0 && options.outHeight > 0)
    options.inSampleSize = 1
    while (maxOf(options.outWidth, options.outHeight) / options.inSampleSize > limit) options
        .inSampleSize *= 2
    options.inJustDecodeBounds = false
    options.inPreferredConfig = Bitmap.Config.ARGB_8888
    val image = requireNotNull(stream().use { BitmapFactory.decodeStream(it, null, options) })
    val exif = runCatching { stream().use { ExifInterface(it) } }.getOrNull() ?: return image
    if (!exif.isFlipped && exif.rotationDegrees == 0) return image
    val matrix =
        Matrix().apply {
            if (exif.isFlipped) postScale(-1f, 1f)
            postRotate(exif.rotationDegrees.toFloat())
        }
    return Bitmap.createBitmap(image, 0, 0, image.width, image.height, matrix, true)
}

internal fun cropPixels(w: Int, h: Int, a: Offset, b: Offset): List<Int>? {
    val left = minOf(a.x, b.x).toInt().coerceIn(0, w)
    val top = minOf(a.y, b.y).toInt().coerceIn(0, h)
    val width = maxOf(a.x, b.x).toInt().coerceIn(0, w) - left
    val height = maxOf(a.y, b.y).toInt().coerceIn(0, h) - top
    return if (width < 2 || height < 2) null else listOf(left, top, width, height)
}

private data class InkLine(val color: Int, val points: MutableList<Offset>)

@Composable
internal fun PhotoViewer(
    uri: String,
    close: () -> Unit,
    replace: ((String) -> Unit)? = null,
    remove: (() -> Unit)? = null,
    temporary: Boolean = false,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var bitmap by remember(uri) { mutableStateOf<Bitmap?>(null) }
    var failed by remember(uri) { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var crop by remember { mutableStateOf(false) }
    var rect by remember { mutableStateOf<List<Int>?>(null) }
    val lines = remember(uri) { mutableStateListOf<InkLine>() }
    var color by remember { mutableIntStateOf(android.graphics.Color.RED) }
    var changed by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf(false) }
    LaunchedEffect(uri) {
        bitmap =
            withContext(Dispatchers.IO) {
                runCatching { readPhoto(context, uri, 2560) }.getOrNull()
            }
        failed = bitmap == null
    }
    Dialog({ if (!busy) close() }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = Color(0xff10151c), contentColor = Color.White) {
            Column(
                Modifier.fillMaxSize().safeDrawingPadding()
                    .padding(top = if (LocalAppLayout.current.window == WindowLayout.Compact) 0.dp else 32.dp)
                    .padding(8.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(close, enabled = !busy) {
                        Glyph("back", Color.White)
                        Spacer(Modifier.width(6.dp))
                        Text(ui("Geri"), color = Color.White)
                    }
                    if (replace != null)
                        Text(
                            ui("Fotoğrafı düzenle"),
                            style = MaterialTheme.typography.titleSmall,
                        )
                    Spacer(Modifier.weight(1f))
                    if (remove != null)
                        TextButton({ confirm = true }, enabled = !busy) {
                            Glyph("trash", Color(0xffff8585))
                        }
                    val src = bitmap
                    if (src != null && replace != null)
                        Button(
                            {
                                busy = true
                                scope.launch {
                                    var unpublished: File? = null
                                    try {
                                        withContext(Dispatchers.IO) {
                                            val out =
                                                if (lines.isEmpty()) src
                                                else src.copy(Bitmap.Config.ARGB_8888, true)
                                            val canvas =
                                                if (lines.isEmpty()) null
                                                else android.graphics.Canvas(out)
                                            for (line in lines) {
                                                val paint =
                                                    android.graphics.Paint(1).apply {
                                                        this.color = line.color
                                                        strokeWidth =
                                                            maxOf(src.width, src.height) / 240f
                                                        strokeCap = android.graphics.Paint.Cap.ROUND
                                                    }
                                                for (i in 1 until line.points.size) {
                                                    val a = line.points[i - 1]
                                                    val b = line.points[i]
                                                    canvas!!.drawLine(a.x, a.y, b.x, b.y, paint)
                                                }
                                            }
                                            val file = photoFile(context, temporary)
                                            unpublished = file
                                            file.outputStream().use {
                                                check(
                                                    out.compress(
                                                        Bitmap.CompressFormat.JPEG,
                                                        94,
                                                        it,
                                                    )
                                                )
                                            }
                                            if (temporary) file.absolutePath else photoUri(context, file)
                                        }.let { uri ->
                                            unpublished = null
                                            replace(uri)
                                            close()
                                        }
                                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                        throw cancelled
                                    } catch (_: Exception) {
                                        failed = true
                                    } finally {
                                        unpublished?.delete()
                                        busy = false
                                    }
                                }
                            },
                            colors =
                                ButtonDefaults.buttonColors(
                                    containerColor = Color(0xff66e1d0),
                                    contentColor = Color(0xff102422),
                                ),
                            enabled = !busy && !crop && (changed || lines.isNotEmpty()),
                        ) {
                            Text(ui("Kaydet"))
                        }
                }
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (failed) Text(ui("Fotoğraf işlenemedi"))
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    val src = bitmap
                    if (src == null && !failed) CircularProgressIndicator()
                    if (src != null) {
                        val ratio = src.width.toFloat() / src.height
                        val input =
                            if (replace == null || busy) Modifier
                            else
                                Modifier.pointerInput(src, crop, color) {
                                    fun map(p: Offset) =
                                        Offset(
                                            (p.x / size.width).coerceIn(0f, 1f) * src.width,
                                            (p.y / size.height).coerceIn(0f, 1f) * src.height,
                                        )
                                    var from = Offset.Zero
                                    detectDragGestures(
                                        onDragStart = {
                                            from = map(it)
                                            if (crop) rect = null
                                            else lines.add(InkLine(color, mutableStateListOf(from)))
                                        }
                                    ) { change, _ ->
                                        change.consume()
                                        if (crop)
                                            rect =
                                                cropPixels(
                                                    src.width,
                                                    src.height,
                                                    from,
                                                    map(change.position),
                                                )
                                        else lines.lastOrNull()?.points?.add(map(change.position))
                                    }
                                }
                        Canvas(Modifier.aspectRatio(ratio).clipToBounds().then(input)) {
                            drawImage(
                                src.asImageBitmap(),
                                dstSize =
                                    androidx.compose.ui.unit.IntSize(
                                        size.width.toInt(),
                                        size.height.toInt(),
                                    ),
                            )
                            val sx = size.width / src.width
                            val sy = size.height / src.height
                            for (line in lines) {
                                for (i in 1 until line.points.size) {
                                    val a = line.points[i - 1]
                                    val b = line.points[i]
                                    drawLine(
                                        Color(line.color),
                                        Offset(a.x * sx, a.y * sy),
                                        Offset(b.x * sx, b.y * sy),
                                        size.maxDimension / 240f,
                                        androidx.compose.ui.graphics.StrokeCap.Round,
                                    )
                                }
                            }
                            rect?.let { (x, y, w, h) ->
                                drawRect(
                                    Color.White,
                                    Offset(x * sx, y * sy),
                                    androidx.compose.ui.geometry.Size(w * sx, h * sy),
                                    style = Stroke(2.dp.toPx()),
                                )
                            }
                        }
                    }
                }
                val src = bitmap
                if (src != null && replace != null && !busy) {
                    Text(
                        if (crop)
                            ui("Kalacak alanı sürükleyerek seçin")
                        else
                            ui("Kalemle veya parmağınızla çizin"),
                        style = MaterialTheme.typography.labelMedium,
                        color = Color(0xffb3c4cf),
                        modifier = Modifier.padding(vertical = 6.dp),
                    )
                    Column(
                        Modifier.background(Color(0xff202b36), RoundedCornerShape(22.dp))
                            .padding(horizontal = 10.dp, vertical = 3.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        @Composable
                        fun tool(label: String, icon: String, action: () -> Unit) {
                            TextButton(action) {
                                Glyph(icon, Color(0xff79e2d5))
                                Spacer(Modifier.width(5.dp))
                                Text(label, color = Color.White)
                            }
                        }
                        if (crop) {
                            Row {
                                tool(ui("Vazgeç"), "close") {
                                    crop = false
                                    rect = null
                                }
                                rect?.let { (x, y, w, h) ->
                                    tool(ui("Uygula"), "check") {
                                        bitmap = Bitmap.createBitmap(src, x, y, w, h)
                                        lines.forEach { line ->
                                            line.points.replaceAll {
                                                it - Offset(x.toFloat(), y.toFloat())
                                            }
                                        }
                                        changed = true
                                        crop = false
                                        rect = null
                                    }
                                }
                            }
                        } else {
                            Row {
                                for (c in
                                    listOf(
                                        0xffff3636,
                                        0xffffda40,
                                        0xff36bfff,
                                        0xffffffff,
                                        0xff111111,
                                    )) {
                                    Box(
                                        Modifier.size(46.dp)
                                            .clickable { color = c.toInt() }
                                            .padding(7.dp)
                                            .background(Color(c), CircleShape)
                                            .border(
                                                if (color == c.toInt()) 3.dp else 1.dp,
                                                Color.LightGray,
                                                CircleShape,
                                            )
                                    )
                                }
                            }
                            Row(Modifier.horizontalScroll(rememberScrollState())) {
                                tool(ui("Geri al"), "undo") {
                                    if (lines.isNotEmpty()) lines.removeAt(lines.lastIndex)
                                }
                                tool(ui("Kırp"), "crop") { crop = true }
                                tool(ui("Döndür"), "rotate") {
                                    bitmap =
                                        Bitmap.createBitmap(
                                            src,
                                            0,
                                            0,
                                            src.width,
                                            src.height,
                                            Matrix().apply { postRotate(90f) },
                                            false,
                                        )
                                    lines.forEach { line ->
                                        line.points.replaceAll { Offset(src.height - it.y, it.x) }
                                    }
                                    changed = true
                                }
                            }
                        }
                    }
                }
            }
            if (confirm && remove != null)
                AlertDialog(
                    onDismissRequest = { confirm = false },
                    title = {
                        Text(
                            ui("Fotoğraf eklerden kaldırılsın mı?")
                        )
                    },
                    confirmButton = {
                        TextButton({
                            remove()
                            close()
                        }) {
                            Text(ui("Kaldır"))
                        }
                    },
                    dismissButton = { TextButton({ confirm = false }) { Text(ui("Vazgeç")) } },
                )
        }
    }
}
