package com.opencadcloud.bench

import java.nio.ByteBuffer
import kotlin.math.PI
import org.junit.Assert.*
import org.junit.Test

class DenseCurveTest {
    private val cursor = MeasurePoint(1.0, 0.0)

    @Test fun nearbyFullCurveSurvivesDecoysInEitherOrder() {
        for (reverse in listOf(false, true)) {
            val data = ByteBuffer.allocate(258 * 88)
            fun arc(radius: Double, start: Double, sweep: Double) {
                for (value in listOf(0.0, 0.0, 0.0, radius, 0.0, 0.0, 0.0, radius, 0.0, start, sweep))
                    data.putDouble(value)
            }
            if (reverse) arc(1.0, 0.0, 2 * PI)
            repeat(128) {
                // Identical support on the opposite side, followed by a slightly larger circle.
                arc(1.0, PI, -.25)
                arc(1.001 + it * .00001, 0.0, 2 * PI)
            }
            arc(1.0005, 0.0, PI / 2)
            if (!reverse) arc(1.0, 0.0, 2 * PI)
            data.flip()
            val selected = CurveSnaps(data).crossingCandidates(cursor, .01, null)
            assertEquals(64, selected.size)
            assertTrue(selected.any { it.ax == 1.0 && it.sweep == 2 * PI })
            assertTrue(selected.none { it.start == PI })
            assertTrue(selected.all { it.ax <= 1.00162 })
        }
    }
}
