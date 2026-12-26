package com.opencadcloud.bench

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class OutlineBufferTest {
    @Test fun packedEdgesPreserveOriginalOrderAndSignedColorAcrossGrowth() {
        val buffer = OutlineBuffer()
        val expected = mutableListOf(-1f, 0f, 1f, 2f)
        repeat(517) { i ->
            buffer.edge(i.toFloat(), 2f, 3f, 4f, -123456, i % 2 == 0)
            expected.addAll(listOf(i.toFloat(), 2f, 3f, 4f, -123456f, if (i % 2 == 0) 1f else 0f))
        }
        assertArrayEquals(expected.toFloatArray(), buffer.finish(-1f, 0f, 1f, 2f), 0f)
    }

    @Test fun symbolsKeepSupplementaryCharactersIntact() {
        val seen = mutableListOf<String>()
        forEachSymbol("Ş𠀀ב中") { seen.add(it) }
        assertEquals(listOf("Ş", "𠀀", "ב", "中"), seen)
    }

    @Test fun plainAndEscapedLabelsKeepTheirMeaning() {
        assertEquals("Kat 42", DwgText.plain("Kat 42"))
        assertEquals("Ø±°Ş", DwgText.plain("%%C%%p%%d\\U+015E"))
        assertEquals("a b\nc", MtextRuns.decodeControls("a^Ab\r\nc"))
    }
}
