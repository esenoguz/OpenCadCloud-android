package com.opencadcloud.bench

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

class PlanBoxBatchTest {
    private val a = MeasurePoint(1.0, 2.0)
    private val b = MeasurePoint(5.0, 10.0)
    private fun pair(text: String = "A") =
        MarkupDraft(a, b, text, 230, true).drawingWrites(10.0, 20.0, 2.0)

    private fun edit(
        rect: DoubleArray = doubleArrayOf(12.0, 24.0, 8.0, 16.0),
        color: Int = 230, note: String = "A", handle: Long = 0x0102030405060708L,
    ) = encodePlanBoxChange(handle, false, rect, color, note)

    @Test fun indexedLegacyMtextKeepsFramedAndStandaloneFlags() {
        val writes = pair("Ölçü\nİç")
        val framed = requireNotNull(planBoxBatch(writes))
        val text = writes.first()
        val standalone = requireNotNull(planStandaloneText(text.note, text.color))
        assertArrayEquals(byteArrayOf(1, 0), framed.copyOf(2))
        assertArrayEquals(byteArrayOf(1, 0x80.toByte()), standalone.copyOf(2))
        assertArrayEquals(framed.copyOfRange(2, framed.size), standalone.copyOfRange(2, standalone.size))
        for (payload in listOf(framed, standalone)) {
            val command = ExternalMarkup(ExternalMarkup.Kind.BOX_ADD, payload)
            assertTrue(validBlockCommand(command, null))
            assertFalse(validBlockCommand(command, DoubleArray(4)))
        }
    }

    @Test fun indexedLegacyMtextChangesKeepHandleAndOperation() {
        val handle = 0x100000042L
        val update = requireNotNull(edit(handle = handle, note = "Düzenle"))
        val remove = requireNotNull(encodePlanBoxChange(handle, true, doubleArrayOf(), 0, ""))
        for ((operation, payload) in listOf(1 to update, 2 to remove)) {
            val command = ExternalMarkup(ExternalMarkup.Kind.BOX_CHANGE, payload)
            assertTrue(validBlockCommand(command, null))
            val packet = ByteBuffer.wrap(command.payload).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals(handle, packet.long)
            assertEquals(operation, packet.get().toInt())
            assertEquals(operation == 1, packet.hasRemaining())
        }
    }

    @Test fun savedEditUsesTheAppendRecordWithoutItsCount() {
        val note = "  A\tB\n Ölçü  "
        val batch = requireNotNull(planBoxBatch(pair(note)))
        val prefix = byteArrayOf(8, 7, 6, 5, 4, 3, 2, 1, 1)
        assertArrayEquals(prefix + batch.copyOfRange(2, batch.size), edit(note = note))
        assertNull(edit(handle = 0))
        assertNull(edit(handle = -1))
        assertNull(edit(color = 255))
    }

    @Test fun deleteContainsOnlyThePositiveHandleAndOpcode() {
        fun delete(handle: Long) = encodePlanBoxChange(handle, true, doubleArrayOf(), 0, "")
        assertArrayEquals(byteArrayOf(8, 7, 6, 5, 4, 3, 2, 1, 2), delete(0x0102030405060708L))
        assertNull(delete(0))
        assertNull(delete(-1))
    }

    @Test fun externalBoxesKeepPayloadOnlyOnSupportedUntrustedDrawings() {
        val add = requireNotNull(planBoxBatch(pair("Ölçü") + pair("A")))
        val update = requireNotNull(edit(note = "İkinci"))
        val remove = requireNotNull(encodePlanBoxChange(77, true, doubleArrayOf(), 0, ""))
        for (version in listOf("AC1024", "AC1027", "AC1032")) {
            val create = requireNotNull(externalMarkup(version, 4_194_304, null, null, add, null))
            assertEquals(ExternalMarkup.Kind.BOX_ADD, create.kind)
            assertSame(add, create.payload)
            for (payload in listOf(update, remove)) {
                val command = requireNotNull(externalMarkup(version, 4_194_304, null, null, null, payload))
                assertEquals(ExternalMarkup.Kind.BOX_CHANGE, command.kind)
                assertSame(payload, command.payload)
            }
            assertNull(externalMarkup(version, 8192, "verified", null, add, null))
        }
        for (version in listOf("AC1015", "AC1018", "AC1021")) {
            val limit = 4194304L
            assertSame(add, externalMarkup(version, limit, null, null, add, null)?.payload)
            for (payload in listOf(update, remove)) {
                assertSame(payload, externalMarkup(version, limit, null, null, null, payload)?.payload)
                assertNull(externalMarkup(version, limit + 1, null, null, null, payload))
            }
            assertNull(externalMarkup(version, 8192, "verified", null, add, null))
        }
        assertNull(externalMarkup("AC1032", 4_194_305, null, null, null, remove))
        assertNull(externalMarkup("AC1032", 8192, null, null, add, update))
        assertNull(externalMarkup("AC1032", 8192, null, null, ByteArray(MarkupBatchPacket.MAX_BYTES + 1), null))
    }

