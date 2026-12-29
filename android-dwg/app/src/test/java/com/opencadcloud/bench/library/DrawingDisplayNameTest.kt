package com.opencadcloud.bench

import java.io.File
import java.time.LocalDateTime
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Test

class DrawingDisplayNameTest {
    @Test fun shareLabelUsesTheSelectedNameAndPreservesTheDwgExtension() {
        assertEquals("Second.dwg", drawingShareLabel("folder/Second.DWG"))
        assertEquals("a_b.dwg", drawingShareLabel("a?b.dwg"))
        assertEquals("測".repeat(76) + ".dwg", drawingShareLabel("測".repeat(120) + ".dwg"))
    }

    @Test fun independentCopiesKeepOnePrivatePrefixAndTheOriginalStem() {
        val dir = File("drawings")
        val first = localDrawingTarget(dir, "Şantiye 01.dwg", independent = true)
        val second = localDrawingTarget(dir, first.name, independent = true)
        org.junit.Assert.assertNotEquals(first, second)
        assertEquals("Şantiye 01.dwg", second.name.withoutCopyId())
        val wide = localDrawingTarget(dir, "測".repeat(120) + ".dwg", independent = true)
        assertEquals("測".repeat(63) + ".dwg", wide.name.withoutCopyId())
        val pair = localDrawingTarget(dir, "a".repeat(118) + "📐.dwg", independent = true)
        assertEquals("a".repeat(118) + ".dwg", pair.name.withoutCopyId())
    }

    @Test fun replacesOnlyPrivateCopyPrefixWithLocalTime() {
        val raw = "00000000-0000-4000-8000-000000000001-Sample Plan.dwg"
        val file = object : File(raw) {
            override fun lastModified() = LocalDateTime.of(2026, 4, 23, 14, 23)
                .atZone(ZoneId.of("Europe/Istanbul")).toInstant().toEpochMilli()
        }
        val tr = drawingTimeFormat(java.util.Locale.forLanguageTag("tr-TR"), ZoneId.of("Europe/Istanbul"), "dMy".toCharArray(), true)
        val us = drawingTimeFormat(java.util.Locale.US, ZoneId.of("America/New_York"), "Mdy".toCharArray(), false)
        assertEquals("Sample Plan - 14-23_23-04-2026.dwg", file.drawingDisplayName(tr))
        assertEquals("Sample Plan - 07-23 AM_04-23-2026.dwg", file.drawingDisplayName(us))
        assertEquals(raw, file.name)
        assertEquals("Sample Plan.dwg", File("Sample Plan.dwg").drawingDisplayName(tr))
    }
}
