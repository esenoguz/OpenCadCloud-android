package com.opencadcloud.bench

internal data class MarkupDraft(
    val start: MeasurePoint,
    val end: MeasurePoint,
    val note: String,
    val color: Int,
    val mtext: Boolean = false,
    // Only saved, unframed MTEXT previews omit the outline.
    val hideFrame: Boolean = false,
) {
    fun drawingWrites(originX: Double, originY: Double, scale: Double): List<MarkupWrite> {
        require(mtext)
        val command = DraftCommand(DraftTool.MTEXT, listOf(start, end), text = note, color = color)
        val frame = DraftCommand(
            DraftTool.POLYLINE,
            listOf(start, MeasurePoint(end.x, start.y), end, MeasurePoint(start.x, end.y)),
            closed = true, color = color,
        )
        return listOf(command, frame).map {
            val payload = it.payload(originX, originY, scale) + if (it === frame) "TEXT_FRAME" else ""
            MarkupWrite(doubleArrayOf(0.0, 0.0, 1.0, 1.0), payload, color)
        }
    }
}

internal data class MarkupWrite(
    val rect: DoubleArray, val note: String, val color: Int, val erasePenHandle: Long = 0,
    val cutFrom: Long = 0,
)

/** Remove only the submitted prefix; additions made during IO remain pending. */
internal fun acknowledgeMarkupBatch(
    pending: MutableList<MarkupDraft>,
    submitted: List<MarkupDraft>,
) {
    check(pending.take(submitted.size) == submitted)
    repeat(submitted.size) { pending.removeAt(0) }
}
