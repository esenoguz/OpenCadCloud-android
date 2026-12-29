package com.opencadcloud.bench

import kotlin.math.PI
import kotlin.math.hypot
import kotlin.math.sqrt
import org.junit.Assert.*
import org.junit.Test

class EllipsePairTest {
    private val wide = SnapEllipse(
        0.0, 0.0, 10.0, 2.0, 0.0, 4.0, 0.0, 1.0, -3.0, 0.0, 2 * PI,
    )
    private val tall = SnapEllipse(
        0.0, 0.0, 20.0, 0.0, 2.0, 6.0, 1.0, 0.0, -5.0, 0.0, 2 * PI,
    )

    private data class Hit(val x: Double, val y: Double, val z1: Double, val z2: Double)

    // Root order is arbitrary. Match each expected crossing exactly once and
    // check reversing the curves exchanges only the two elevation channels.
    private fun checkPair(a: SnapEllipse, b: SnapEllipse, expected: List<Hit>) {
        for (reverse in listOf(false, true)) {
            val first = if (reverse) b else a
            val second = if (reverse) a else b
            val actual = mutableListOf<Hit>()
            first.intersectEllipse(second) { x, y, z1, z2 ->
                actual.add(if (reverse) Hit(x, y, z2, z1) else Hit(x, y, z1, z2))
            }
            assertEquals("reverse=$reverse, hits=$actual", expected.size, actual.size)
            for (point in expected) {
                val hit = actual.minBy { hypot(it.x - point.x, it.y - point.y) }
                actual.remove(hit)
                assertEquals(point.x, hit.x, 1e-8)
                assertEquals(point.y, hit.y, 1e-8)
                assertEquals(point.z1, hit.z1, 1e-7)
                assertEquals(point.z2, hit.z2, 1e-7)
            }
        }
    }

    private fun quadrants(dx: Double, dy: Double, otherZ: (Double, Double) -> Double) =
        listOf(-dx, dx).flatMap { x ->
            listOf(-dy, dy).map { y -> Hit(x, y, 10 + 2 * x - 3 * y, otherZ(x, y)) }
        }

    @Test fun fourCrossingsPreserveIndependentElevationsOnReflectedAxes() {
        // x²/4 + y² = x² + y²/4 = 1.
        val a = sqrt(.8)
        checkPair(wide, tall, quadrants(a, a) { x, y -> 20 + 3 * y - 5 * x })
    }

    @Test fun rotatedAxesYieldFourNonSymmetricCoordinates() {
        val r = sqrt(2.0)
        val tilted = SnapEllipse(
            0.0, 0.0, 30.0, r, r, 0.0, -r / 2, r / 2, 0.0, 0.0, 2 * PI,
        )
        // Subtracting the conics leaves x² - 2xy - y² = 0.
        val expected = listOf(-1 + r, -1 - r).flatMap { slope ->
            val dx = 1 / sqrt(.25 + slope * slope)
            listOf(dx, -dx).map { x ->
                val y = x * slope
                Hit(x, y, 10 + 2 * x - 3 * y, 30.0)
            }
        }
        checkPair(wide, tilted, expected)
    }

    @Test fun circleAndEllipseUseTheirActualRadii() {
        val r = sqrt(2.5)
        val circle = wide.copy(z = -7.0, ax = r, by = r, az = 0.0, bz = 0.0)
        checkPair(wide, circle, quadrants(sqrt(2.0), sqrt(.5)) { _, _ -> -7.0 })
    }

    @Test fun internalAndExternalTangenciesAreSingleHitsIncludingAtPi() {
        val smaller = wide.copy(ax = 1.0, by = .5, z = 30.0, az = 2.0)
        checkPair(wide, smaller.copy(x = 1.0), listOf(Hit(2.0, 0.0, 14.0, 32.0)))
        checkPair(wide, smaller.copy(x = 3.0), listOf(Hit(2.0, 0.0, 14.0, 28.0)))
        checkPair(wide, smaller.copy(x = -3.0), listOf(Hit(-2.0, 0.0, 6.0, 32.0)))
        checkPair(wide, smaller.copy(x = .9999), emptyList())
        checkPair(wide, smaller.copy(x = 3.0001), emptyList())
    }

    @Test fun bothArcLimitsApplyAcrossTheParameterSeam() {
        val right = wide.copy(start = PI / 2, sweep = -PI)
        val top = tall.copy(start = -PI / 2, sweep = PI)
        val a = sqrt(.8)
        checkPair(right, top, listOf(Hit(a, a, 10 - a, 20 - 2 * a)))
        checkPair(right.copy(sweep = -PI / 8), top, emptyList())
    }

    @Test fun coincidentProjectionsHaveNoIsolatedCrossing() {
        checkPair(wide, wide, emptyList())
        val swapped = wide.copy(z = -20.0, ax = 0.0, ay = 1.0, bx = 2.0, by = 0.0)
        checkPair(wide, swapped, emptyList())
    }
}
