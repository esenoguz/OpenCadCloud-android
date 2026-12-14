package com.opencadcloud.bench

import org.junit.Assert.*
import org.junit.Test

class MarkupLinesTest {
    @Test fun zoomScalesWithoutReflow() {
        val lines = MarkupLines("CloudTwoABCDEFGHIJKLMNOPQRSTUVWXYZ")
        assertEquals("CloudTwoABCDEFGHIJKLMNOP\nQRSTUVWXYZ", lines.display)
        assertEquals(2, lines.rows)
        assertEquals(24, lines.columns)
        assertEquals(lines.fit(800.0, 300.0) / 4, lines.fit(200.0, 75.0), 1e-8)
        assertEquals(10.0, MarkupLines("1234567890").fit(150.0, 100.0), 1e-8)
        assertEquals(10.0, MarkupLines("a\nb").fit(150.0, 45.0), 1e-8)
    }

    @Test fun explicitBreaksAndUnicodeMatchWriterWithoutChangingCursorOffsets() {
        val row = "ğ".repeat(23) + "🙂"
        val source = row + "\n" + row + row + row + "x"
        val lines = MarkupLines(source)
        assertEquals(listOf(row, row, row, row, "x").joinToString("\n"), lines.display)
        for (i in 0..source.length)
            assertEquals(i, lines.transformedToOriginal(lines.originalToTransformed(i)))
        for (i in lines.display.indices)
            assertTrue(lines.transformedToOriginal(i) in 0..source.length)
    }

    @Test fun packedTextAndCloudRecordsFitTheVulkanSlot() {
        for (count in listOf(1, 2, 32, 256, 512, 4096)) {
            val bytes = markupMaskBudget(count)
            assertTrue(bytes in 1..384 * 1024)
            assertTrue(16 + count * (48 + bytes) <= 2 * 1024 * 1024)
        }
    }
}
