package com.opencadcloud.bench

import androidx.compose.ui.geometry.Offset
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Test

class PinLayoutTest {
    private val record = LocalRecord("local", "Issue", emptyMap(), "me", "r", "1", "synced")

    private fun pin(i: Int, point: MeasurePoint) =
        DrawingPin(i.toString(), point, i % 2 == 0, record, point)

    // Original exhaustive placement is the reference, including strict distance and overflow.
    private fun reference(
        pins: List<DrawingPin>, active: String?, t: DrawingTransform, density: Float,
    ): List<PlacedDrawingPin> {
        val result = ArrayList<PlacedDrawingPin>()
        val unit = density * drawingPinScale(t.zoom)
        val spacing = 26f * unit
        for (pin in pins) {
            if (pin.key == active) continue
            val p = t.screen(pin.point)
            val x = p.x.toFloat()
            val y = p.y.toFloat() - 18f * unit
            if (x !in -spacing..t.width + spacing || y !in -spacing..t.height + spacing) continue
            var center = Offset(x, y)
            var step = 0
            while (result.any { (it.center - center).getDistanceSquared() < spacing * spacing }) {
                step++
                if (step > t.width / spacing * 2) break
                val delta = ((step + 1) / 2) * spacing * (if (step % 2 == 1) 1 else -1)
                if (x + delta in 0f..t.width.toFloat()) center = Offset(x + delta, y)
            }
            result.add(PlacedDrawingPin(pin, center, Offset(x, p.y.toFloat())))
        }
        return result
    }

    @Test
    fun scaleIsBoundedAndLeaderStaysAnchored() {
        val origin = MeasurePoint(0.0, 0.0)
        for ((zoom, scale) in listOf(.01f to .3f, .625f to .5f, 2.5f to 1f, 100f to 1f)) {
            val camera = DrawingTransform(600, 800, zoom)
            val pins = layoutDrawingPins(listOf(pin(0, origin), pin(1, origin)), null, camera, 2f)
            assertEquals(scale, drawingPinScale(zoom), .0001f)
            assertEquals(Offset(300f, 400f), pins.first().tip)
            assertEquals(400f - 36f * scale, pins.first().center.y, .001f)
            assertEquals(52f * scale, pins.last().center.x - 300f, .001f)
        }
    }

    @Test
    fun preserveOrderLeaderAndDisplacementAcrossCameraAndDensityChanges() {
        val random = Random(418)
        val frame = DrawingTransform(1080, 1920, .85f)
        val pins = List(450) { i ->
            pin(i, frame.model(random.nextFloat() * 1400 - 160, random.nextFloat() * 2200 - 140))
        }
        for (camera in listOf(frame, frame.copy(panX = .42f), DrawingTransform(1920, 1080, 1.6f, -.2f, .3f))) {
            for (density in listOf(.75f, 1.125f, 2.625f, 3.5f)) {
                assertEquals(
                    reference(pins, "33", camera, density),
                    layoutDrawingPins(pins, "33", camera, density),
                )
            }
        }
    }

    @Test
    fun crowdedRowsAndMarginsKeepExactFallbackAtGridThreshold() {
        val frame = DrawingTransform(520, 260, 2.5f)
        val pins = List(100) { i ->
            val x = when (i % 8) {
                0 -> -26f
                1 -> 546f
                2 -> 234f
                3 -> 286f
                else -> 260f
            }
            val y = when (i % 13) {
                0 -> -8f
                1 -> 304f
                else -> 148f
            }
            pin(i, frame.model(x, y))
        }
        for (count in listOf(0, 1, 16, 17, 18, 100)) {
            val visible = pins.take(count)
            assertEquals(
                reference(visible, null, frame, 1f),
                layoutDrawingPins(visible, null, frame, 1f),
            )
        }
    }
}
