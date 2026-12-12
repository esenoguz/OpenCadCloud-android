package com.opencadcloud.bench

internal data class MarkupDraft(
    val start: MeasurePoint,
    val end: MeasurePoint,
    val note: String,
    val color: Int,
)

internal data class MarkupWrite(val rect: DoubleArray, val note: String, val color: Int)

/** Remove only the submitted prefix; additions made during IO remain pending. */
internal fun acknowledgeMarkupBatch(
    pending: MutableList<MarkupDraft>,
    submitted: List<MarkupDraft>,
) {
    check(pending.take(submitted.size) == submitted)
    repeat(submitted.size) { pending.removeAt(0) }
}
