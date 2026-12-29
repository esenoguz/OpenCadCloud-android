package com.opencadcloud.bench

import org.json.JSONObject

internal data class DrawingAccuracy(
    val missing: Map<String, Int>,
    val incomplete: Boolean,
    val substitutions: Int,
    val missingGlyphs: Int,
    val droppedSnaps: Long,
    val missingImages: List<String> = emptyList(),
) {
    val needsReview get() = incomplete || missingGlyphs > 0 || droppedSnaps > 0
    val hasWarnings get() = needsReview || substitutions > 0

    companion object {
        fun read(report: JSONObject): DrawingAccuracy {
            val skipped = report.optJSONObject("skipped") ?: JSONObject()
            val missing = skipped.keys().asSequence()
                .filterNot { it == "hidden_layer" || it == "hidden_entity" }
                .associateWith { skipped.optInt(it) }
                .filterValues { it > 0 }.toSortedMap()
            return DrawingAccuracy(
                missing,
                missing.isNotEmpty() || !report.optBoolean("nativeComplete", true),
                report.optInt("fallbackGlyphs"),
                report.optJSONArray("missingGlyphSamples")?.length() ?: 0,
                report.optLong("droppedSnaps") + report.optLong("droppedCurves"),
                report.optJSONArray("missingImages")?.let { names ->
                    List(minOf(12, names.length())) { names.optString(it) }.filter { it.isNotBlank() }
                }.orEmpty(),
            )
        }
    }
}

// Keep only diagnostics from the selected decode. Never retain its GPU palette,
// storage key or layer specification, or replace the document's writer metadata.
internal fun JSONObject.layerDiagnostics(): JSONObject = JSONObject(this, arrayOf(
    "dwgReader", "sourceBytes", "cacheHit", "segments", "fillTriangles", "textOutlines",
    "nativeComplete", "missingImages", "skipped", "notices", "fallbackGlyphs", "missingGlyphSamples",
    "droppedSnaps", "droppedCurves", "decodeMs", "geometryMs", "snapIndexMs",
)).put("layerVariant", true)
