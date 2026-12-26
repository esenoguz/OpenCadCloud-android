package com.opencadcloud.bench

import java.nio.ByteBuffer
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
    private val bounds = DoubleArray(((count + GROUP - 1) / GROUP) * 4)

    init {
        require(data.remaining() % BYTES == 0)
        require(materials == null || materials.remaining() == count)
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

    fun pick(
        p: MeasurePoint, radius: Double, options: SnapOptions, anchor: MeasurePoint?,
        layers: GpuLayers? = null,
    ): SnapHit? {
        val quadrants = SnapMode.QUADRANT in options
        val tangent = anchor != null && SnapMode.TANGENT in options
        val nearest = SnapMode.NEAREST in options
        if (!quadrants && !tangent && !nearest) return null
        var feature: SnapHit? = null
        var projection: SnapHit? = null
        var featureDistance = radius
        var projectedDistance = radius
        for (at in bounds.indices step 4) {
            if (bounds[at] > p.x + radius || bounds[at+1] > p.y + radius ||
                bounds[at+2] < p.x - radius || bounds[at+3] < p.y - radius) continue
            val first = at / 4 * GROUP
            for (index in first until minOf(count, first + GROUP)) {
                val material = materials?.get(index) ?: 0
                if (material != 0 && layers?.visible(material - 1) == false) continue
                val offset = index * BYTES
                val x = data.getDouble(offset)
                val y = data.getDouble(offset + 8)
                val ax = data.getDouble(offset + 24)
                val ay = data.getDouble(offset + 32)
                val bx = data.getDouble(offset + 48)
                val by = data.getDouble(offset + 56)
                if (abs(p.x - x) > abs(ax) + abs(bx) + radius ||
                    abs(p.y - y) > abs(ay) + abs(by) + radius) continue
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
                    if (distance >= (if (kind == 5) projectedDistance else featureDistance)) return
                    val z = data.getDouble(offset + 16) + data.getDouble(offset + 40)*c + data.getDouble(offset + 64)*s
                    if (!distance.isFinite() || !z.isFinite()) return
                    val hit = SnapHit(MeasurePoint(px, py), kind, z, layers?.version)
                    if (kind == 5) {
                        projectedDistance = distance
                        projection = hit
                    } else {
                        featureDistance = distance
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
                if (abs(det) <= 1e-14 * hypot(ax, ay) * hypot(bx, by)) continue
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
                if (nearest && feature == null) {
                    offer(start, 5)
                    offer(start + sweep, 5)
                    val u = ((p.x - x)*by - (p.y - y)*bx) / det
                    val v = ((p.y - y)*ax - (p.x - x)*ay) / det
                    val initial = atan2(v, u)
                    // Refine the orthogonal foot on the actual parametric curve.
                    // Interior points on eccentric ellipses can have several stationary feet.
                    val seeds = if (u*u + v*v >= 1) 1 else 4
                    for (i in 0 until seeds) {
                        var angle = initial + i * PI / 2
                        for (step in 0 until 12) {
                            val c = cos(angle)
                            val s = sin(angle)
                            val rx = ax*c + bx*s
                            val ry = ay*c + by*s
                            val dx = bx*c - ax*s
                            val dy = by*c - ay*s
                            val ex = x + rx - p.x
                            val ey = y + ry - p.y
                            val slope = dx*dx + dy*dy - ex*rx - ey*ry
                            if (slope == 0.0) break
                            val correction = ((ex*dx + ey*dy) / slope).coerceIn(-.5, .5)
                            angle -= correction
                            if (abs(correction) < 1e-12) break
                        }
                        offer(angle, 5)
                    }
                }
            }
        }
        return feature ?: projection
    }
}
