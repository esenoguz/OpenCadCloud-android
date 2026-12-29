package com.opencadcloud.bench

import kotlin.math.abs
import kotlin.math.hypot

// Split the parameter circle into two semicircles. The half-angle variable
// stays in [-1,1], including tangencies and the point opposite angle zero.
internal fun SnapEllipse.intersectEllipse(
    other: SnapEllipse, offer: (Double, Double, Double, Double) -> Unit,
) {
    intersectEllipse(other, RootIntervals(), offer)
}

internal fun SnapEllipse.intersectEllipse(
    other: SnapEllipse, solver: RootIntervals, offer: (Double, Double, Double, Double) -> Unit,
) {
    if (!valid || !other.valid) return
    if (abs(x - other.x) > hypot(ax, bx) + hypot(other.ax, other.bx) ||
        abs(y - other.y) > hypot(ay, by) + hypot(other.ay, other.by)) return

    // Map this ellipse into the other ellipse's unit-circle basis.
    val divisor = other.ax * other.by - other.ay * other.bx
    fun u(dx: Double, dy: Double) = (dx * other.by - dy * other.bx) / divisor
    fun v(dx: Double, dy: Double) = (dy * other.ax - dx * other.ay) / divisor
    val cx = u(x - other.x, y - other.y)
    val cy = v(x - other.x, y - other.y)
    val ux = u(ax, ay)
    val uy = v(ax, ay)
    val vx = u(bx, by)
    val vy = v(bx, by)

    // |C + U cos(t) + V sin(t)|² = 1. Eliminate sin² with 1-cos².
    val constant = cx*cx + cy*cy + vx*vx + vy*vy - 1
    val linear = 2 * (cx*ux + cy*uy)
    val sine = 2 * (cx*vx + cy*vy)
    val mixed = 2 * (ux*vx + uy*vy)
    val square = ux*ux + uy*uy - vx*vx - vy*vy
    // Coincident supports have no isolated root.
    if (maxOf(abs(constant), abs(linear), abs(sine), abs(mixed), abs(square)) < 1e-14) return

    for (side in 0..1) {
        val sign = if (side == 0) 1.0 else -1.0
        val polynomial = solver.coefficients[4]
        polynomial[0] = constant + square + sign * linear
        polynomial[1] = 2 * (mixed + sign * sine)
        polynomial[2] = 2 * (constant - square)
        polynomial[3] = 2 * (sign * sine - mixed)
        polynomial[4] = constant + square - sign * linear
        val count = solver.isolate(4)
        for (i in 0 until count) {
            val t = solver.roots[4][i]
            if (side == 1 && abs(t) == 1.0) continue
            val c = sign * (1 - t*t) / (1 + t*t)
            val s = sign * 2*t / (1 + t*t)
            if (!inArc(c, s)) continue
            val a = cx + ux*c + vx*s
            val b = cy + uy*c + vy*s
            val norm = hypot(a, b)
            if (!norm.isFinite() || abs(norm - 1) > 1e-9 || !other.inArc(a, b)) continue
            val firstZ = z + az*c + bz*s
            val secondZ = other.z + (other.az*a + other.bz*b) / norm
            if (firstZ.isFinite() && secondZ.isFinite())
                offer(x + ax*c + bx*s, y + ay*c + by*s, firstZ, secondZ)
        }
    }
}

// The derivative's roots partition [-1,1] into monotone intervals. Also
// evaluate the boundaries themselves to retain roots without sign changes.
internal class RootIntervals {
    val coefficients = Array(5) { DoubleArray(5) }
    val roots = Array(5) { DoubleArray(5) }

    fun isolate(degree: Int): Int {
        val p = coefficients[degree]
        var scale = 0.0
        for (i in 0..degree) scale = maxOf(scale, abs(p[i]))
        if (scale == 0.0 || !scale.isFinite()) return 0
        val epsilon = 3e-14 * scale
        for (i in 1..degree) coefficients[degree - 1][i - 1] = i * p[i]
        val partitions = if (degree == 1) 0 else isolate(degree - 1)
        fun value(t: Double): Double {
            var v = p[degree]
            for (i in degree - 1 downTo 0) v = v * t + p[i]
            return v
        }
        val result = roots[degree]
        var count = 0
        var left = -1.0
        var start = value(left)
        if (abs(start) <= epsilon) result[count++] = left
        for (i in 0..partitions) {
            val right = if (i == partitions) 1.0 else roots[degree - 1][i]
            if (right <= left) continue
            val end = value(right)
            if (abs(end) <= epsilon) {
                result[count++] = right
            } else if (abs(start) > epsilon && (start < 0) != (end < 0)) {
                var lo = left
                var hi = right
                repeat(52) {
                    val mid = (lo + hi) * .5
                    if ((value(mid) < 0) == (start < 0)) lo = mid else hi = mid
                }
                result[count++] = (lo + hi) * .5
            }
            if (count == degree) break
            left = right
            start = end
        }
        return count
    }
}
