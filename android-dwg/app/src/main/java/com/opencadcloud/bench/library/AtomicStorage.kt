package com.opencadcloud.bench

import android.util.AtomicFile
import java.io.OutputStream

/** Surface delayed write errors before AtomicFile replaces the last good index. */
internal inline fun AtomicFile.commitContents(write: (OutputStream) -> Unit) {
    val stream = startWrite()
    var ready = false
    try {
        write(stream)
        stream.fd.sync()
        ready = true
    } finally {
        if (ready) finishWrite(stream) else failWrite(stream)
    }
}
