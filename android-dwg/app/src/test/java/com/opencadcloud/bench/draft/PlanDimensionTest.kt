package com.opencadcloud.bench

import org.junit.Assert.*
import org.junit.Test

class PlanDimensionTest {
    private val handle = 0x0102030405060708L
    private val linear = DraftCommand(DraftTool.LINEAR,
        listOf(MeasurePoint(0.0, 0.0), MeasurePoint(3.0, 4.0)), color = 230, textHeight = 5.0)

    private fun packet(command: DraftCommand) =
        encodePlanDimension(command.payload(10.0, 20.0, 2.0), command.color, command.handle, command.delete)

    @Test fun shorteningSavedLinearDimensionsKeepsAxisAndProducesAnEditPacket() {
        val zero = MeasurePoint(0.0, 0.0)
        for (vertical in listOf(false, true)) {
            fun point(u: Double, v: Double) = if (vertical) MeasurePoint(v, u) else MeasurePoint(u, v)
            val original = linear.copy(handle = handle, points = listOf(zero, point(100.0, 0.0)),
                dimensionPoint = point(47.0, 12.0))
            assertEquals(original.dimensionPoint, original.editedDimensionPoint(original.points))
            fun moved(end: MeasurePoint): DraftCommand {
                val next = listOf(zero, end)
                return original.copy(points = next, dimensionPoint = original.editedDimensionPoint(next))
            }
            val shortened = moved(point(40.0, 0.0))
            assertEquals(point(20.0, 12.0), shortened.dimensionPoint)
            assertEquals(1, requireNotNull(packet(shortened)).first().toInt())
            assertFalse(moved(point(0.0, 20.0)).valid())
            assertNotNull(packet(moved(point(40.0, 24.0))))
        }
    }

    @Test fun externalDimensionsKeepTheFullLinearAndAlignedOperationPackets() {
        for (tool in listOf(DraftTool.LINEAR, DraftTool.ALIGNED)) {
            val added = linear.copy(tool = tool)
            val edited = added.copy(handle = handle, color = 3)
            val removed = edited.copy(delete = true)
            for ((op, draft) in listOf(added, edited, removed).withIndex()) {
                val payload = requireNotNull(packet(draft))
                val indexed = ExternalMarkup(ExternalMarkup.Kind.DIMENSION, payload)
                assertTrue(validBlockCommand(indexed, null))
                assertEquals(if (op == 0) BlockKind.DIMENSION_ADD else BlockKind.DIMENSION_CHANGE, indexed.blockKind())
                for ((version, limit) in listOf("AC1015" to 4194304L, "AC1018" to 4194304L,
                    "AC1021" to 4194304L, "AC1024" to 4194304L, "AC1027" to 4194304L, "AC1032" to 4194304L)) {
                    val command = requireNotNull(
                        externalMarkup(version, limit, null, null, null, null, dimension = payload)
                    )
                    assertEquals(ExternalMarkup.Kind.DIMENSION, command.kind)
                    assertSame(payload, command.payload)
                    assertEquals(op, command.payload.first().toInt())
                }
            }
        }
        val payload = requireNotNull(packet(linear))
        assertNull(externalMarkup("AC1032", 8192, "verified", null, null, null, dimension = payload))
        assertNull(externalMarkup("AC1021", 4194305, null, null, null, null, dimension = payload))
        assertNull(externalMarkup("AC1032", 4_194_305, null, null, null, null, dimension = payload))
        assertNull(externalMarkup("AC1032", 8192, null, null, null, null, cloud = payload, dimension = payload))
    }

