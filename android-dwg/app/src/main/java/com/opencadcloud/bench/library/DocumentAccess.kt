package com.opencadcloud.bench

import android.content.Context
import android.net.Uri
import java.io.File

/** Resolve aliases and check ownership before opening either a snapshot or a live original. */
internal class DocumentAccess(context: Context) {
    private val origins = context.getSharedPreferences("drawing-origins", Context.MODE_PRIVATE)
    private val library = File(context.filesDir, "drawings")
    private val recent = File(context.filesDir, "recent-drawings")
    private val recovery = File(context.noBackupFilesDir, "markup-jobs")
    private val sync = DrawingSync(context)

    private fun original(uri: Uri) = origins.getString(uri.toString(), null)?.let(Uri::parse)

    fun snapshot(): (Uri) -> Boolean {
        val allowed = sync.accessibleOrigins()
        return { uri ->
            val origin = original(uri)
            // A crash between importing a snapshot and binding its origin must not
            // expose an unowned cloud copy to the next account.
            val file = uri.path?.takeIf { uri.scheme == "file" }?.let(::File)
            val path = file?.let { runCatching { it.canonicalPath }.getOrNull() }
            val unbound = origin == null && path?.startsWith(recent.path + File.separator) == true
            val privateJob = path?.startsWith(recovery.path + File.separator) == true
            !unbound && !privateJob && allowed(uri) && (origin == null || allowed(origin))
        }
    }

    fun resolve(uri: Uri): Uri? {
        val allowed = snapshot()
        if (!allowed(uri)) return null
        val target = original(uri) ?: return uri
        if (target == uri) return uri
        val local = target.path?.takeIf { target.scheme == "file" }?.let(::File)
        val inLibrary = local != null && local.isFile &&
            (local.canonicalFile.toPath().startsWith(library.canonicalFile.toPath()) || sync.isRecovery(local))
        return if (inLibrary || sync.linked(target)) target else uri
    }
}
