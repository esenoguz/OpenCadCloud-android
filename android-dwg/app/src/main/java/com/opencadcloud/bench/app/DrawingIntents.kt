package com.opencadcloud.bench

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import java.io.File

internal fun Intent.incomingDrawingUri(): Uri? {
    if (action != Intent.ACTION_SEND) return data
    val stream =
        if (Build.VERSION.SDK_INT >= 33) {
            getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            @Suppress("DEPRECATION") getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
        }
    val uri = stream ?: clipData?.takeIf { it.itemCount == 1 }?.getItemAt(0)?.uri
    return uri?.takeIf { it.scheme == "content" }
}

internal fun drawingReportChooser(filename: String, reportText: String): Intent =
    Intent.createChooser(
        Intent(Intent.ACTION_SEND)
            .setType("text/plain")
            .putExtra(Intent.EXTRA_TEXT, "$filename\n$reportText\nVulkan 1.1+"),
        ui("Paylaş"),
    )

internal fun drawingLinkChooser(name: String, link: String): Intent =
    Intent.createChooser(
        Intent(Intent.ACTION_SEND)
            .setType("text/plain")
            .putExtra(Intent.EXTRA_TEXT, link)
            .putExtra(Intent.EXTRA_SUBJECT, name),
        ui("Link paylaş"),
    )

// A RAM save grants file actions on the library copy only. It never grants
// editing rights on the provider document or changes the tab's identity.
internal class SavedRamShare private constructor(
    val displayed: DisplayedShare, val file: File, private val savedOffline: Boolean,
) {
    val uri = Uri.fromFile(file)
    val binding = displayed.binding.copy(uri = uri.toString())

    fun matches(visible: DraftBinding?) = displayed.current() && displayed.binding == visible

    // Only a device-only save can survive the next login. Never carry over a queued action.
    fun afterLogin(generation: Long, library: List<LocalDrawing>, access: (Uri) -> Boolean): SavedRamShare? {
        if (!savedOffline || generation != displayed.generation + 1 ||
            !access(Uri.parse(displayed.binding.uri)) || !access(uri)) return null
        val saved = library.firstOrNull { it.file == file } ?: return null
        if (saved.bytes <= 0 || file.length() != saved.bytes ||
            runCatching { CadTextGlyphs.sha256(file) }.getOrNull() != binding.revision) return null
        return from(displayed.copy(generation = generation), saved, library)
    }

    companion object {
        fun from(displayed: DisplayedShare, saved: LocalDrawing, library: List<LocalDrawing>,
                 savedOffline: Boolean = false) =
            if (saved in library && displayed.current()) SavedRamShare(displayed, saved.file, savedOffline) else null
    }
}

internal data class UploadChoice(
    val expected: DisplayedShare,
    val target: Uri,
    val linked: CloudDestination?,
) {
    fun matches(binding: DraftBinding?, opened: Uri?) =
        expected.current() && expected.binding == binding && opened?.toString() == expected.binding.uri
}

internal data class DisplayedShare(val binding: DraftBinding, val generation: Long) {
    fun current() = generation == CloudSessionStore.changes.value

    // Worker only. Keep the storage name for reopening and server lookups.
    fun label(context: Context, fallback: String): String =
        context.generatedDrawingCopy(Uri.parse(binding.uri))
            ?.drawingDisplayName(context.currentDrawingTimeFormat()) ?: fallback

    fun verify(hash: String) {
        check(current()) { "Oturum değişti." }
        check(hash == binding.revision) { "Dosya değişmiş. Yeniden açın." }
    }
}

// Equal DWG bytes may be shared from different documents. Reuse the data,
// never the previous document's filename in the URI or display metadata.
internal const val SHARE_FILE = "drawing.dwg"
internal fun Context.drawingShareStore() = LocalDrawings(File(cacheDir, "shared-drawings/snapshots"))

internal fun Context.createDrawingShareSnapshot(name: String, source: File, expected: DisplayedShare): Uri {
    // A separate snapshot survives switching drawings while another app reads it.
    val copy =
        drawingShareStore().shareCopy(SHARE_FILE, source, expected.binding.revision)
    return drawingShareUri(copy, expected, name)
}

internal fun Context.drawingShareUri(copy: File, expected: DisplayedShare, label: String): Uri {
    check(expected.current()) { "Oturum değişti." }
    return androidx.core.content.FileProvider.getUriForFile(this, "$packageName.files", copy, label)
}

internal fun Context.drawingFileChooser(name: String, uri: Uri): Intent {
    val send =
        Intent(Intent.ACTION_SEND)
            .setType("application/acad")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    send.clipData = android.content.ClipData.newUri(contentResolver, name, uri)
    return Intent.createChooser(send, ui("DWG paylaş"))
}
