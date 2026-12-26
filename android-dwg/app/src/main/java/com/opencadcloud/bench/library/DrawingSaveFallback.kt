package com.opencadcloud.bench

import java.io.File
import java.io.FileNotFoundException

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
        commit: () -> Unit,
    ): Pair<File?, String?> {
        check(CadTextGlyphs.sha256(output) == hash) { "Yeni dosya doğrulanamadı." }
        return try {
            commit()
            null to null
        } catch (failure: Exception) {
            // Never retry the original provider after a failed publication. Its
            // rollback/recovery remains owned by MarkupCommit.
            // A byte-identical file from another origin may have its own drafts or sync link.
            val local = store.saveVerified(name, output, hash, reuse = false).drawing.file
            check(CadTextGlyphs.sha256(local) == hash) { "Yerel kayıt doğrulanamadı." }
            // The caller handles font metadata after establishing the durable DWG destination.
            local to reason(failure)
        }
    }
}
