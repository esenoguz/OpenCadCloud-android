package com.opencadcloud.bench

import org.junit.Assert.*
import org.junit.Test
import java.io.*
import java.security.MessageDigest

class DrawingDeltaTest {
    @Test fun reorderedAndChangedBlocksWithShortTail() {
        val source = File.createTempFile("delta", ".dwg")
        try {
            val a = ByteArray(65536) { 42 }
            val b = ByteArray(65536) { 35 }
            val data = b + a + a + b + byteArrayOf(0, 12, 31)
            source.writeBytes(data)
            fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
            val hashes = listOf(a, b).map { java.math.BigInteger(1, hash(it)).toString(16).padStart(64,'0') }
            val plan = DrawingDelta.plan(source, hashes) {}!!
            val result = ByteArrayOutputStream()
            plan.write(source, result, {}, {})
            assertEquals(result.size().toLong(), plan.wireSize)
            val input = DataInputStream(result.toByteArray().inputStream())
            assertArrayEquals(hash(data), input.readNBytes(32))
            assertEquals(listOf(1,0,0,1,-1), List(5) { input.readInt() })
            assertArrayEquals(data.takeLast(3).toByteArray(), input.readBytes())
            assertNull(DrawingDelta.plan(source, listOf("unknown")) {})
        } finally { source.delete() }
    }
}
