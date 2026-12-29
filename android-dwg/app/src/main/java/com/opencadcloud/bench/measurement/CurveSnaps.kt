package com.opencadcloud.bench

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.IntBuffer
import kotlin.math.*

/** XYZ2/3 ellipse records and the optional XYZ3 material table stay memory mapped. */
internal class CurveSnaps(private val data: ByteBuffer, private val materials: IntBuffer? = null) {
    private companion object {
        const val BYTES = 88
        const val GROUP = 16
        const val TURN = 2 * PI
    }

    private val count = data.remaining() / BYTES
    private val bounds: DoubleArray

    private external fun buildMappedBounds(data: ByteBuffer, count: Int, bounds: DoubleArray): Boolean

    init {
        require(data.remaining() % BYTES == 0)
        require(materials == null || materials.remaining() == count)
        bounds = DoubleArray(((count + GROUP - 1) / GROUP) * 4)
        if (count in 1..500_000 && data.isDirect && data.position() == 0 &&
            data.order() == ByteOrder.nativeOrder() && SnapGridValidation.native) {
            require(buildMappedBounds(data, count, bounds))
        } else {
            buildJvmBounds()
        }
    }

    private fun buildJvmBounds() {
        for (index in 0 until count) {
            val offset = index * BYTES
            for (i in 0..10) require(data.getDouble(offset + i * 8).isFinite())
            val x = data.getDouble(offset)
            val y = data.getDouble(offset + 8)
            val dx = hypot(data.getDouble(offset + 24), data.getDouble(offset + 48))
            val dy = hypot(data.getDouble(offset + 32), data.getDouble(offset + 56))
            val at = index / GROUP * 4
            val first = index % GROUP == 0
            if (first || x - dx < bounds[at]) bounds[at] = x - dx
            if (first || y - dy < bounds[at+1]) bounds[at+1] = y - dy
            if (first || x + dx > bounds[at+2]) bounds[at+2] = x + dx
            if (first || y + dy > bounds[at+3]) bounds[at+3] = y + dy
        }
    }

    private inline fun forNearby(
        p: MeasurePoint, radius: Double, layers: GpuLayers?, visit: (Int) -> Unit,
    ) {
        for (at in bounds.indices step 4) {
            if (bounds[at] > p.x + radius || bounds[at+1] > p.y + radius ||
                bounds[at+2] < p.x - radius || bounds[at+3] < p.y - radius) continue
            val first = at / 4 * GROUP
            for (index in first until minOf(count, first + GROUP)) {
                val material = materials?.get(index) ?: 0
                if (material != 0 && layers?.visible(material - 1) == false) continue
                val offset = index * BYTES
                visit(offset)
            }
        }
    }

