package com.opencadcloud.bench

import androidx.compose.ui.geometry.Offset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DrawingPhotoMarkersTest {
    private val photo = DrawingPhoto("one", 120.0, 180.0, "/one.jpg")
    private val frame = "100:200:200"
    private val spots = drawingPhotoSpots(frame, listOf(photo))
    private val camera = DrawingTransform(800, 600, 2.5f)

    @Test
    fun groupOnlyIdenticalWorldPointsAndPreservePhotoOrder() {
        val second = photo.copy(id = "two", path = "/two.jpg")
        val nearby = photo.copy(id = "three", x = photo.x + 1e-8)
        val group = drawingPhotoSpots(frame, listOf(photo, nearby, second, photo.copy(x = Double.NaN)))
        assertEquals(2, group.size)
        assertEquals(MeasurePoint(.1, -.1), group.first().point)
        assertEquals(listOf(photo, second), group.first().photos)
        assertEquals(listOf(nearby), group.last().photos)
        assertTrue(drawingPhotoSpots("100:200:0", listOf(photo)).isEmpty())
    }

    @Test
    fun followCameraAndShareMarkerAndThumbnailHitsAtZoomThreshold() {
        val far = layoutDrawingPhotos(spots, camera.copy(zoom = 1f), 1f).single()
        val placed = layoutDrawingPhotos(spots, camera, 1f)
        val near = placed.single()
        assertEquals(Offset(430f, 330f), far.tip)
        assertEquals(Offset(475f, 375f), near.tip)
        assertTrue(near.radius > far.radius)
        assertNull(far.thumbnail)
        assertEquals(near.spot, hitDrawingPhoto(placed, near.center, 1f, emptySet()))
        val preview = requireNotNull(near.thumbnail)
        assertNull(hitDrawingPhoto(placed, preview.center, 1f, emptySet()))
        assertEquals(near.spot, hitDrawingPhoto(placed, preview.center, 1f, setOf(photo.path)))
        assertNull(hitDrawingPhoto(placed, near.tip - Offset(0f, 18f), 1f, setOf(photo.path)))
        assertTrue(layoutDrawingPhotos(spots, camera.copy(panX = 2f), 1f).isEmpty())
    }

    @Test
    fun switchThumbnailSideNearRightEdgeAndKeepMarkersTappableAboveImages() {
        val edge = layoutDrawingPhotos(spots, camera.copy(panX = .8f), 2f).single()
        val preview = requireNotNull(edge.thumbnail)
        assertTrue(preview.right < edge.center.x)
        val other = PhotoSpot(camera.model(516f, 375f), listOf(photo.copy(id = "two", path = "/two.jpg")))
        val placed = layoutDrawingPhotos(spots + other, camera, 1f)
        assertEquals(requireNotNull(placed.first().thumbnail).center, placed.last().center)
        assertEquals(other, hitDrawingPhoto(placed, placed.last().center, 1f, setOf(photo.path)))
    }

    @Test
    fun directionIsCounterclockwiseFromWorldXAndStableAcrossCameraChanges() {
        val point = spots.single().point
        for (t in listOf(camera, DrawingTransform(720, 1440, .7f, -.3f, .15f))) {
            val anchor = t.screen(point)
            val origin = Offset(anchor.x.toFloat(), anchor.y.toFloat())
            for ((dx, dy, angle) in listOf(
                Triple(.2, .0, 0.0), Triple(.0, .2, 90.0), Triple(-.2, .0, 180.0),
                Triple(.0, -.2, 270.0), Triple(.2, -.2, 315.0),
            )) {
                val target = t.screen(MeasurePoint(point.x + dx, point.y + dy))
                val screen = Offset(target.x.toFloat(), target.y.toFloat())
                val actual = requireNotNull(photoDirectionAngle(origin, screen, 8f))
                assertEquals(angle, actual, .001)
                val handle = origin + photoDirectionVector(actual, (screen - origin).getDistance())
                assertEquals(screen.x, handle.x, .001f)
                assertEquals(screen.y, handle.y, .001f)
            }
            assertNull(photoDirectionAngle(origin, origin + Offset(3f, 4f), 8f))
            assertNull(photoDirectionAngle(origin, Offset(Float.NaN, 0f), 8f))
        }
    }

    @Test
    fun keepViewConeClearWithoutMovingWorldAnchorOrReinterpretingLegacyPhotos() {
        fun marker(angle: Double?): PlacedPhoto {
            val photos = listOf(photo.copy(angle = angle), photo.copy(id = "two", angle = 270.0))
            return layoutDrawingPhotos(drawingPhotoSpots(frame, photos), camera, 1f).single()
        }
        val legacy = marker(null)
        assertTrue(legacy.center.y > legacy.tip.y)
        assertTrue(requireNotNull(legacy.thumbnail).left > legacy.tip.x)
        val east = marker(0.0)
        val south = marker(270.0)
        assertEquals(legacy.tip, east.tip)
        assertEquals(legacy.tip, south.tip)
        assertTrue(requireNotNull(east.thumbnail).right < east.tip.x)
        assertTrue(south.center.y < south.tip.y)
    }
}
