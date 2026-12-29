package com.opencadcloud.bench

import kotlin.math.PI
import org.junit.Assert.*
import org.junit.Test

class DrawingTransformTest {
    @Test fun twistRoundTripAndSnapRadius() {
        for (angle in listOf(0.0, PI / 2, 1.04, -0.8, 2.5, -2.7)) {
            val t = DrawingTransform(1400, 860, 1.3f, -.1f, .2f, angle)
            val p = MeasurePoint(.45, -.38)
            val pixel = t.screen(p)
            val hit = t.model(pixel.x.toFloat(), pixel.y.toFloat())
            assertEquals(p.x, hit.x, 1e-6)
            assertEquals(p.y, hit.y, 1e-6)
            val offset = t.modelDelta(18.0, -24.0)
            assertEquals(t.modelLength(30.0), kotlin.math.hypot(offset.x, offset.y), 1e-12)
            val moved = t.screen(MeasurePoint(p.x + offset.x, p.y + offset.y))
            assertEquals(pixel.x + 18, moved.x, 1e-8)
            assertEquals(pixel.y - 24, moved.y, 1e-8)
            assertFalse(t.outside(-.1, p.y, p.x, .2, pixel.x, pixel.x, pixel.y, pixel.y))
            assertTrue(t.outside(-.1, p.y, p.x, .2, -100.0, -90.0, -100.0, -90.0))
        }
    }

    @Test fun positiveTwistTurnsRightwardVectorUpOnScreen() {
        val t = DrawingTransform(800, 400, 1f, .25f, -.5f, PI / 2)
        val pixel = t.screen(MeasurePoint(1.0, 0.0))
        assertEquals(500.0, pixel.x, 1e-10)
        assertEquals(100.0, pixel.y, 1e-10)
    }
}
