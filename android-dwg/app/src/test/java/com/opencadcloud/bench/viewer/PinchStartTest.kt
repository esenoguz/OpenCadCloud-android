package com.opencadcloud.bench

import org.junit.Assert.*
import org.junit.Test

class PinchStartTest {
    private val start = PinchStart(6f)
    private val samples = mutableListOf<List<Float>>()
    private fun move(span: Float, center: Float = 100f) {
        start.update(span, center, 5f) { dx, dy, ratio, x, y ->
            samples.add(listOf(dx, dy, ratio.toFloat(), x, y))
        }
    }

    @Test fun thresholdAccumulatesAndPreservesAnchor() {
        move(200f)
        move(197f)
        move(205f, 103f)
        assertTrue(samples.isEmpty())
        move(206f, 104f)
        move(207f, 105f)
        assertEquals(listOf(4f, 0f, 206f / 200f, 100f, 5f), samples[0])
        assertEquals(listOf(1f, 0f, 207f / 206f, 104f, 5f), samples[1])
        assertEquals(2, samples.size)
    }

    @Test fun restartAndCrossingClearScale() {
        move(200f)
        move(190f)
        start.reset()
        move(700f)
        move(696f)
        move(1f)
        move(120f)
        move(Float.NaN)
        move(500f)
        assertEquals(1, samples.size)
        assertEquals(.95f, samples.single()[2], 1e-6f)
    }
}
