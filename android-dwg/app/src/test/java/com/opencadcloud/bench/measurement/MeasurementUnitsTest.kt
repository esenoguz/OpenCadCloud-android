package com.opencadcloud.bench

import java.util.Locale
import org.junit.Assert.*
import org.junit.Test

class MeasurementUnitsTest {
    @Test fun nearbyFingerSelectsClosestDistanceOrAreaHandleAtAnyZoom() {
        for (zoom in listOf(1f, 20f)) {
            val t = DrawingTransform(1000, 800, zoom, rotation = .4)
            val points = listOf(t.model(300f, 400f), t.model(400f, 400f), t.model(500f, 300f))
            val radius = Measurement.FINGER_RADIUS_DP * 2.5f
            assertEquals(0, Measurement.handle(points.take(2), t, 220f, 400f, radius))
            assertEquals(1, Measurement.handle(points, t, 360f, 400f, radius))
            assertEquals(2, Measurement.handle(points, t, 580f, 300f, radius))
            assertEquals(2, Measurement.handle(points, t, 610f, 300f, radius))
            assertEquals(-1, Measurement.handle(points, t, 625f, 300f, radius))
        }
    }

    @Test fun areaUsesSquaredConversionAndPerimeterUsesLinearConversion() {
        val triangle = listOf(MeasurePoint(0.0, 0.0), MeasurePoint(3.0, 0.0), MeasurePoint(3.0, 4.0))
        val meters = MeasurementUnits.resolve(4, 6, 1)
        val scale = 1000.0
        assertEquals(12.0, meters.length(Measurement.perimeter(triangle, scale)), 1e-12)
        assertEquals(6.0, meters.area(Measurement.area(triangle, scale)), 1e-12)
        val diagonal = listOf(triangle.first(), triangle.last())
        assertEquals(5.0, meters.length(Measurement.distance(diagonal, scale)), 1e-12)
    }

    @Test fun xyzRescalesOnlyXYAndAcceptsRealZeroElevations() {
        val points = listOf(MeasurePoint(0.0, 0.0, 0.0), MeasurePoint(0.3, 0.4, 12.0))
        assertEquals(5.0, Measurement.distance(points, 10.0), 1e-12)
        val spatial = requireNotNull(MeasurementUnits.spatialDistance(points, 10.0))
        assertEquals(13.0, spatial, 1e-12)
        assertEquals(0.13, MeasurementUnits.resolve(5, 6, 0).length(spatial), 1e-12)
    }

    @Test fun missingOrInvalidElevationNeverBecomesZero() {
        val origin = MeasurePoint(0.0, 0.0, 0.0)
        for (z in listOf(null, Double.NaN, Double.NEGATIVE_INFINITY)) {
            val point = MeasurePoint(1.0, 1.0, z)
            assertNull(MeasurementUnits.spatialDistance(listOf(origin, point), 10.0))
            assertNull(MeasurementUnits.spatialDistance(listOf(point, origin), 10.0))
        }
        assertNull(MeasurementUnits.spatialDistance(listOf(origin), 1.0))
    }

    @Test fun unknownUnitsStayRawUntilUnitlessSourceIsSetForThatDocument() {
        assertNull(MeasurementUnits.sourcePreference(null))
        assertNotEquals(MeasurementUnits.sourcePreference("file:///a/Plan.dwg"),
            MeasurementUnits.sourcePreference("file:///b/Plan.dwg"))
        assertEquals(MeasurementUnits.Display(0, 1.0), MeasurementUnits.resolve(0, 6, 0))
        assertEquals(MeasurementUnits.Display(99, 1.0), MeasurementUnits.resolve(99, 6, 4))
        assertEquals(MeasurementUnits.Display(6, 0.001), MeasurementUnits.resolve(0, 6, 4))
        assertEquals(MeasurementUnits.Display(2, 1.0), MeasurementUnits.resolve(2, 0, 4))
        assertEquals(12.0, MeasurementUnits.resolve(2, 1, 0).factor, 1e-12)
    }

    @Test fun distanceOmitsOnlyTheInchSuffixAndKeepsConversion() {
        val inches = MeasurementUnits.Formatter(MeasurementUnits.resolve(4, 1, 0), 2, Locale.UK)
        assertEquals("1.00", inches.distance(25.4))
        assertEquals("1.00 in", inches.length(25.4))
        val meters = MeasurementUnits.Formatter(MeasurementUnits.resolve(4, 6, 0), 2, Locale.UK)
        assertEquals("1.00 m", meters.distance(1000.0))
    }

    @Test fun overlayKeepsConversionWithoutUnitLabels() {
        val format = MeasurementUnits.Formatter(MeasurementUnits.resolve(4, 6, 0), 2,
            Locale.forLanguageTag("tr"), showUnits = false)
        assertEquals("1,25", format.distance(1250.0))
        assertEquals("1,50", format.area(1500000.0))
        assertEquals("4,00", format.length(4000.0))
        assertEquals("45,00", format.angle(45.0))
    }

    @Test fun labelsFollowAppLocalePrecisionAndUnits() {
        val meters = MeasurementUnits.resolve(4, 6, 0)
        val tr = MeasurementUnits.Formatter(meters, 3, Locale.forLanguageTag("tr"))
        assertEquals("1,250 m", tr.length(1250.0))
        assertEquals("1,500 m²", tr.area(1_500_000.0))
        assertEquals("45,000°", tr.angle(45.0))
        assertEquals("—", tr.length(null))
        val en = MeasurementUnits.Formatter(meters, 2, Locale.UK)
        assertEquals("1.25 m", en.length(1250.0))
        assertEquals("—", en.area(Double.NaN))
        val raw = MeasurementUnits.Formatter(MeasurementUnits.resolve(0, 4, 0), 0, Locale.UK)
        assertEquals("3", raw.area(3.0))
        assertEquals("4", raw.length(4.0))
        assertEquals("5", raw.distance(5.0))
    }
}
