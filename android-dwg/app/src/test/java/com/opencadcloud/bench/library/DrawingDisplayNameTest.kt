package com.opencadcloud.bench

import java.io.File
import java.time.LocalDateTime
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Test

class DrawingDisplayNameTest {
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
