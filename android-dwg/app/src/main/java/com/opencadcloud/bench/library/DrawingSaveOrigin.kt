package com.opencadcloud.bench

import android.net.Uri
import java.io.File

/** Never commit edits to disposable cloud/cache inputs or stale aliases to them. */
internal object DrawingSaveOrigin {
    fun target(opened: Uri, alias: String?, durable: File, cache: File): Uri {
        val candidate = alias?.let(Uri::parse) ?: opened
        val transient =
            candidate.scheme == "file" &&
                candidate.path?.let {
                    File(it).canonicalFile.toPath().startsWith(cache.canonicalFile.toPath())
                } == true
        return if (transient) Uri.fromFile(durable) else candidate
    }
}
