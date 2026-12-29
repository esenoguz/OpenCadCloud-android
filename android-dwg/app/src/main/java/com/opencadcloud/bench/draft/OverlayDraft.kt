package com.opencadcloud.bench

import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import org.json.JSONObject

/** A null command is a real edit: it clears the previous draft. */
internal class OverlayDraftWriter<T> {
    private var initialized = false
    private var previous: T? = null

    fun writeIfChanged(snapshot: T, write: (T) -> Unit) {
        if (initialized && snapshot == previous) return
        write(snapshot)
        previous = snapshot
        initialized = true
    }
}

/** Keep publication synchronous with composition, but skip JSON encoding for unchanged edits. */
@Composable
internal fun <T> PersistOverlayDraft(journal: DraftJournal?, snapshot: T, encode: (T) -> JSONObject) {
    if (journal == null) return
    val writer = remember(journal) { OverlayDraftWriter<T>() }
    SideEffect { writer.writeIfChanged(snapshot) { journal.write(encode(it)) } }
}

/** The preview and DWG writer use the same on-screen height for a new dimension. */
internal fun DraftCommand.forCamera(transform: DrawingTransform, textPixels: Float): DraftCommand {
    if (!dimension || textHeight != null) return this
    // Retain the original zero-twist conversion for persisted draft equality.
    val height = if (transform.rotation == 0.0)
        kotlin.math.abs(transform.model(0f, 0f).x - transform.model(textPixels, 0f).x)
    else transform.modelLength(textPixels.toDouble())
    return copy(textHeight = height)
}
