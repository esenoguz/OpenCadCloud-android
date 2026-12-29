package com.opencadcloud.bench

import android.content.Context
import android.net.Uri
import java.io.File
import java.io.FileNotFoundException

internal data class DrawingPublication(
    val local: File?,
    val warning: String?,
    val conflict: Boolean = false,
    val independent: Boolean = false,
) {
    fun redirectOrigins(app: Context, original: Uri, opened: Uri, source: File) {
        // A concurrent revision and the saved fork are independent documents.
        if (local == null || conflict || independent) return
        val origins = app.getSharedPreferences("drawing-origins", Context.MODE_PRIVATE)
        val aliases = origins.all.filterValues { it == original.toString() }.keys
        val editor = origins.edit()
        val redirects = aliases + listOf(opened.toString(), original.toString(),
            Uri.fromFile(source).toString())
        redirects.forEach { editor.putString(it, Uri.fromFile(local).toString()) }
        check(editor.commit())
    }
}

/** Only accepts output that has already passed the writer's preservation gate. */
internal object DrawingSaveFallback {
    // Providers may include absolute paths in their exceptions. Preserve recovery instructions
    // from MarkupCommit when an actual write failed and rollback was needed.
    fun reason(failure: Exception): String = when (failure) {
        is FileNotFoundException -> "Orijinal dosya okunamıyor."
        is SecurityException -> "Kaynak konuma yazılamadı."
        else -> failure.message ?: "Kaynak konuma yazılamadı."
    }

    fun commitOrKeepLocal(
        output: File,
        hash: String,
        name: String,
        store: LocalDrawings,
        indexedName: String? = null,
        commit: () -> Unit,
    ): DrawingPublication {
        check(CadTextGlyphs.sha256(output) == hash) { "Yeni dosya doğrulanamadı." }
        return try {
            commit()
            DrawingPublication(null, null)
        } catch (failure: Exception) {
            // Never retry the original provider after a failed publication. Its
            // rollback/recovery remains owned by MarkupCommit.
            // A byte-identical file from another origin may have its own drafts or sync link.
            // A changed writer output must not become a visible recovery drawing.
            check(CadTextGlyphs.sha256(output) == hash) { "Yeni dosya doğrulanamadı." }
            // A failed indexed edit keeps its job-bound recovery identity. Do not
            // redirect the original URI or attach this copy to its cloud link.
            val local = if (indexedName == null) store.saveRecovery(name, output, hash).drawing.file
                else store.saveVerified(indexedName, output, hash, exactName = true).drawing.file
            check(CadTextGlyphs.sha256(local) == hash) { "Yerel kayıt doğrulanamadı." }
            // The caller handles font metadata after establishing the durable DWG destination.
            DrawingPublication(local, reason(failure), failure is DrawingRevisionConflict, independent = indexedName != null)
        }
    }
}
