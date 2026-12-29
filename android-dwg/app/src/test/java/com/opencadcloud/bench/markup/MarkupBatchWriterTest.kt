package com.opencadcloud.bench

import java.io.DataInputStream
import java.io.File
import java.util.concurrent.Executor
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MarkupBatchWriterTest {
    @get:Rule val root = TemporaryFolder()
    private val rect = doubleArrayOf(-0.000000001, 123456789.1234567, 7.45, 2.5)
    private val mark = MarkupWrite(rect, "Ölçü\nA{B} 🙌", 30)
    private val pen = MarkupWrite(rect, "1 0 0.5 2 1.0 1.0 3.0 2.0\nPEN 40", 7)
    private val mtext = MarkupWrite(rect, "6 0 0.5 2 1.0 1.0 3.0 2.0\nNot", 3)

    private fun checkPacket(signature: String, drawing: Boolean, items: List<MarkupWrite>) {
        val packet = requireNotNull(MarkupBatchPacket.encode(signature, drawing, items))
        DataInputStream(packet.inputStream()).use { stream ->
            assertEquals(1, stream.readInt())
            assertEquals(if (drawing) 3 else 0, stream.readInt())
            assertEquals(items.size, stream.readInt())
            for (item in items) {
                assertEquals(item.color, stream.readInt())
                assertArrayEquals(item.rect, DoubleArray(4) { stream.readDouble() }, 0.0)
                val payload = ByteArray(stream.readInt())
                stream.readFully(payload)
                assertEquals(item.note, String(payload, Charsets.UTF_8))
            }
            assertEquals(-1, stream.read())
        }
    }

    @Test fun allQualifiedContainersKeepUtf8CoordinatesOrderAndPenWeights() {
        for (version in listOf("AC1015", "AC1018", "AC1021")) {
            assertNull(MarkupBatchPacket.encode(version, true, listOf(pen, pen.copy(color = 3))))
        }
        for (version in listOf("AC1024", "AC1027", "AC1032")) {
            checkPacket(version, false, listOf(mark, mark.copy(note = "Second", color = 1)))
            checkPacket(version, true, listOf(pen, pen.copy(color = 3)))
            checkPacket(version, true, listOf(mtext, mtext.copy(color = 3)))
            assertNull(MarkupBatchPacket.encode(version, true, listOf(pen, mtext)))
        }
    }

    @Test fun unsupportedKindsAndOversizedTransactionsUseSerialPathWithoutTruncation() {
        assertNull(MarkupBatchPacket.encode("AC1032", false, listOf(mark)))
        assertNull(MarkupBatchPacket.encode("AC1032", false, List(257) { mark }))
        assertNull(MarkupBatchPacket.encode("AC1032", false, List(256) { mark.copy(note = "X".repeat(2048)) }))
        assertNull(MarkupBatchPacket.encode("AC1032", true, listOf(pen, mark)))
        assertNull(MarkupBatchPacket.encode("AC0000", false, listOf(mark, mark)))
    }

    @Test fun rejectsInvalidEntriesBeforeCallingTheWriter() {
        val invalid = listOf(mark.copy(color = -1), mark.copy(note = "x\u0000y"),
            mark.copy(note = "x".repeat(2049)), mark.copy(rect = doubleArrayOf(1.0, 2.0, Double.NaN, 3.0)))
        for (item in invalid) assertThrows(IllegalArgumentException::class.java) {
            MarkupBatchPacket.encode("AC1032", false, listOf(mark, item))
        }
    }

    @Test fun serialFallbackKeepsSourceAndPublishesOnlyTheLastVerifiedStep() {
        for (interrupt in listOf(true, false)) {
            val folder = root.newFolder()
            val source = File(folder, "input.dwg").apply { writeText("original") }
            val output = File(folder, "output.dwg")
            val callbacks = mutableListOf<String?>()
            var index = 0
            MarkupBatchWriter(Executor { it.run() }) { stage, _, finish ->
                index++
                val previous = File(stage, "input.dwg").readText()
                assertEquals(if (index == 1) "original" else "original1", previous)
                File(stage, "output.dwg").writeText(previous + index)
                finish(if (interrupt && index == 2) "failed" else null)
            }.run(folder, listOf(mark, mark)) { callbacks.add(it) }
            assertEquals("original", source.readText())
            assertEquals(2, index)
            assertEquals(1, callbacks.size)
            if (interrupt) {
                assertFalse(output.exists())
                assertEquals("failed", callbacks.single())
            } else {
                assertEquals("original12", output.readText())
                assertNull(callbacks.single())
            }
        }
    }
}
