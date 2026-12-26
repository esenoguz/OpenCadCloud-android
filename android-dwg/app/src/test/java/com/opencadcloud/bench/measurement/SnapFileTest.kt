package com.opencadcloud.bench

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SnapFileTest {
    @get:Rule val temp = TemporaryFolder()

    private val position = MeasurePoint(1.5, -3.0)
    private val nodes = SnapOptions(setOf(SnapMode.NODE))

    private fun read(bytes: ByteBuffer): SnapIndex {
        val file = temp.newFile()
        file.writeBytes(bytes.array().copyOf(bytes.position()))
        return SnapIndex.read(file)
    }

    @Test fun nodeSelectionPreservesHeightAcrossDiskFormats() {
        for (version in 0..3) {
            val bytes = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN)
            if (version > 0) bytes.put("XYZ$version".toByteArray(Charsets.US_ASCII))
            if (version >= 2) bytes.putInt(1).putInt(0)
            bytes.putFloat(1.5f).putFloat(-3f).putInt(7)
            if (version > 0) bytes.putDouble(37.125)
            val index = read(bytes)
            assertNull(index.nearest(position, 0.01))
            val hit = requireNotNull(index.nearest(position, 0.01, nodes))
            assertEquals(position, hit.point)
            assertEquals(7, hit.kind)
            assertEquals(if (version == 0) null else 37.125, hit.z)
        }
    }

    @Test fun truncatedCurveTableIsNeverTreatedAsLegacyPoints() {
        val bytes = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
        bytes.put("XYZ2".toByteArray(Charsets.US_ASCII)).putInt(0).putInt(1)
        assertThrows(IllegalArgumentException::class.java) { read(bytes) }
    }

    @Test fun xyz3RequiresMaterialForEveryCurve() {
        val bytes = ByteBuffer.allocate(100).order(ByteOrder.LITTLE_ENDIAN)
        bytes.put("XYZ3".toByteArray()).putInt(0).putInt(1).put(ByteArray(88))
        assertThrows(IllegalArgumentException::class.java) { read(bytes) }
    }
}
