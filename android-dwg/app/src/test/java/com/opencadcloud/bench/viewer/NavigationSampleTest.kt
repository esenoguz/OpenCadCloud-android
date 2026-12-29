package com.opencadcloud.bench

import org.junit.Assert.*
import org.junit.Test

class NavigationSampleTest {
    private val start = DrawingTransform(1080, 2400, 1f)

    @Test fun pinchKeepsAnchorAndExactModelCoordinates() {
        val camera = Viewport()
        camera.set(1f, 0f, 0f)
        camera.scale(1.5, .25f, -.25f)
        val exact = start.copy(zoom = camera.zoom, panX = camera.x, panY = camera.y)
        val sample = navigationSample(start, exact)
        assertTrue(sample.zoom > start.zoom && sample.zoom < exact.zoom)
        val anchor = start.model(675f, 1500f)
        assertEquals(675.0, sample.screen(anchor).x, .001)
        assertEquals(1500.0, sample.screen(anchor).y, .001)
        assertEquals(anchor.x, exact.model(675f, 1500f).x, .000001)
        assertEquals(anchor.y, exact.model(675f, 1500f).y, .000001)
    }

    @Test fun panLagIsBoundedAndTinyAdjustmentsAreExact() {
        val end = start.copy(panX = 2f)
        val point = MeasurePoint(0.0, 0.0)
        val lag = end.screen(point).x - navigationSample(start, end).screen(point).x
        assertTrue(lag in 0.01..8.001)
        val tiny = start.copy(panY = .001f)
        assertSame(tiny, navigationSample(start, tiny))
        assertSame(end, navigationSample(null, end))
        assertSame(end, navigationSample(start.copy(width = 800), end))
    }
}
