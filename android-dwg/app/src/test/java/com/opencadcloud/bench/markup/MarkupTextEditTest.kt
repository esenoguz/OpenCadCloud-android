package com.opencadcloud.bench

import org.junit.Assert.*
import org.junit.Test

class MarkupTextEditTest {
    private val draft = MarkupDraft(MeasurePoint(.6, .4), MeasurePoint(-.6, -.4), "NOTE", 3)

    @Test fun movingRecoloredCloudKeepsSizeAndLabel() {
        val moved = draft.copy(color = 30).moveBy(.15, -.05)
        assertEquals(.75, moved.start.x, 1e-9)
        assertEquals(.35, moved.start.y, 1e-9)
        assertEquals(-.45, moved.end.x, 1e-9)
        assertEquals(-.45, moved.end.y, 1e-9)
        assertEquals(30, moved.color)
        assertEquals(draft.note, moved.note)
    }

    @Test fun allCornersKeepOppositePointFixed() {
        for (i in 0..3) {
            val r = draft.dragCorner(i, .1, .05, .02)
            assertEquals(if (i % 2 == 0) .6 else -.6,
                if (i % 2 == 0) r.end.x else r.start.x, 1e-9)
            assertEquals(if (i < 2) -.4 else .4,
                if (i < 2) r.start.y else r.end.y, 1e-9)
            assertEquals(draft.note, r.note)
            assertEquals(draft.color, r.color)
        }
    }

    @Test fun cannotInvertRectangle() {
        val r = draft.dragCorner(0, 5.0, -8.0, .05)
        assertEquals(.05, r.end.x - r.start.x, 1e-9)
        assertEquals(.05, r.end.y - r.start.y, 1e-9)
    }

    @Test fun hitTracksPanAndZoomAndRejectsEmptySpace() {
        val camera = DrawingTransform(1000, 1200, 1.2f, .2f, -.1f)
        assertTrue(draft.hitsLabel(camera, 600f, 660f, 8f) { 110f })
        assertFalse(draft.hitsLabel(camera, 600f, 460f, 8f) { 110f })
        assertFalse(draft.hitsLabel(camera, 100f, 660f, 8f) { 110f })
    }
}
