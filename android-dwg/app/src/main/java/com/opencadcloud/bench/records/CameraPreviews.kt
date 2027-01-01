package com.opencadcloud.bench

import java.io.File

/** Keep imported camera originals only while their preview is open. */
internal class CameraPreviews {
    private val ready = mutableSetOf<File>()
    private var closed = false

    @Synchronized fun finish(file: File, imported: Boolean) {
        if (closed || !imported) file.delete() else ready.add(file)
    }

    @Synchronized fun close() {
        closed = true
        ready.forEach { it.delete() }
        ready.clear()
    }
}
