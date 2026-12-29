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
        // Android may expose the same app directory through /data/user/0
        // and /data/data. Compare both sides in the canonical namespace.
        val recentRoot = recent.canonicalPath + File.separator
        val recoveryRoot = recovery.canonicalPath + File.separator
        return { uri ->
            val origin = original(uri)
            // A crash between importing a snapshot and binding its origin must not
            // expose an unowned cloud copy to the next account.
            val file = uri.path?.takeIf { uri.scheme == "file" }?.let(::File)
            val path = file?.let { runCatching { it.canonicalPath }.getOrNull() }
            val unbound = origin == null && path?.startsWith(recentRoot) == true
            val privateJob = path?.startsWith(recoveryRoot) == true
            (uri.scheme != "file" || path != null) && !unbound && !privateJob &&
                allowed(uri) && (origin == null || allowed(origin))
        }
    }

    fun resolve(uri: Uri): Uri? = resolve(uri, snapshot())

    data class OpenSource(val uri: Uri, val fallback: File?)

    // Return to the original SAF document before consulting an in-memory
    // scene. Keep the exact granted URI, never the normalized tab key.
    fun sourceForOpen(uri: Uri, tabSource: Uri?, refreshDocument: Boolean): OpenSource? {
        val allowed = snapshot()
        val resolved = resolve(uri, allowed) ?: return null
        val redirected = if (resolved != uri && uri.scheme == "file") uri.path?.let(::File) else null
        if (!refreshDocument) return OpenSource(resolved, redirected)

        val target = original(resolved) ?: resolved
        if (target.scheme != "content" || "document" !in target.pathSegments)
            return OpenSource(resolved, redirected)
        if (!allowed(target)) return null
        val alias = if (resolved != target) resolved else tabSource
        val copy = alias?.takeIf { it.scheme == "file" && original(it) == target && allowed(it) }
            ?.path?.let(::File)?.takeIf {
                it.isFile && it.canonicalFile.toPath().startsWith(recent.canonicalFile.toPath())
            }
        return OpenSource(target, copy)
    }

    private fun resolve(uri: Uri, allowed: (Uri) -> Boolean): Uri? {
        if (!allowed(uri)) return null
        val target = original(uri) ?: return uri
        if (target == uri) return uri
        val local = target.path?.takeIf { target.scheme == "file" }?.let(::File)
        val inLibrary = local != null && local.isFile &&
            (local.canonicalFile.toPath().startsWith(library.canonicalFile.toPath()) || sync.isRecovery(local))
        return if (inLibrary || sync.linked(target)) target else uri
    }
}