    @Test fun combinedExternalDraftCatalogKeepsDimensionIdentityAndWorldCoordinates() {
        val entries = readDraftCatalog(
            """[{"handle":"AB","layerHandle":"80","kind":4,"color":3,"height":10,"closed":0,"points":[[10,20],[16,28]]},
                {"handle":"4F","layerHandle":"80","kind":3,"color":230,"height":10,"closed":0,"points":[[10,20],[16,28]]},
                {"handle":"4D","layerHandle":"78","kind":0,"color":7,"height":0,"closed":0,"points":[[0,0],[200,0]]}]""",
            10.0, 20.0, 2.0,
        )
        assertEquals(listOf(0xABL, 0x4FL, 0x4DL), entries.map { it.handle })
        assertEquals(listOf(DraftTool.LINE), entries.filter { it.visibleOn(setOf("80")) }.map { it.command.tool })
        val aligned = linear.copy(tool = DraftTool.ALIGNED, handle = 0xABL, color = 3)
        val vertical = linear.copy(handle = 0x4FL)
        for ((index, expected) in listOf(aligned, vertical).withIndex()) {
            val original = entries[index].command
            assertArrayEquals(packet(expected), packet(original))
            assertArrayEquals(packet(expected.copy(delete = true)), packet(original.copy(delete = true)))
        }
    }

    @Test fun horizontalAndVerticalAddsKeepTheThirdPointAndCameraHeight() {
        val prefix = byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 230.toByte())
        val vertical = "3 0 10.0 3 10.0 20.0 16.0 28.0 46.0 24.0\n"
        assertArrayEquals(prefix + vertical.toByteArray(), packet(linear))
        val horizontal = linear.copy(points = listOf(MeasurePoint(0.0, 0.0), MeasurePoint(4.0, 3.0)))
        val expected = "3 0 10.0 3 10.0 20.0 18.0 26.0 14.0 56.0\n"
        assertArrayEquals(prefix + expected.toByteArray(), packet(horizontal))
    }

    @Test fun alignedEditsRetainTheDimensionHandleAndRawCoordinates() {
        val aligned = linear.copy(tool = DraftTool.ALIGNED, handle = handle, color = 3)
        val expected = "4 0 10.0 3 10.0 20.0 16.0 28.0 -11.0 42.0\n"
        assertArrayEquals(byteArrayOf(1, 8, 7, 6, 5, 4, 3, 2, 1, 3) + expected.toByteArray(), packet(aligned))
        assertNotNull(packet(aligned.copy(handle = 0)))
        assertNotNull(packet(linear.copy(handle = handle)))
    }

    @Test fun deleteValidatesTheOriginalCommandAndOnlySendsTheHeader() {
        for (tool in listOf(DraftTool.LINEAR, DraftTool.ALIGNED)) {
            val saved = linear.copy(tool = tool, handle = handle)
            val removed = saved.copy(delete = true)
            assertEquals(saved.payload(0.0, 0.0, 1.0), removed.payload(0.0, 0.0, 1.0))
            assertArrayEquals(byteArrayOf(2, 8, 7, 6, 5, 4, 3, 2, 1, 230.toByte()), packet(removed))
        }
        val payload = linear.payload(0.0, 0.0, 1.0)
        assertNull(encodePlanDimension(payload, 7, 0, true))
        assertNull(encodePlanDimension(payload, 7, -1, false))
        assertNull(encodePlanDimension(payload, 255, handle, false))
    }

    @Test fun rejectUnrelatedDraftsInvalidNumbersAndEmptyProjections() {
        for (bad in listOf(
            "", "0 0 1 2 0 0 8 0\n", "5 0 1 3 0 0 8 0 4 2\n", "3 1 1 3 0 0 8 0 4 2\n",
            "4 0 1 2 0 0 8 0 4 2\n", "3 0 1 3 0 0 8 0 4 2", "3 0 1 3 0 0 8 0 4 2\nA",
            "3 0 0 3 0 0 8 0 4 2\n", "4 0 NaN 3 0 0 8 0 4 2\n",
            "3 0 1 3 0 0 8 0 4 Infinity\n", "3 0 1 3 0 0 1e9 0 4 2\n",
            "3 0 1 3 0 0 8 0 9 0\n", "3 0 1 3 0 0 0 8 0 9\n", "4 0 1 3 8 0 8 0 4 2\n"
        )) {
            assertNull(encodePlanDimension(bad, 7, 0, false))
            assertNull(encodePlanDimension(bad, 7, handle, true))
        }
    }
}
