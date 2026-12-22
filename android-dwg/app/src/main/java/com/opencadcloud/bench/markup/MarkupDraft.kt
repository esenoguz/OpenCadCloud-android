package com.opencadcloud.bench

internal data class MarkupDraft(
    val start: MeasurePoint,
    val end: MeasurePoint,
    val note: String,
    val color: Int,
    val mtext: Boolean = false,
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
            MarkupWrite(doubleArrayOf(0.0, 0.0, 1.0, 1.0), it.payload(originX, originY, scale), color)
        }
    }
}

internal data class MarkupWrite(val rect: DoubleArray, val note: String, val color: Int)

/** Remove only the submitted prefix; additions made during IO remain pending. */
internal fun acknowledgeMarkupBatch(
    pending: MutableList<MarkupDraft>,
    submitted: List<MarkupDraft>,
) {
    check(pending.take(submitted.size) == submitted)
    repeat(submitted.size) { pending.removeAt(0) }
}
