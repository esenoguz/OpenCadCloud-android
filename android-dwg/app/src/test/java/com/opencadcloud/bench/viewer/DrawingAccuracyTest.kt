package com.opencadcloud.bench

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DrawingAccuracyTest {
    @Test fun missingGlyphsAndDroppedCurvePicksIndependentlyRequireReview() {
        val glyphs = DrawingAccuracy.read(JSONObject("""{"missingGlyphSamples":["U+0378"]}"""))
        assertTrue(glyphs.needsReview)
        assertEquals(1, glyphs.missingGlyphs)
        val partial = DrawingAccuracy.read(JSONObject("""{"droppedSnaps":3,"droppedCurves":5}"""))
        assertTrue(partial.needsReview)
        assertEquals(8L, partial.droppedSnaps)
    }

    @Test fun layerDiagnosticsKeepOnlyTheSelectedSceneWarningsAndCounters() {
        val decoded = JSONObject("""{"skipped":{"hidden_layer":934,"IMAGE_external_pixels":1},
            "segments":42,"droppedCurves":2,"gpuMaterials":[1],"layerSpec":"private","exactKey":"key"}""")
        val report = decoded.layerDiagnostics()
        assertTrue(report.getBoolean("layerVariant"))
        assertEquals(42, report.getInt("segments"))
        assertEquals(DrawingAccuracy.read(decoded), DrawingAccuracy.read(report))
        assertEquals(mapOf("IMAGE_external_pixels" to 1), DrawingAccuracy.read(report).missing)
        assertEquals(4, report.length())
        assertTrue(decoded.has("gpuMaterials"))
        assertFalse(decoded.has("layerVariant"))
        assertFalse(DrawingAccuracy.read(JSONObject().layerDiagnostics()).hasWarnings)
    }

    @Test fun intentionallyInvisibleObjectsAreNotMissing() {
        val report = JSONObject("""{"skipped":{"hidden_layer":12,"hidden_entity":3}}""")
        assertFalse(DrawingAccuracy.read(report).hasWarnings)
        report.put("fallbackGlyphs", 40)
        assertTrue(DrawingAccuracy.read(report).hasWarnings)
        assertFalse(DrawingAccuracy.read(report).needsReview)
        report.put("droppedSnaps", 2)
        assertTrue(DrawingAccuracy.read(report).needsReview)
        report.getJSONObject("skipped").put("missing_block", 3)
        assertEquals(mapOf("missing_block" to 3), DrawingAccuracy.read(report).missing)
    }
}
