package com.opencadcloud.bench

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

class PlanCloudBatchTest {
    private val first = MarkupWrite(doubleArrayOf(12.0, -24.0, 8.0, 16.0), "  Ö\tA\n  ", 230)
    private val second = MarkupWrite(doubleArrayOf(-4.0, 9.0, 13.0, 5.0), "B", 7)
    private val handle = 0x0102030405060708L
    private val epoch = 0x0504030201L
    private val addPrefix = byteArrayOf(0, 1, 0, 1, 2, 3, 4, 5, 0, 0, 0)
    private val editPrefix = byteArrayOf(1, 8, 7, 6, 5, 4, 3, 2, 1)

    private fun write(
        single: MarkupWrite = first, batch: List<MarkupWrite> = emptyList(),
        target: Long = 0, delete: Boolean = false, time: Long = epoch,
    ) = encodePlanCloudBatch(time, target, delete, single, batch)

    @Test fun externalCloudsReuseTheWholeAddEditOrDeletePayload() {
        val add = requireNotNull(write())
        val batch = requireNotNull(write(batch = listOf(first, second)))
        val edit = requireNotNull(write(target = handle))
        val remove = requireNotNull(write(first.copy(note = ""), target = handle, delete = true))
        for ((payload, op) in listOf(add to 0, batch to 0, edit to 1, remove to 2)) {
            val indexed = ExternalMarkup(ExternalMarkup.Kind.CLOUD, payload)
            assertTrue(validBlockCommand(indexed, null))
            assertEquals(if (op == 0) BlockKind.CLOUD_ADD else BlockKind.CLOUD_CHANGE, indexed.blockKind())
            for ((version, limit) in listOf("AC1015" to 4194304L, "AC1018" to 4194304L,
                    "AC1021" to 4194304L, "AC1024" to 4194304L, "AC1027" to 4194304L, "AC1032" to 4194304L)) {
                val command = requireNotNull(externalMarkup(version, limit, null, null, null, null, payload))
                assertEquals(ExternalMarkup.Kind.CLOUD, command.kind)
                assertSame(payload, command.payload)
                assertEquals(op, command.payload[0].toInt())
            }
        }
        assertNull(externalMarkup("AC1032", 8192, "verified", null, null, null, add))
        assertNull(externalMarkup("AC1021", 4194305, null, null, null, null, edit))
        assertNull(externalMarkup("AC1032", 4_194_305, null, null, null, null, remove))
        assertNull(externalMarkup("AC1032", 8192, null, null, add, null, batch))
        val large = requireNotNull(write(batch = List(256) { first.copy(note = "A".repeat(2048)) }))
        assertFalse(validBlockCommand(ExternalMarkup(ExternalMarkup.Kind.CLOUD, large), null))
        assertNull(externalMarkup("AC1032", 8192, null, null, null, null, large))
    }

    @Test fun indexedChangesRejectUnknownOperations() {
        for (kind in listOf(ExternalMarkup.Kind.CLOUD, ExternalMarkup.Kind.DIMENSION, ExternalMarkup.Kind.TABLE)) {
            for (op in listOf(-1, 3, 127)) {
                assertFalse(validBlockCommand(ExternalMarkup(kind, byteArrayOf(op.toByte())), null))
            }
        }
    }

    @Test fun combinedCatalogKeepsTheCloudOutlineAsTheEditTarget() {
        val entries = readMarkupCatalog(
            """[{"handle":"4D","mtext":true,"note":"Kutu","rect":[0,0,3,4],"color":3},
                {"handle":"5F","mtext":false,"note":"Ölçü","rect":[12,-24,8,16],"color":230,"createdAt":1800000000}]""",
            0.0, 0.0, 1.0,
        )
        assertEquals("4D", entries.single { it.mtext }.handle)
        val cloud = entries.single { !it.mtext }
        assertEquals(1800000000L, cloud.createdAt)
        val item = MarkupWrite(cloud.rect.toDoubleArray(), "", cloud.color)
        val deleted = requireNotNull(write(item, target = cloud.handle.toLong(16), delete = true))
        assertArrayEquals(byteArrayOf(2, 0x5F, 0, 0, 0, 0, 0, 0, 0), deleted)
    }

