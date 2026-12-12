package com.opencadcloud.bench

import java.io.File

/** Only accepts output that has already passed the writer's preservation gate. */
internal object DrawingSaveFallback {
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
            val local = store.save(name) { output.inputStream() }.drawing.file
            check(CadTextGlyphs.sha256(local) == hash) { "Yerel kayıt doğrulanamadı." }
            CadTextGlyphs.copySidecar(output, local)
            local to (failure.message ?: "Kaynak konuma yazılamadı.")
        }
    }
}
