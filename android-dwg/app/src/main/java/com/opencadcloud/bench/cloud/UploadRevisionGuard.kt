package com.opencadcloud.bench

/** One upload, under DrawingSync's index lock. Every chunk still checks for a
 * changed account or index, without re-reading JSON and decrypting the same session. */
internal class UploadRevisionGuard {
    private var lastRevision = -1L
    private var lastSession: String? = null

    inline fun cancelled(revision: Long, session: String?, validate: () -> Boolean): Boolean {
        if (session == null) return true
        if (lastRevision == revision && lastSession == session) return false
        if (validate()) return true
        lastRevision = revision
        lastSession = session
        return false
    }
}
