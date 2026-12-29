package com.opencadcloud.bench

import org.junit.Assert.assertEquals
import org.junit.Test

class MarkupNoteTextTest {
    private val prefix = "{\\fArial|b0|i0;\\W1;\\Q0;"
    private fun note(body: String) = prefix + "\\pxqc;" + body + "}"

    @Test
    fun legacyBoxAndUnicodeEscapesRenderTheSameTurkishText() {
        val text = "İı Şş Ğğ Çç Öö Üü"
        val oldBytes = note(text).toByteArray()
        val escaped = note(text.map { if (it.code < 128) "$it" else "\\U+%04X".format(it.code) }.joinToString(""))
        for (bytes in listOf(oldBytes, escaped.toByteArray())) {
            val raw = DwgEncoding.decode(bytes, "ANSI_1252", false)
            assertEquals(true, DwgEncoding.usesBoxTypeface(raw))
            assertEquals(text, MtextRuns.parse(raw).joinToString("") { it.text })
        }
    }

    @Test
    fun otherTextKeepsTheDrawingCodePageAndStyle() {
        val ambiguous = byteArrayOf(0xc4.toByte(), 0xb1.toByte())
        assertEquals("Ä±", DwgEncoding.decode(ambiguous, "ANSI_1252", false))
        assertEquals("ı", DwgEncoding.decode(ambiguous, "ANSI_1252", true))
        assertEquals(false, DwgEncoding.usesBoxTypeface("STANDARD"))
        val legacy = note("İç ölçü")
        assertEquals(legacy, DwgEncoding.decode(legacy.toByteArray(charset("windows-1254")), "ANSI_1254", false))
    }

    @Test
    fun displayWrapIsVisibleInTheDrawingButDoesNotModifyEditedText() {
        val first = "A".repeat(24)
        val saved = note(first + "\\P{}B\\P\\PC")
        assertEquals(first + "\nB\n\nC", DwgText.plain(saved))
        assertEquals(first + "\nB\n\nC", MtextRuns.parse(saved).joinToString("") { it.text })
        assertEquals(first + "B\n\nC", markupPlainText(saved))
    }

    @Test
    fun explicitAndLegacyBreaksAtColumn24AreRetained() {
        val row = "ğ".repeat(23) + "🙂"
        val body = row + "\\P" + row + "\\P{}!" + "\\P"
        assertEquals(row + "\n" + row + "!\n", markupPlainText(note(body)))
        assertEquals(row + "\nB", markupPlainText(prefix + row + "\\PB}"))
    }

    @Test
    fun nativeUtf8AndManagedUnicodeEscapesGiveTheSameSourceText() {
        val first = "X".repeat(22)
        val native = note(first + "İ🙂\\P{}ş")
        val managed = note(first + "\\U+0130\\U+D83D\\U+DE42\\P{}\\U+015F")
        assertEquals(first + "İ🙂ş", markupPlainText(native))
        assertEquals(markupPlainText(native), markupPlainText(managed))
    }

    @Test
    fun literalCodesBracesAndOtherTextArePreserved() {
        assertEquals("\\P{}\\U+0041", markupPlainText(note("\\\\P\\{\\}\\\\U+0041")))
        assertEquals("\n{}", markupPlainText(note("\\P\\{\\}")))
        assertEquals("\\U+ZZZZ", markupPlainText(note("\\U+ZZZZ")))
        assertEquals("outside\\P{}}", markupPlainText("outside\\P{}}"))
    }
}
