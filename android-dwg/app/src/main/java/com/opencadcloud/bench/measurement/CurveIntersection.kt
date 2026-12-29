package com.opencadcloud.bench

import kotlin.math.*

/** XY is normalized for the scene. All three Z terms remain in drawing units. */
internal data class SnapEllipse(
    val x: Double, val y: Double, val z: Double,
    val ax: Double, val ay: Double, val az: Double,
    val bx: Double, val by: Double, val bz: Double,
    val start: Double, val sweep: Double,
    val apertureLowerBound: Double = 0.0,
) {
    private companion object {
        const val TURN = 2 * PI
        const val SAMPLE = 2e-7
        const val ANGLE_EPS = 1e-10
    }

    private val det = ax * by - ay * bx
    private val radius = hypot(ax, ay)
    private val second = hypot(bx, by)
    internal val valid = abs(det) > 1e-14 * radius * second && det.isFinite() &&
        x.isFinite() && y.isFinite() && z.isFinite() && az.isFinite() && bz.isFinite() &&
        start.isFinite() && abs(sweep) > 0 && abs(sweep) <= TURN + 1e-8

    fun isCircle(): Boolean = valid && abs(radius - second) <= 1e-12 * radius &&
        abs(ax * bx + ay * by) <= 1e-12 * radius * second

    internal fun inArc(c: Double, s: Double): Boolean {
        if (abs(sweep) >= TURN - ANGLE_EPS) return true
        val delta = atan2(s, c) - start
        val offset = (if (sweep > 0) delta else -delta) % TURN
        val along = if (offset < 0) offset + TURN else offset
        return along <= abs(sweep) + ANGLE_EPS || TURN - along <= ANGLE_EPS
    }

    // Intersect a supporting line with the parameter circle. Its equation
    // is a*cos(t) + b*sin(t) = distance even under shear or reflection.
    private inline fun roots(a: Double, b: Double, distance: Double, emit: (Double, Double) -> Unit) {
        val length = hypot(a, b)
        val ratio = distance / length
        if (!ratio.isFinite() || abs(ratio) > 1 + 1e-14) return
        val u = a / length
        val v = b / length
        if (abs(ratio) >= 1 - 1e-14) {
            val c = u * sign(ratio)
            val s = v * sign(ratio)
            if (inArc(c, s)) emit(c, s)
            return
        }
        val half = sqrt((1 - ratio) * (1 + ratio))
        for (i in 0..1) {
            val offset = if (i == 0) half else -half
            val c = u * ratio - v * offset
            val s = v * ratio + u * offset
            if (inArc(c, s)) emit(c, s)
        }
    }

    fun intersectLine(line: DoubleArray, offer: (Double, Double, Double, Double) -> Unit) {
        if (!valid || line.size < 4) return
        val dx = line[2] - line[0]
        val dy = line[3] - line[1]
        val length = hypot(dx, dy)
        if (!length.isFinite() || length == 0.0) return
        val ux = dx / length
        val uy = dy / length
        val distance = ux * (line[1] - y) - uy * (line[0] - x)
        roots(ux * ay - uy * ax, ux * by - uy * bx, distance) { c, s ->
            val px = x + ax * c + bx * s
            val py = y + ay * c + by * s
            val pz = z + az * c + bz * s
            val t = ((px - line[0]) * ux + (py - line[1]) * uy) / length
            if (t >= -1e-12 && t <= 1 + 1e-12 && pz.isFinite())
                offer(px, py, pz, t.coerceIn(0.0, 1.0))
        }
    }

    fun intersectCircle(other: SnapEllipse, offer: (Double, Double, Double, Double) -> Unit) {
        if (!isCircle() || !other.isCircle()) return
        val dx = other.x - x
        val dy = other.y - y
        val d = hypot(dx, dy)
        if (!d.isFinite() || d == 0.0) return // Concentric circles have no isolated crossing.
        val nx = dx / d
        val ny = dy / d
        val sum = radius + other.radius
        val diff = radius - other.radius
        if (d > sum + 1e-14 * sum || d < abs(diff) - 1e-14 * sum) return
        // Signed distance to the radical axis, avoiding subtraction of squares.
        val distance = (d + diff * sum / d) * .5
        roots(nx * ax + ny * ay, nx * bx + ny * by, distance) { c, s ->
            val rx = ax * c + bx * s
            val ry = ay * c + by * s
            // Invert the second basis so its own sweep and elevation apply.
            val u = ((rx - dx) * other.by - (ry - dy) * other.bx) / other.det
            val v = ((ry - dy) * other.ax - (rx - dx) * other.ay) / other.det
            if (other.inArc(u, v)) {
                val z1 = z + az * c + bz * s
                val z2 = other.z + other.az * u + other.bz * v
                val px = x + rx
                val py = y + ry
                if (px.isFinite() && py.isFinite() && z1.isFinite() && z2.isFinite())
                    offer(px, py, z1, z2)
            }
        }
    }

    /** Match a rounded render vertex only when it lies on this visible arc. */
    fun containsSample(x: Double, y: Double): Boolean {
        if (!valid || !x.isFinite() || !y.isFinite()) return false
        val dx = x - this.x
        val dy = y - this.y
        val u = (dx * by - dy * bx) / det
        val v = (dy * ax - dx * ay) / det
        val norm = hypot(u, v)
        // Bound the effect of float rounding through the inverse basis.
        if (abs(norm - 1) * abs(det) > SAMPLE * hypot(radius, second)) return false
        var angle = atan2(v, u)
        // On an eccentric ellipse a radial projection can amplify the rounding
        // error. Refine along the tangent, testing actual XY distance each time.
        for (i in 0..3) {
            val c = cos(angle)
            val s = sin(angle)
            val ex = dx - ax * c - bx * s
            val ey = dy - ay * c - by * s
            if (hypot(ex, ey) <= SAMPLE && inArc(c, s)) return true
            val tx = bx * c - ax * s
            val ty = by * c - ay * s
            val step = (ex * tx + ey * ty) / (tx * tx + ty * ty)
            if (!step.isFinite() || abs(step) < 1e-14) break
            angle += step.coerceIn(-.5, .5)
        }
        fun near(t: Double) =
            hypot(dx - ax * cos(t) - bx * sin(t), dy - ay * cos(t) - by * sin(t)) <= SAMPLE
        return near(start) || near(start + sweep)
    }
}