    @Test fun singleAndBatchUseWidthsAndOneTimestampInSubmissionOrder() {
        val note = first.note.toByteArray(Charsets.UTF_8)
        val record = ByteBuffer.allocate(35 + note.size).order(ByteOrder.LITTLE_ENDIAN)
            .putDouble(12.0).putDouble(-24.0).putDouble(8.0).putDouble(16.0)
            .put(230.toByte()).putShort(note.size.toShort()).put(note).array()
        val other = ByteBuffer.allocate(36).order(ByteOrder.LITTLE_ENDIAN)
            .putDouble(-4.0).putDouble(9.0).putDouble(13.0).putDouble(5.0)
            .put(7).putShort(1).put('B'.code.toByte()).array()
        assertArrayEquals(addPrefix + record, write())
        assertArrayEquals(addPrefix + record, write(batch = listOf(first)))
        val two = addPrefix.copyOf().apply { this[1] = 2 }
        assertArrayEquals(two + record + other, write(batch = listOf(first, second)))
        assertArrayEquals(editPrefix + record, write(target = handle, time = 0))
    }

    @Test fun deleteUsesOnlyTheCloudHandleAndDoesNotResetItsTimestamp() {
        val delete = first.copy(note = "")
        assertArrayEquals(byteArrayOf(2, 8, 7, 6, 5, 4, 3, 2, 1),
            write(delete, target = handle, delete = true, time = 0))
        assertNull(write(delete, delete = true))
        assertNull(write(delete, target = -1, delete = true))
        assertNull(write(delete, listOf(first), handle, true))
        assertNull(write(target = handle, batch = listOf(first)))
        assertNull(write(target = -1))
    }

    @Test fun countsAndTimestampsStayInTheCatalogRange() {
        assertNotNull(write(time = 1))
        assertNotNull(write(time = 253402300799L))
        for (time in listOf(-1L, 0L, 253402300800L, Long.MAX_VALUE)) assertNull(write(time = time))
        val full = List(256) { first }
        val packet = requireNotNull(write(batch = full))
        assertArrayEquals(byteArrayOf(0, 0, 1), packet.copyOf(3))
        assertNull(write(batch = full + second))
    }

    @Test fun invalidGeometryAndForeignWritesRejectTheWholeBatch() {
        assertNotNull(write(first.copy(rect = doubleArrayOf(-1e8, -1e8, 10.0, 20.0))))
        assertNotNull(write(first.copy(rect = doubleArrayOf(1e8 - 1, 1e8 - 1, 1.0, 1.0))))
        val rectangles = listOf(
            doubleArrayOf(0.0, 0.0, 1.0), doubleArrayOf(0.0, 0.0, 1.0, -1.0),
            doubleArrayOf(0.0, 0.0, 0.0, 1.0), doubleArrayOf(0.0, 0.0, 1.0, Double.NaN),
            doubleArrayOf(0.0, 0.0, Double.POSITIVE_INFINITY, 1.0),
            doubleArrayOf(1e8, 0.0, 1.0, 1.0), doubleArrayOf(-1e8 - 1, 0.0, 2.0, 1.0),
            doubleArrayOf(0.0, 1e8, 1.0, 1.0), doubleArrayOf(0.0, -1e8 - 1, 1.0, 2.0),
            doubleArrayOf(1.0, 0.0, Double.MIN_VALUE, 1.0)
        )
        for (bad in rectangles.map { first.copy(rect = it) } +
            listOf(first.copy(color = 255), first.copy(erasePenHandle = 3))) {
            assertNull(write(batch = listOf(first, bad)))
            assertNull(write(bad, target = handle))
            assertNull(write(bad.copy(note = ""), target = handle, delete = true))
        }
    }

    @Test fun textLimitsUseUtf8BytesAndAllowTabsAndLineFeeds() {
        val max = "Ş".repeat(1024)
        assertNotNull(write(first.copy(note = max)))
        for (note in listOf("", " \n ", "A\u0000B", "A\rB", "A\u007fB", "A\u0085B",
            "A\uD83D\uDE00", "\uD800", "\uDC00", max + "x")) {
            val bad = first.copy(note = note)
            assertNull(write(batch = listOf(first, bad)))
            assertNull(write(bad, target = handle))
        }
    }
}
