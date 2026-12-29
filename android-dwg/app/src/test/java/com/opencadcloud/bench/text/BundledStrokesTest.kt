package com.opencadcloud.bench

import java.io.File
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class BundledStrokesTest {
    private val binary = File(System.getProperty("strokeAssets"), "fonts/cad-strokes.bin")

    @Test fun allBundledContoursAndAdvancesRetainTheirFloatBits() {
        val json = File("src/main/assets/fonts/cad-strokes.json")
        val expected = CadTextGlyphs.parse(JSONObject(json.readText()))
        val actual = binary.inputStream().use(CadTextGlyphs::bundled)
        assertEquals(expected.keys, actual.keys)
        for ((name, family) in expected) {
            val compiled = actual.getValue(name)
            assertEquals(family.keys, compiled.keys)
            for ((key, glyph) in family) {
                val result = compiled.getValue(key)
                assertEquals(glyph.advance.toRawBits(), result.advance.toRawBits())
                assertTrue("$name $key", glyph.segments.contentEquals(result.segments))
            }
        }
    }

    @Test fun rejectTruncatedWrongVersionAndTrailingBytes() {
        val bytes = binary.readBytes()
        for (bad in listOf(bytes.copyOf(bytes.size - 1), bytes.copyOf(bytes.size + 1), bytes.apply { this[3]++ })) {
            assertTrue(runCatching { CadTextGlyphs.bundled(bad.inputStream()) }.isFailure)
        }
    }
}