    // Limit pairwise work on crowded plans. Inverse axes bound how far the
    // pointer aperture can reach in the unit-circle coordinate system.
    fun crossingCandidates(p: MeasurePoint, radius: Double, layers: GpuLayers?): List<SnapEllipse> {
        class Ranked(val offset: Int, val distance: Double)
        val limit = 64
        val heap = java.util.PriorityQueue<Ranked>(
            compareByDescending<Ranked> { it.distance }.thenByDescending { it.offset }
        )
        forNearby(p, radius, layers) { offset ->
            val x = data.getDouble(offset)
            val y = data.getDouble(offset + 8)
            val ax = data.getDouble(offset + 24)
            val ay = data.getDouble(offset + 32)
            val bx = data.getDouble(offset + 48)
            val by = data.getDouble(offset + 56)
            val signed = ax * by - ay * bx
            val det = abs(signed)
            if (det <= 1e-14 * hypot(ax, ay) * hypot(bx, by)) return@forNearby
            val u = (p.x - x) * by - (p.y - y) * bx
            val v = (p.y - y) * ax - (p.x - x) * ay
            if (abs(hypot(u, v) - det) > radius * (hypot(ax, ay) + hypot(bx, by))) return@forNearby
            // Inverse-map the aperture center and use the closest point on
            // the unit arc. The smallest singular value maps its distance
            // back to a lower bound in scene units, exact for circles.
            val start = data.getDouble(offset + 72)
            val sweep = data.getDouble(offset + 80)
            var residual = abs(hypot(u, v) - det)
            if (abs(sweep) < TURN) {
                val angle = atan2(v / signed, u / signed)
                val delta = if (sweep >= 0) angle - start else start - angle
                if ((delta % TURN + TURN) % TURN > abs(sweep)) {
                    fun endpoint(t: Double) = hypot(u - signed * cos(t), v - signed * sin(t))
                    residual = minOf(endpoint(start), endpoint(start + sweep))
                }
            }
            val norm = .5 * (hypot(ax + by, ay - bx) + hypot(ax - by, ay + bx))
            val distance = residual / norm
            if (!distance.isFinite() || distance > radius) return@forNearby
            if (heap.size == limit) {
                if (distance >= heap.peek().distance) return@forNearby
                heap.remove()
            }
            heap.add(Ranked(offset, distance))
        }
        return heap.sortedWith(compareBy<Ranked> { it.distance }.thenBy { it.offset }).map { entry ->
            val o = entry.offset
            SnapEllipse(data.getDouble(o), data.getDouble(o + 8), data.getDouble(o + 16),
                data.getDouble(o + 24), data.getDouble(o + 32), data.getDouble(o + 40),
                data.getDouble(o + 48), data.getDouble(o + 56), data.getDouble(o + 64),
                data.getDouble(o + 72), data.getDouble(o + 80), entry.distance)
        }
    }

