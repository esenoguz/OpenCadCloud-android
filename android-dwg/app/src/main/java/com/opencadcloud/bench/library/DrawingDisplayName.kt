package com.opencadcloud.bench

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.text.format.DateFormat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleResumeEffect
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val copyId = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}-")
internal fun String.withoutCopyId(): String = replaceFirst(copyId, "")

internal fun drawingTimeFormat(locale: Locale, zone: ZoneId, order: CharArray, fullDay: Boolean): DateTimeFormatter {
    val date = order.joinToString("-") {
        when (it) {
            'M' -> "MM"
            'd' -> "dd"
            else -> "yyyy"
        }
    }
    val clock = if (fullDay) "HH-mm" else "hh-mm a"
    return DateTimeFormatter.ofPattern("${clock}_$date", locale).withZone(zone)
}

internal fun Context.currentDrawingTimeFormat(locale: Locale = resources.configuration.locales[0]) =
    drawingTimeFormat(locale, ZoneId.systemDefault(), DateFormat.getDateFormatOrder(this), DateFormat.is24HourFormat(this))

@Composable
internal fun rememberDrawingTimeFormat(): DateTimeFormatter {
    val context = LocalContext.current
    val locale = LocalConfiguration.current.locales[0]
    fun current() = context.currentDrawingTimeFormat(locale)
    var formatter by remember(context, locale) { mutableStateOf(current()) }
    LifecycleResumeEffect(context, locale) {
        formatter = current()
        onPauseOrDispose {}
    }
    return formatter
}

// Keep the storage key intact for shortcuts, source tracking and cloud sync.
internal fun File.drawingDisplayName(formatter: DateTimeFormatter, raw: String = name): String {
    if (!raw.endsWith(".dwg", true) || !copyId.containsMatchIn(raw)) return raw
    val time = lastModified()
    val original = raw.withoutCopyId()
    if (time <= 0) return original
    return original.dropLast(4) + " - " + formatter.format(Instant.ofEpochMilli(time)) + original.takeLast(4)
}

private val copyFolder = Regex("[a-f0-9]{64}")

// Resolve the private root once, never the individual drawing on the UI thread.
private val canonicalLibraryRoots = java.util.concurrent.ConcurrentHashMap<File, String>()

private fun File.relativeLibraryPath(path: String): String? {
    if (path.startsWith(this.path + "/")) return path.substring(this.path.length + 1)
    val canonical = canonicalLibraryRoots.getOrPut(this) { canonicalPath }
    return if (path.startsWith("$canonical/")) path.substring(canonical.length + 1) else null
}

internal fun Context.libraryFile(uri: Uri): File? {
    val root = File(filesDir, "drawings")
    val relative = when {
        uri.scheme == "file" -> uri.path?.let(root::relativeLibraryPath)
        uri.scheme == "content" && uri.authority == "$packageName.documents" ->
            runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull()
        else -> null
    } ?: return null
    if (!relative.endsWith(".dwg", true) || relative.any { it == '\\' || it.code < 32 } ||
        relative.split('/').any { it.isEmpty() || it == "." || it == ".." }) return null
    return File(root, relative)
}

// Worker only. Use the provider's own directory boundary before touching local bytes.
internal fun Context.providerDrawingFile(uri: Uri): File? {
    if (uri.scheme != "content" || uri.authority != "$packageName.documents") return null
    return checkedLibraryFile(uri)
}

private fun Context.checkedLibraryFile(uri: Uri): File? {
    val file = libraryFile(uri) ?: return null
    val root = File(filesDir, "drawings")
    val resolved = DrawingLibrary(root).file(file.relativeTo(root).invariantSeparatorsPath)
    return resolved.takeIf { it.isFile && it.extension.equals("dwg", true) }
}

// A RAM scene has no disk cache, but a directly opened My Files DWG
// already has a durable source. Never promote an alias, fallback or grant.
// The staged digest remains the revision checked again before every write.
internal fun Context.ramLibrarySource(uri: Uri, origin: String, staged: DrawingOpenCoordinator.Staged): File? {
    if (staged.fallbackFile != null || origin != uri.toString()) return null
    return checkedLibraryFile(uri)?.takeIf { it.length() == staged.bytes && it == libraryFile(uri) }
}

// Build the exact local spellings once per open instead of resolving every saved URI.
internal fun Context.recentOrigins(origin: String): Set<String> {
    val file = libraryFile(Uri.parse(origin)) ?: return setOf(origin)
    val root = File(filesDir, "drawings")
    val id = file.relativeTo(root).invariantSeparatorsPath
    val provider = DocumentsContract.buildDocumentUri("$packageName.documents", id)
    return setOf(origin, provider.toString(), Uri.fromFile(file).toString(),
        Uri.fromFile(File(root.canonicalFile, id)).toString())
}

// Only content-addressed library entries participate in local Save reuse and generated labels.
internal fun Context.libraryDrawing(uri: Uri): File? = libraryFile(uri)?.takeIf {
    val parent = it.parentFile
    parent != null && parent.parentFile == File(filesDir, "drawings") && copyFolder.matches(parent.name)
}

internal fun Context.generatedDrawingCopy(uri: Uri): File? =
    libraryDrawing(uri)?.takeIf { copyId.containsMatchIn(it.name) }

// Storage identity only. Keep the actual granted URI for reading and writing.
internal fun Context.drawingStorageKey(uri: Uri): String {
    return libraryFile(uri)?.let { Uri.fromFile(it).toString() } ?: uri.toString()
}

@Composable
internal fun documentLabel(key: String, name: String, format: DateTimeFormatter): String {
    val context = LocalContext.current
    val copy = remember(context, key) { context.generatedDrawingCopy(Uri.parse(key)) } ?: return name
    return key(copy, format) {
        val label by produceState(copy.name.withoutCopyId()) {
            value = withContext(Dispatchers.IO) { copy.drawingDisplayName(format) }
        }
        label
    }
}
