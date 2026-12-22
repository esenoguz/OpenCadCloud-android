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
        "Test raporu",
    )

internal fun drawingLinkChooser(name: String, link: String): Intent =
    Intent.createChooser(
        Intent(Intent.ACTION_SEND)
            .setType("text/plain")
            .putExtra(Intent.EXTRA_TEXT, link)
            .putExtra(Intent.EXTRA_SUBJECT, name),
        "Link paylaş",
    )

internal fun Context.createDrawingShareSnapshot(name: String, source: File): Uri {
    // A separate snapshot survives switching drawings while another app reads it.
    val copy =
        LocalDrawings(File(cacheDir, "shared-drawings"))
            .save(name) { source.inputStream() }
            .drawing
            .file
    return androidx.core.content.FileProvider.getUriForFile(this, "$packageName.files", copy)
}

internal fun Context.drawingFileChooser(name: String, uri: Uri): Intent {
    val send =
        Intent(Intent.ACTION_SEND)
            .setType("application/acad")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    send.clipData = android.content.ClipData.newUri(contentResolver, name, uri)
    return Intent.createChooser(send, "DWG paylaş")
}
