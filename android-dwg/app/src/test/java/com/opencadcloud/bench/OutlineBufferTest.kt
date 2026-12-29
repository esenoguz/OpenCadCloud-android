package com.opencadcloud.bench

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class OutlineBufferTest {
    @Test fun inlineFontsFollowNestedScopesAndRestoreTheDrawingStyle() {
        val runs = MtextRuns.parse("A{\\FROMANS.SHX;B{\\fArial|b1|i0;C}D}E")
        assertEquals(listOf(null, "romans", "arial", "romans", null), runs.map { it.style.font })
        assertEquals(listOf(false, false, true, false, false), runs.map { it.style.bold })
        assertEquals("gbenor", cadFontName("C:\\CAD\\Fonts/GBENOR.ShX "))
        assertEquals("romans.ttf", cadFontName("ROMANS.TTF"))
    }

    @Test fun inlineTrueColorUsesLowByteForRedAndRestoresIndexedColor() {
        val runs = MtextRuns.parse("\\C2;A{\\c255;B\\c16711680;C\\c0;D}E")
        assertEquals(listOf(2, -0xff0000 - 1, -0xff - 1, -1, 2), runs.map { it.style.color })
    }

    @Test fun packedEdgesPreserveOriginalOrderAndSignedColorAcrossGrowth() {
        val buffer = OutlineBuffer()
        val expected = mutableListOf(-1f, 0f, 1f, 2f)
        repeat(517) { i ->
            buffer.edge(i.toFloat(), 2f, 3f, 4f, -123456, i % 2 == 0)
            expected.addAll(listOf(i.toFloat(), 2f, 3f, 4f, -123456f, if (i % 2 == 0) 1f else 0f))
        }
        assertArrayEquals(expected.toFloatArray(), buffer.finish(-1f, 0f, 1f, 2f), 0f)
    }

    @Test fun translatedGlyphMatchesIndividualEdgesAcrossGrowth() {
        val batch = OutlineBuffer()
        val single = OutlineBuffer()
        val points = FloatArray(800) { (it - 320) / 72f }
        for (buffer in listOf(batch, single)) buffer.edge(0f, 1f, 2f, 3f, 7, false)
        batch.filledGlyph(floatArrayOf(), 0f, 0f, 0)
        batch.filledGlyph(points, 1.25f, -2.5f, -123456)
        for (i in points.indices step 4) {
            single.edge(1.25f + points[i], -2.5f + points[i + 1],
                1.25f + points[i + 2], -2.5f + points[i + 3], -123456, true)
        }
        assertArrayEquals(single.finish(-8f, -8f, 8f, 8f), batch.finish(-8f, -8f, 8f, 8f), 0f)
    }

    @Test fun symbolsKeepSupplementaryCharactersIntact() {
        val seen = mutableListOf<String>()
        forEachSymbol("Ş𠀀ב中") { seen.add(it) }
        assertEquals(listOf("Ş", "𠀀", "ב", "中"), seen)
    }

    @Test fun percentEscapesAreConsumedOnceInSourceOrder() {
        assertEquals("5% ±2°", DwgText.plain("5%%% %%P2%%d"))
        assertEquals("%dØ", DwgText.plain("%%%d%%C"))
        assertEquals("%%x", DwgText.plain("%%x"))
    }

    @Test fun plainAndEscapedLabelsKeepTheirMeaning() {
        assertEquals("Kat 42", DwgText.plain("Kat 42"))
        assertEquals("Ø±°Ş", DwgText.plain("%%C%%p%%d\\U+015E"))
        assertEquals("a b\nc", MtextRuns.decodeControls("a^Ab\r\nc"))
    }
}
