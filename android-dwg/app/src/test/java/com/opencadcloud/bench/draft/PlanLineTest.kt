package com.opencadcloud.bench

import org.junit.Assert.*
import org.junit.Test

class PlanLineTest {
    @Test fun draftUsesActualDrawingCoordinates() {
        val command = DraftCommand(DraftTool.LINE, listOf(MeasurePoint(-.75, .175), MeasurePoint(-.125, -.125)))
        val payload = command.payload(400.0, 250.0, 400.0)
        assertArrayEquals(doubleArrayOf(100.0,320.0,350.0,200.0), parsePlanLine(payload), 0.0)
    }

    @Test fun savedLineUsesUpdatedPointsAndDeleteSendsOriginalCoordinates() {
        val saved = DraftCommand(DraftTool.LINE, listOf(MeasurePoint(1.0, 2.0), MeasurePoint(5.0, 7.0)),
            color = 30, handle = 0x100000042L)
        val moved = saved.copy(points = listOf(MeasurePoint(3.0, 4.0), MeasurePoint(-1.0, -2.0)), color = 3)
        fun parse(command: DraftCommand) =
            parsePlanLine(command.payload(100.0, 150.0, 2.0), command.handle, command.delete)
        assertArrayEquals(doubleArrayOf(106.0, 158.0, 98.0, 146.0), parse(moved), 0.0)
        assertArrayEquals(doubleArrayOf(102.0, 154.0, 110.0, 164.0), parse(saved.copy(delete = true)), 0.0)
        val payload = saved.payload(0.0, 0.0, 1.0)
        assertNull(parsePlanLine(payload, 0, true))
        assertNull(parsePlanLine(payload, -1, false))
        assertNull(parsePlanLine(payload, -1, true))
    }

    @Test fun isolatedWriterRequiresAnExplicitOperationAndMatchingTarget() {
        val payload = "0 0 1 2 2.25 5 -2.5 6\n"
        val points = doubleArrayOf(2.25, 5.0, -2.5, 6.0)
        val handle = 0x100000042L
        for (operation in 3..5) {
            val xy = externalLinePoints(payload, 1, operation, if (operation == 3) 0L else handle)
            assertTrue(validBlockCommand(null, xy))
        }
        assertFalse(validBlockCommand(null, null))
        assertFalse(validBlockCommand(null, doubleArrayOf(1.0, 2.0)))
        for (kind in ExternalMarkup.Kind.values()) {
            val command = ExternalMarkup(kind, byteArrayOf(1))
            assertFalse(validBlockCommand(command, points))
            assertFalse(validBlockCommand(ExternalMarkup(kind, byteArrayOf()), null))
        }
        assertArrayEquals(points, externalLinePoints(payload, 1, 3, 0L), 0.0)
        assertArrayEquals(points, externalLinePoints(payload, 30, 4, handle), 0.0)
        assertArrayEquals(points, externalLinePoints(payload, 7, 5, handle), 0.0)
        assertArrayEquals(points, externalLinePoints(payload, BY_LAYER, 4, handle), 0.0)
        assertNull(externalLinePoints(payload, BY_LAYER, 3, 0L))
        for (operation in listOf(0, 1, 2, 3, 6, 7, 8))
            assertNull(externalLinePoints(payload, 7, operation, handle))
        for (operation in 4..5) {
            assertNull(externalLinePoints(payload, 7, operation, 0L))
            assertNull(externalLinePoints(payload, 7, operation, -1L))
            assertNull(externalLinePoints(payload, 99, operation, handle))
            assertNull(externalLinePoints("1 0 1 2 1 2 3 4\nERASE_PEN", 7, operation, handle))
            assertNull(externalLinePoints("", 7, operation, handle))
        }
    }

    @Test fun indexedCommandsAcceptEachSupportedTool() {
        for (kind in ExternalMarkup.Kind.values()) {
            assertTrue(kind.name, validBlockCommand(ExternalMarkup(kind, byteArrayOf(1)), null))
        }
    }

    @Test fun rejectOtherCommandsAndUnexpectedData() {
        for (value in listOf("", "1 0 1 2 0 0 1 1\n", "0 1 1 2 0 0 1 1\n",
            "3 0 1 3 0 0 8 0 4 2\n", "0 0 1 2 0 0 NaN 2\n", "0 0 1 2 0 0 1 1\ntext",
            "0 0 1 2 0 0 1\n", "0 0 1 2 0 0 1 1\n\n", "0 0 0 2 0 0 1 1\n",
            "0 0 1 2 0 0 1e9 1\n", "0 0 1 2 0 0 0 0\n", "0 0 1 2 0 0 1e-9 0\n")) {
            assertNull(parsePlanLine(value))
            assertNull(parsePlanLine(value, 66, false))
            assertNull(parsePlanLine(value, 66, true))
        }
    }
}