    @Test fun savedRectNeedsPositiveDimensionsAndRepresentableCorners() {
        assertNotNull(edit(doubleArrayOf(-1e8, -1e8, 2e8, 2e8)))
        for (rect in listOf(
            doubleArrayOf(12.0, 24.0, 8.0), doubleArrayOf(12.0, 24.0, -8.0, 16.0),
            doubleArrayOf(12.0, 24.0, 8.0, 0.0), doubleArrayOf(1e8, 0.0, 1.0, 1.0),
            doubleArrayOf(-1e8 - 1, 0.0, 2.0, 1.0), doubleArrayOf(0.0, -1e8 - 1, 1.0, 2.0),
            doubleArrayOf(0.0, 1e8, 1.0, 1.0), doubleArrayOf(0.0, 0.0, Double.NaN, 1.0),
            doubleArrayOf(0.0, 0.0, 1.0, Double.POSITIVE_INFINITY),
            doubleArrayOf(1.0, 1.0, Double.MIN_VALUE, 1.0)
        )) assertNull(edit(rect))
        val draft = MarkupDraft(a, b, "A", 230, true)
        assertNotNull(planBoxBatch(draft.drawingWrites(1e8 - 5, -1e8 - 2, 1.0)))
        assertNull(planBoxBatch(draft.drawingWrites(1e8 - 4, 0.0, 1.0)))
        assertNull(planBoxBatch(draft.drawingWrites(0.0, -1e8 - 3, 1.0)))
    }

    @Test fun exactUtf8LengthWhitespaceAndCornerOrderSurvive() {
        val note = "  ÖLÇÜ\tİçin\n{ara}\\P\n  "
        val second = MarkupDraft(b, a, "B", 7, true).drawingWrites(10.0, 20.0, 2.0)
        val packet = requireNotNull(planBoxBatch(pair(note) + second))
        val bytes = note.toByteArray(Charsets.UTF_8)
        val expected = ByteBuffer.allocate(2 + 35 + bytes.size + 35 + 1).order(ByteOrder.LITTLE_ENDIAN)
            .putShort(2)
            .putDouble(12.0).putDouble(24.0).putDouble(20.0).putDouble(40.0)
            .put(230.toByte()).putShort(bytes.size.toShort()).put(bytes)
            .putDouble(20.0).putDouble(40.0).putDouble(12.0).putDouble(24.0)
            .put(7).putShort(1).put('B'.code.toByte())
        assertArrayEquals(expected.array(), packet)
    }

    @Test fun coordinatesCanBeRoundedByModelTranslation() {
        val draft = MarkupDraft(MeasurePoint(-0.23, 1.12), MeasurePoint(1.19, 3.37), "B", 1, true)
        assertNotNull(planBoxBatch(draft.drawingWrites(4_200_000.0, -720_000.0, 0.3)))
    }

    @Test fun invalidPairRejectsTheWholeBatch() {
        val (text, frame) = pair()
        assertNull(planBoxBatch(emptyList()))
        assertNull(planBoxBatch(listOf(text)))
        assertNull(planBoxBatch(listOf(frame, text)))
        assertNull(planBoxBatch(pair() + frame))
        for (bad in listOf(
            text.copy(color = 2), text.copy(erasePenHandle = 1),
            text.copy(rect = doubleArrayOf(1.0, 2.0, 3.0, 4.0)),
            text.copy(note = text.note.replaceFirst("6 0 ", "0 0 ")),
            text.copy(note = text.note.replaceFirst("6 0 ", "6 1 ")),
            text.copy(note = text.note.replaceFirst("4.0 2 ", "1.0 2 ")),
            text.copy(note = text.note.replaceFirst("12.0", "NaN")),
            text.copy(note = text.note.replaceFirst("\n", " "))
        )) assertNull(planBoxBatch(pair() + listOf(bad, frame)))
        for (bad in listOf(
            frame.copy(color = 3), frame.copy(erasePenHandle = 99),
            frame.copy(note = frame.note.replaceFirst("1 1 ", "1 0 ")),
            frame.copy(note = frame.note.replaceFirst(" 4 ", " 3 ")),
            frame.copy(note = frame.note.replaceFirst("20.0 24.0", "20.0 40.0")),
            frame.copy(note = frame.note.replace("TEXT_FRAME", "PEN 30")),
            frame.copy(note = frame.note + "\n")
        )) assertNull(planBoxBatch(pair() + listOf(text, bad)))
        assertNull(planBoxBatch(pair().map { it.copy(color = 255) }))
        assertNull(planBoxBatch(pair().map { it.copy(note = it.note.replace("12.0", "20.0")) }))
        assertNull(planBoxBatch(pair().map { it.copy(note = it.note.replace("12.0", "Infinity")) }))
    }

    @Test fun limitsApplyToPairsAndEncodedBytes() {
        val (text, frame) = pair()
        val header = text.note.substringBefore('\n') + "\n"
        val max = "Ş".repeat(1024)
        assertNotNull(planBoxBatch(pair(max)))
        assertNotNull(edit(note = max))
        for (bad in listOf("", " \n ", "A\u0000B", "A\rB", "A\u001fB", "A\u007fB", "A\u0085B",
            "A\uD83D\uDE00", "\uD800", "\uDC00", max + "x")) {
            assertNull(planBoxBatch(listOf(text.copy(note = header + bad), frame)))
            assertNull(edit(note = bad))
        }
        val full = List(256) { pair() }.flatten()
        val bytes = requireNotNull(planBoxBatch(full))
        assertEquals(0, bytes[0].toInt())
        assertEquals(1, bytes[1].toInt())
        assertNull(planBoxBatch(full + pair()))
    }
}
