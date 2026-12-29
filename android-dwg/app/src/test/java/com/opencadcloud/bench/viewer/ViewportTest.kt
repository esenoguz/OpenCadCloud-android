package com.opencadcloud.bench

import kotlin.math.pow
import org.junit.Assert.*
import org.junit.Test

class ViewportTest {
    @Test fun repeatRoundTripsWithoutChangingRendererCoordinates() {
        val camera = Viewport()
        camera.set(.68f, -.23f, .34f)
        repeat(32) {
            for (direction in listOf(1, -1)) {
                repeat(96) {
                    camera.scale(1.0, it / 96f, .1f)
                    camera.pan(direction * 7.25 / 550, -direction * 3.125 / 1200)
                }
            }
            for (direction in listOf(1, -1)) {
                var span = if (direction == 1) 490f else 930f
                for (i in 1..96) {
                    val step = if (direction == 1) i else 96 - i
                    val next = 490f + 440f * step / 96
                    camera.scale((next.toDouble() / span).pow(1.5), -.02f, .05f)
                    span = next
                }
            }
            assertEquals(.68f, camera.zoom, 0f)
            assertEquals(-.23f, camera.x, 0f)
            assertEquals(.34f, camera.y, 0f)
        }
    }

    @Test fun limitsAndInvalidInputsKeepAnchor() {
        val camera = Viewport()
        camera.set(10000f, .25f, -.125f)
        camera.scale(5.0, .5f, .25f)
        camera.scale(Double.NaN, 0f, 0f)
        camera.scale(Double.MIN_VALUE, 0f, 0f)
        camera.scale(.5, Float.NaN, 0f)
        assertEquals(20000f, camera.zoom, 0f)
        assertEquals(0f, camera.x, 0f)
        assertEquals(-.5f, camera.y, 0f)
    }
}
