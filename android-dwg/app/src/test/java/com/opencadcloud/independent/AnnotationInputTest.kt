package com.opencadcloud.independent

import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertThrows
import org.junit.Test

class AnnotationInputTest {
    @Test fun snapshotMustMatchDigestAndExactLength() {
        val bytes = ByteArray(65537) { it.toByte() }
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val size = bytes.size.toLong()
        AnnotationInput.verify(bytes.inputStream(), size, digest, null)
        for (length in listOf(size - 1, size + 1)) {
            assertThrows(IOException::class.java) {
                AnnotationInput.verify(bytes.inputStream(), length, digest, null)
            }
        }
        bytes[0] = 42
        assertThrows(IOException::class.java) {
            AnnotationInput.verify(bytes.inputStream(), size, digest, null)
        }
        assertThrows(CancellationException::class.java) {
            AnnotationInput.verify(bytes.inputStream(), size, digest, AtomicBoolean(true))
        }
    }
}
