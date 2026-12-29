package com.opencadcloud.bench

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

class SourcePathTest {
    @Test fun indexedLegacyPathsRetainOperationAndTarget() {
        for (closed in 0..1) {
            val note = "1 $closed 2.0 3 0 0 10 0 10 20\n"
            for (operation in 0..2) {
                val handle = if (operation == 0) 0L else 0x100000042L
                val data = requireNotNull(encodeSourcePath(note, 4, handle, operation == 2))
                val command = ExternalMarkup(ExternalMarkup.Kind.POLYLINE, data)
                assertTrue(validBlockCommand(command, null))
                val packet = ByteBuffer.wrap(command.payload).order(ByteOrder.LITTLE_ENDIAN)
                assertEquals(operation, packet.get().toInt())
                assertEquals(handle, packet.long)
                assertEquals(closed, packet.get(10).toInt())
            }
        }
    }

    @Test fun editsAndDeletesOnlyBoundPlainPaths() {
        val note = "1 1 2.0 3 0 0 10 0 10 20\n"
        val inherited = requireNotNull(encodeSourcePath(note, BY_LAYER, 74, false, allowInherited = true))
        assertEquals(0, inherited[9].toInt())
        assertNull(encodeSourcePath(note, BY_LAYER, 0, false, allowInherited = true))
        assertNull(encodeSourcePath(note, BY_LAYER, 74, false))
        val data = requireNotNull(encodeSourcePath(note, 4, 74, true))
        val packet = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(2, packet.get().toInt())
        assertEquals(74L, packet.long)
        assertEquals(4, packet.get().toInt())
        assertEquals(1, packet.get().toInt())
        assertArrayEquals(doubleArrayOf(0.0,0.0,10.0,0.0,10.0,20.0), DoubleArray(6) { packet.double }, 0.0)
        for (signature in listOf("AC1024", "AC1027", "AC1032")) {
            assertEquals(ExternalMarkup.Kind.POLYLINE,
                externalMarkup(signature, 4_194_304, null, null, null, null, path = data)?.kind)
            assertNull(externalMarkup(signature, 4_194_305, null, null, null, null, path = data))
        }
        assertNull(encodeSourcePath(note, 4, 0, true))
        val added = requireNotNull(encodeSourcePath(note, 4, 0, false))
        assertArrayEquals(ByteArray(9), added.copyOf(9))
        assertArrayEquals(data.drop(9).toByteArray(), added.drop(9).toByteArray())
        for (style in listOf("PEN 25", "ERASE_PEN", "TEXT_FRAME"))
            assertNull(encodeSourcePath(note + style, 4, 74, false))
    }
}
