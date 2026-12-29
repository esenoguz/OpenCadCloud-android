package com.opencadcloud.bench

import org.json.JSONObject

/** Per-source limits calculated during compact import. A frame and its text
 * already occupy separate writes. Existing handles keep their original editor. */
internal data class CompactEditBudget(
    val pen: Int = 256,
    val text: Int = 512,
    val clouds: Int = 128,
    val dimension: Boolean = true,
    val xyRows: Int = 256,
    val xyzRows: Int = 256,
) {
    fun exceeded(
        kind: ExternalMarkup.Kind, handle: Long, delete: Boolean, batch: List<MarkupWrite>, note: String,
    ): Boolean {
        if (handle != 0L || delete) return false
        return when (kind) {
            ExternalMarkup.Kind.PEN -> batch.size > pen && batch.none { it.erasePenHandle != 0L }
            ExternalMarkup.Kind.BOX_ADD -> maxOf(1, batch.size) > text
            ExternalMarkup.Kind.CLOUD -> maxOf(1, batch.size) > clouds
            ExternalMarkup.Kind.DIMENSION -> !dimension
            ExternalMarkup.Kind.TABLE -> {
                // planTable has already validated the count and elevation flag.
                val fields = note.split(' ', limit = 5)
                fields[3].toInt() > if (fields[1] == "1") xyzRows else xyRows
            }
            ExternalMarkup.Kind.BOX_CHANGE, ExternalMarkup.Kind.POLYLINE -> false
        }
    }

    companion object {
        fun from(report: JSONObject): CompactEditBudget {
            val values = report.optJSONArray("editBudget") ?: return CompactEditBudget()
            return CompactEditBudget(
                values.getInt(1), values.getInt(2), values.getInt(3),
                values.getInt(4) == 1, values.getInt(5), values.getInt(6),
            )
        }
    }
}
