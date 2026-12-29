package com.opencadcloud.bench

import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class OverlayDraftTest {
    private val points = listOf(MeasurePoint(-.2, .3), MeasurePoint(.6, -.4))

    @Test
    fun unchangedSnapshotsSkipEncodingAndClearingStillPersists() {
        val writer = OverlayDraftWriter<DraftCommand?>()
        val published = mutableListOf<DraftCommand?>()
        fun publish(value: DraftCommand?) = writer.writeIfChanged(value) { published.add(it) }
        val initial = DraftCommand(DraftTool.LINE, points)
        val edited = initial.copy(color = 3)
        publish(null)
        publish(null)
        publish(initial)
        repeat(100) { publish(initial.copy(points = points.toList())) }
        publish(edited)
        publish(initial)
        publish(null)
        assertEquals(listOf(null, initial, edited, initial, null), published)
    }

    @Test
    fun retryFailedPublicationAndKeepElevationChanges() {
        val writer = OverlayDraftWriter<List<MeasurePoint>>()
        val failed = runCatching { writer.writeIfChanged(points) { error("failed") } }
        assertTrue(failed.isFailure)
        val withElevation = points.map { it.copy(z = 0.0) }
        val published = mutableListOf<List<MeasurePoint>>()
        for (value in listOf(points, withElevation, withElevation, points)) {
            writer.writeIfChanged(value) { published.add(it) }
        }
        assertEquals(listOf(points, withElevation, points), published)
    }

    @Test
    fun cameraChangesOnlyTheHeightOfNewDimensions() {
        val pixels = 48f
        val views = listOf(
            DrawingTransform(1080, 1920, 1.3f),
            DrawingTransform(1920, 1080, 700f, -154.75f, 321f),
        )
        for (tool in listOf(DraftTool.LINEAR, DraftTool.ALIGNED)) {
            val draft = DraftCommand(tool, points)
            val existing = draft.copy(textHeight = .0123, handle = 4)
            for (view in views) {
                val expected = abs(view.model(0f, 0f).x - view.model(pixels, 0f).x)
                val preview = draft.forCamera(view, pixels)
                assertEquals(draft.copy(textHeight = expected), preview)
                assertTrue(preview.valid())
                assertSame(existing, existing.forCamera(view, pixels))
            }
        }
        val text = DraftCommand(DraftTool.MTEXT, points, text = "example")
        assertSame(text, text.forCamera(views.last(), pixels))
    }
}