    fun pick(
        p: MeasurePoint, radius: Double, options: SnapOptions, anchor: MeasurePoint?,
        layers: GpuLayers? = null,
    ): SnapHit? {
        val quadrants = SnapMode.QUADRANT in options
        val tangent = anchor != null && SnapMode.TANGENT in options
        val nearest = SnapMode.NEAREST in options
        val perpendicular = anchor != null && SnapMode.PERPENDICULAR in options
        if (!quadrants && !tangent && !nearest && !perpendicular) return null
        var workspace: RootIntervals? = null
        var normal: SnapHit? = null
        var normalDistance = radius
        var feature: SnapHit? = null
        var projection: SnapHit? = null
        var featureDistance = radius
        var projectedDistance = radius
        forNearby(p, radius, layers) { offset ->
            val x = data.getDouble(offset)
            val y = data.getDouble(offset + 8)
            val ax = data.getDouble(offset + 24)
            val ay = data.getDouble(offset + 32)
            val bx = data.getDouble(offset + 48)
            val by = data.getDouble(offset + 56)
            if (abs(p.x - x) > abs(ax) + abs(bx) + radius ||
                abs(p.y - y) > abs(ay) + abs(by) + radius) return@forNearby
            val start = data.getDouble(offset + 72)
            val sweep = data.getDouble(offset + 80)
            fun offer(angle: Double, kind: Int) {
                val delta = if (sweep >= 0) angle - start else start - angle
                val along = ((delta % TURN) + TURN) % TURN
                if (along > abs(sweep) + 1e-10 && TURN - along > 1e-10) return
                val c = cos(angle)
                val s = sin(angle)
                val px = x + ax*c + bx*s
                val py = y + ay*c + by*s
                val distance = hypot(px - p.x, py - p.y)
                val limit = when (kind) {
                    5 -> projectedDistance
                    8 -> normalDistance
                    else -> featureDistance
                }
                val previous = when (kind) {
                    5 -> projection
                    8 -> normal
                    else -> feature
                }
                val same = previous?.coincides(px, py) == true
                if (distance >= radius || (distance >= limit && !same)) return
                if (kind == 8 && anchor != null && hypot(px - anchor.x, py - anchor.y) <= 1e-12) return
                val z = data.getDouble(offset + 16) + data.getDouble(offset + 40)*c + data.getDouble(offset + 64)*s
                if (!distance.isFinite() || !z.isFinite()) return
                val next = SnapHit(MeasurePoint(px, py), kind, z, layers?.version)
                val hit = when {
                    !same -> next
                    distance < limit -> next.consistentHeight(previous?.z)
                    else -> requireNotNull(previous).consistentHeight(z)
                }
                if (kind == 5) {
                    projectedDistance = minOf(distance, limit)
                    projection = hit
                } else if (kind == 8) {
                    normalDistance = minOf(distance, limit)
                    normal = hit
                } else {
                    featureDistance = minOf(distance, limit)
                    feature = hit
                }
            }
            if (quadrants) {
                // Extrema in the projected drawing axes, including rotated ellipses.
                val horizontal = atan2(bx, ax)
                val vertical = atan2(by, ay)
                offer(horizontal, 3)
                offer(horizontal + PI, 3)
                offer(vertical, 3)
                offer(vertical + PI, 3)
            }
            val det = ax*by - ay*bx
            if (abs(det) <= 1e-14 * hypot(ax, ay) * hypot(bx, by)) return@forNearby
            if (tangent && anchor != null) {
                // In the unit circle frame a tangent satisfies u*cos(t) + v*sin(t) = 1.
                val u = ((anchor.x - x)*by - (anchor.y - y)*bx) / det
                val v = ((anchor.y - y)*ax - (anchor.x - x)*ay) / det
                val distance = hypot(u, v)
                if (distance > 1) {
                    val heading = atan2(v, u)
                    val angle = acos(1 / distance)
                    offer(heading + angle, 10)
                    offer(heading - angle, 10)
                }
            }
            if (feature != null || (!nearest && !perpendicular)) return@forNearby
            // Reject an aperture that cannot reach the unit circle under the inverse map.
            val u = (p.x - x)*by - (p.y - y)*bx
            val v = (p.y - y)*ax - (p.x - x)*ay
            if (abs(hypot(u, v) - abs(det)) > radius * (hypot(ax, ay) + hypot(bx, by))) return@forNearby

            // A normal foot satisfies (curve(t) - origin) dot curve'(t) = 0.
            // Both halves are needed for interior feet and partial ellipses.
            val mixed = ax*bx + ay*by
            val difference = bx*bx + by*by - ax*ax - ay*ay
            fun feet(origin: MeasurePoint, kind: Int) {
                val dx = x - origin.x
                val dy = y - origin.y
                val linear = dx*bx + dy*by
                val sine = -(dx*ax + dy*ay)
                if (maxOf(abs(mixed), abs(difference)) <= 1e-14 * abs(det)) {
                    if (dx == 0.0 && dy == 0.0) return
                    val angle = atan2(linear, -sine)
                    offer(angle, kind)
                    offer(angle + PI, kind)
                    return
                }
                val solver = workspace ?: RootIntervals().also { workspace = it }
                for (side in 0..1) {
                    val sign = if (side == 0) 1.0 else -1.0
                    // Substitute tan(t/2) on each semicircle, bounded to [-1,1].
                    val q = solver.coefficients[4]
                    q[0] = mixed + sign*linear
                    q[1] = 2*(difference + sign*sine)
                    q[2] = -6*mixed
                    q[3] = 2*(sign*sine - difference)
                    q[4] = mixed - sign*linear
                    val count = solver.isolate(4)
                    for (i in 0 until count) {
                        val t = solver.roots[4][i]
                        if (side == 1 && abs(t) == 1.0) continue
                        offer(2*atan(t) + side*PI, kind)
                    }
                }
            }
            if (perpendicular && anchor != null) feet(anchor, 8)
            if (nearest && normal == null) {
                offer(start, 5)
                offer(start + sweep, 5)
                feet(p, 5)
            }
        }
        return feature ?: normal ?: projection
    }
}
