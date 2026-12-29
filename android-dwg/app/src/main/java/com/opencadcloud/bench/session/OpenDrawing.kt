package com.opencadcloud.bench.session

/** Cloud I/O and the final digest comparison belong to DrawingSync. */
internal object OpenDrawing {
    // Cloud refresh is optional. The caller still verifies the local DWG before decoding.
    fun refreshIfOnline(networkAllowed: Boolean, refresh: () -> Unit) {
        if (!networkAllowed) return
        try {
            refresh()
        } catch (_: Exception) {
            // Connection loss or permission changes must not prevent opening a local copy.
        }
    }

    fun shouldRefresh(
        uri: String,
        activeUri: String?,
        state: String,
        fileId: String,
    ): Boolean = uri == activeUri && (state == "synced" || state == "pull") && fileId.isNotBlank()

    enum class Action {
        KEEP_LOCAL,
        CLEAR_ERROR,
        DOWNLOAD,
    }

    fun afterHead(
        uri: String,
        activeUri: String?,
        currentRequest: Boolean,
        baseVersion: String,
        remoteVersion: String,
        hasError: Boolean,
    ): Action = when {
        !currentRequest || uri != activeUri -> Action.KEEP_LOCAL
        remoteVersion != baseVersion -> Action.DOWNLOAD
        hasError -> Action.CLEAR_ERROR
        else -> Action.KEEP_LOCAL
    }
}
