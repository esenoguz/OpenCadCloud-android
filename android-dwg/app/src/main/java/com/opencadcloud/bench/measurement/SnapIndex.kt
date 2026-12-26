package com.opencadcloud.bench

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.hypot

data class SnapHit(
    val point: MeasurePoint, val kind: Int, val z: Double? = null,
    internal val layerVersion: Long? = null,
)

internal object SnapGridValidation {
    private val native by lazy {
        try {
            System.loadLibrary("cgretained")
            true
        } catch (_: UnsatisfiedLinkError) {
            false
        }
    }

    private external fun checkMapped(ids: java.nio.IntBuffer, count: Int): Boolean

    fun valid(ids: java.nio.IntBuffer): Boolean {
        val count = ids.limit()
        // Grid IDs were written by DataOutputStream. Keep the JVM path for
        // tests, non-mapped data and buffers with another byte order.
        if (ids.isDirect && ids.order() == ByteOrder.BIG_ENDIAN && native)
            return checkMapped(ids, count)
        val seen = java.util.BitSet(count)
        for (index in 0 until count) {
            val id = ids[index]
            if (id !in 0 until count || seen.get(id)) return false
            seen.set(id)
        }
        return true
    }
}

/** Sorted native entity features, not artificial arc tessellation vertices. */
class SnapIndex private constructor(
    private val data: ByteBuffer, private val stride: Int, packed: ByteBuffer?,
    private val materialPoints: Boolean = false,
) {
    constructor(data: ByteBuffer, stride: Int = 12) : this(data, stride, null)

    internal val gridHit: Boolean
    private var curves: CurveSnaps? = null
    private var segments: SegmentSpatialIndex? = null
    private var current: RenderScene? = null
    private val layerVersion get() = current?.gpuLayers?.version

    // XYZ3 stores (material + 1) above the three feature bits. A zero prefix
    // is independent of the palette. Older files store the full kind directly.
    private fun pointKind(offset: Int): Int {
        val packed = data.getInt(offset + 8)
        if (!materialPoints) return packed
        val material = packed ushr 3
        if (material != 0 && current?.gpuLayers?.visible(material - 1) == false) return -1
        return packed and 7
    }

    var geometry: RenderScene?
        get() = current
        set(value) {
            segments = value?.let { SegmentSpatialIndex(it) }
            current = value
        }

    internal fun attach(scene: RenderScene, packed: ByteBuffer?): Boolean {
        if (packed != null) {
            try {
                segments = SegmentSpatialIndex(scene, packed)
                current = scene
                return true
            } catch (_: IllegalArgumentException) {
                // Derived acceleration data is optional.
            } catch (_: java.nio.BufferUnderflowException) {
            } catch (_: IndexOutOfBoundsException) {
            }
        }
        geometry = scene
        return false
    }

    internal fun writeTree(out: java.io.DataOutputStream): Boolean {
        val bytes = 24L + 4L * (offsets.size + count)
        if (bytes > SegmentSpatialIndex.MAX_BYTES) return false
        out.writeInt(GRID_MAGIC)
        out.writeInt(count)
        out.writeFloat(minX)
        out.writeFloat(minY)
        out.writeFloat(width)
        out.writeFloat(height)
        val scratch = ByteBuffer.allocate(64 * 1024)
        val ints = scratch.asIntBuffer()
        for (source in arrayOf(java.nio.IntBuffer.wrap(offsets), order.duplicate())) {
            while (source.hasRemaining()) {
                val n = minOf(ints.capacity(), source.remaining())
                val end = source.limit()
                source.limit(source.position() + n)
                ints.clear()
                ints.put(source)
                source.limit(end)
                out.write(scratch.array(), 0, n * 4)
            }
        }
        return segments?.write(out, SegmentSpatialIndex.MAX_BYTES - bytes) == true
    }

    private fun restoreGrid(input: ByteBuffer): Boolean {
        val bytes = 24L + 4L * (offsets.size + count)
        if (input.remaining() < bytes || input.int != GRID_MAGIC || input.int != count) return false
        val x = input.float
        val y = input.float
        val w = input.float
        val h = input.float
        if (!x.isFinite() || !y.isFinite() || !w.isFinite() || !h.isFinite() || w <= 0 || h <= 0)
            return false
        val values = input.asIntBuffer()
        values.get(offsets)
        val regionOrder = values.slice()
        regionOrder.limit(count)
        if (offsets.first() != 0 || offsets.last() != count ||
            (1 until offsets.size).any { offsets[it] < offsets[it - 1] }) return false
        if (!SnapGridValidation.valid(regionOrder)) return false
        // Keep only the cell table on heap. The verified, read-only BVH mapping
        // supplies the requested region's point IDs without a second full copy.
        order = if (input.isReadOnly) regionOrder else java.nio.IntBuffer.allocate(count).also {
            it.put(regionOrder)
            it.flip()
        }
        input.position(input.position() + (offsets.size + count) * 4)
        minX = x
        minY = y
        width = w
        height = h
        return true
    }

    private val count = data.limit() / stride
    private val grid = 128
    private val offsets = IntArray(grid * grid + 1)
    private lateinit var order: java.nio.IntBuffer
    internal val mappedOrder get() = order.isDirect && order.isReadOnly
    private var minX = Float.POSITIVE_INFINITY
    private var minY = Float.POSITIVE_INFINITY
    private var width = 1f
    private var height = 1f

    private fun cellX(x: Double) = (((x - minX) / width * grid).toInt()).coerceIn(0, grid - 1)

    private fun cellY(y: Double) = (((y - minY) / height * grid).toInt()).coerceIn(0, grid - 1)

    init {
        gridHit = packed != null && restoreGrid(packed)
        if (!gridHit) {
            order = java.nio.IntBuffer.allocate(count)
            offsets.fill(0)
            buildGrid()
        }
    }

    private fun buildGrid() {
        var maxX = Float.NEGATIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        for (i in 0 until count) {
            val x = data.getFloat(i * stride)
            val y = data.getFloat(i * stride + 4)
            minX = minOf(minX, x)
            minY = minOf(minY, y)
            maxX = maxOf(maxX, x)
            maxY = maxOf(maxY, y)
        }
        if (count == 0) {
            minX = 0f
            minY = 0f
        } else {
            width = (maxX - minX).coerceAtLeast(1e-9f)
            height = (maxY - minY).coerceAtLeast(1e-9f)
        }
        for (i in 0 until count) {
            val cell =
                cellY(data.getFloat(i * stride + 4).toDouble()) * grid +
                    cellX(data.getFloat(i * stride).toDouble())
            offsets[cell + 1]++
        }
        for (i in 1 until offsets.size) offsets[i] += offsets[i - 1]
        val cursor = offsets.copyOf()
        for (i in 0 until count) {
            val cell =
                cellY(data.getFloat(i * stride + 4).toDouble()) * grid +
                    cellX(data.getFloat(i * stride).toDouble())
            order.put(cursor[cell]++, i)
        }
    }

    fun nearest(
        p: MeasurePoint,
        radius: Double,
        options: SnapOptions = SnapOptions(setOf(SnapMode.ENDPOINT)),
    ): SnapHit? {
        if (!radius.isFinite() || radius < 0 || !p.x.isFinite() || !p.y.isFinite()) return null
        if (count == 0) return null
        var best = radius * radius
        var selected = -1
        var selectedKind = -1
        var ambiguousHeight = false
        for (y in cellY(p.y - radius)..cellY(p.y + radius)) for (x in
            cellX(p.x - radius)..cellX(p.x + radius)) {
            val cell = y * grid + x
            for (j in offsets[cell] until offsets[cell + 1]) {
                val i = order[j]
                val kind = pointKind(i * stride)
                if (!options.accepts(kind)) continue
                val dx = data.getFloat(i * stride) - p.x
                val dy = data.getFloat(i * stride + 4) - p.y
                val distance = dx * dx + dy * dy
                if (stride == 20 && selected >= 0 && distance == best &&
                    data.getFloat(i * stride) == data.getFloat(selected * stride) &&
                    data.getFloat(i * stride + 4) == data.getFloat(selected * stride + 4) &&
                    data.getDouble(i * stride + 12) != data.getDouble(selected * stride + 12)
                ) ambiguousHeight = true
                if (distance < best || (distance == best && i > selected)) {
                    if (distance < best) ambiguousHeight = false
                    best = distance
                    selected = i
                    selectedKind = kind
                }
            }
        }
        return if (selected < 0) null
        else
            SnapHit(
                MeasurePoint(
                    data.getFloat(selected * stride).toDouble(),
                    data.getFloat(selected * stride + 4).toDouble(),
                ),
                selectedKind,
                if (stride == 20 && !ambiguousHeight)
                    data.getDouble(selected * stride + 12).takeIf { it.isFinite() } else null,
                layerVersion,
            )
    }

    /** Prefer a local crossing over an endpoint/midpoint, including a previously held hit. */
    fun preferred(
        p: MeasurePoint,
        radius: Double,
        held: SnapHit?,
        endpoints: Boolean = true,
        intersections: Boolean = true,
    ): SnapHit? {
        if (!radius.isFinite() || radius <= 0) return null
        val crossing = if (intersections) intersection(p, radius) else null
        if (crossing != null) return crossing
        return held?.takeIf {
            it.layerVersion == layerVersion &&
                ((it.kind == 4 && intersections) || (it.kind == 0 && endpoints)) &&
                hypot(it.point.x - p.x, it.point.y - p.y) <= radius * 1.15
        } ?: if (endpoints) nearest(p, radius) else null
    }

    /** Constraints use the other measurement endpoint, never the pointer's old location. */
    fun pick(
        p: MeasurePoint,
        radius: Double,
        held: SnapHit?,
        options: SnapOptions,
        anchor: MeasurePoint?,
    ): SnapHit? {
        if (!radius.isFinite() || radius <= 0 || !p.x.isFinite() || !p.y.isFinite()) return null
        // Keep this cache local to the pointer event: camera, options and geometry can change.
        var modelCandidates: List<DoubleArray>? = null
        fun modelSegments(): List<DoubleArray> =
            modelCandidates ?: localSegments(p, radius, true).also { modelCandidates = it }
        if (SnapMode.INTERSECTION in options || SnapMode.APPARENT_INTERSECTION in options)
            intersection(p, radius, options)?.let {
                return it
            }
        nearest(p, radius, options)?.let {
            return it
        }
        val curve = curves?.pick(p, radius, options, anchor, current?.gpuLayers)
        if (curve != null && curve.kind != 5) return curve
        var parallelHit: SnapHit? = null
        var parallelDistance = radius * radius
        if (anchor != null && (SnapMode.PERPENDICULAR in options || SnapMode.PARALLEL in options)) {
            var best = radius * radius
            var hit: SnapHit? = null
            val segments =
                if (anchor != p) modelSegments() + localSegments(anchor, radius, true)
                else modelSegments()
            for (segment in segments) {
                if (segment[4] != 0.0) continue
                val dx = segment[2] - segment[0]
                val dy = segment[3] - segment[1]
                val length = dx * dx + dy * dy
                if (length <= 1e-24) continue
                fun offer(q: MeasurePoint, fraction: Double) {
                    val distance = (q.x - p.x) * (q.x - p.x) + (q.y - p.y) * (q.y - p.y)
                    if (distance < best && hypot(q.x - anchor.x, q.y - anchor.y) > 1e-12) {
                        best = distance
                        hit = SnapHit(q, 8, segmentHeight(segment, fraction), layerVersion)
                    }
                }
                if (SnapMode.PERPENDICULAR in options) {
                    val t = ((anchor.x - segment[0]) * dx + (anchor.y - segment[1]) * dy) / length
                    if (t in 0.0..1.0)
                        offer(MeasurePoint(segment[0] + t * dx, segment[1] + t * dy), t)
                }
                if (SnapMode.PARALLEL in options) {
                    val t = ((p.x - anchor.x) * dx + (p.y - anchor.y) * dy) / length
                    val q = MeasurePoint(anchor.x + t * dx, anchor.y + t * dy)
                    val distance = (q.x - p.x) * (q.x - p.x) + (q.y - p.y) * (q.y - p.y)
                    if (
                        distance < parallelDistance && hypot(q.x - anchor.x, q.y - anchor.y) > 1e-12
                    ) {
                        parallelDistance = distance
                        parallelHit = SnapHit(q, 9, layerVersion = layerVersion)
                    }
                }
            }
            hit?.let {
                return it
            }
        }
        if (SnapMode.NEAREST in options) {
            val line = nearestGeometry(p, radius, modelSegments())
            if (curve != null && (line == null ||
                    hypot(curve.point.x - p.x, curve.point.y - p.y) <=
                    hypot(line.point.x - p.x, line.point.y - p.y) + radius * .001)) return curve
            if (line != null) return line
        }
        // A projected parallel guide is not a point on the drawing. Never let it
        // hide an actual segment or a valid perpendicular foot in the aperture.
        parallelHit?.let {
            return it
        }
        return held?.takeIf {
            it.layerVersion == layerVersion && options.accepts(it.kind) &&
                hypot(it.point.x - p.x, it.point.y - p.y) <= radius * 1.15
        }
    }

    private fun localSegments(
        p: MeasurePoint,
        r: Double,
        modelOnly: Boolean = false,
    ): List<DoubleArray> = segments?.query(p, r, modelOnly = modelOnly).orEmpty()

    /** Bounded local query; annotation and dimension leaders are never nearest targets. */
    fun nearestGeometry(p: MeasurePoint, radius: Double): SnapHit? {
        if (!radius.isFinite() || radius <= 0 || !p.x.isFinite() || !p.y.isFinite()) return null
        return nearestGeometry(p, radius, localSegments(p, radius, true))
    }

    internal fun nearestGeometry(
        p: MeasurePoint,
        radius: Double,
        candidates: List<DoubleArray>,
    ): SnapHit? {
        var best = radius * radius
        var hit: SnapHit? = null
        for (s in candidates) {
            if (s[4] != 0.0) continue
            val dx = s[2] - s[0]
            val dy = s[3] - s[1]
            val length = dx * dx + dy * dy
            if (length <= 1e-24) continue
            val t = (((p.x - s[0]) * dx + (p.y - s[1]) * dy) / length).coerceIn(0.0, 1.0)
            val q = MeasurePoint(s[0] + t * dx, s[1] + t * dy)
            val d = (q.x - p.x) * (q.x - p.x) + (q.y - p.y) * (q.y - p.y)
            if (d < best) {
                best = d
                hit = SnapHit(q, 5, segmentHeight(s, t), layerVersion)
            } else if (d == best && hit?.point == q && hit.z != null && hit.z != segmentHeight(s, t)) {
                hit = hit.copy(z = null)
            }
        }
        return hit
    }

    private fun intersection(p: MeasurePoint, r: Double, options: SnapOptions? = null): SnapHit? {
        val local = localSegments(p, r)
        val initial = crossing(p, r, local, options)
        // A truncated list of parallel lines may hide the first transverse edge.
        if (initial != null || local.size < 96) return initial
        val wider = segments?.query(p, r, limit = 256) ?: return null
        return crossing(p, r, wider, options)
    }

    private fun endpointHeight(x: Double, y: Double): Double? {
        if (stride != 20 || count == 0) return null
        val tolerance = 4.0 * maxOf(Math.ulp(x.toFloat()), Math.ulp(y.toFloat()), 1e-10f)
        var height: Double? = null
        // Rendering stores XY as floats. If several 3D endpoints collapse into
        // the same precision window, their order cannot identify the segment.
        for (row in cellY(y - tolerance)..cellY(y + tolerance)) {
            for (column in cellX(x - tolerance)..cellX(x + tolerance)) {
                val cell = row * grid + column
                for (j in offsets[cell] until offsets[cell + 1]) {
                    val offset = order[j] * stride
                    if (pointKind(offset) != 0) continue
                    val dx = data.getFloat(offset) - x
                    val dy = data.getFloat(offset + 4) - y
                    if (dx * dx + dy * dy > tolerance * tolerance) continue
                    val value = data.getDouble(offset + 12)
                    if (!value.isFinite() || (height != null && height != value)) return null
                    height = value
                }
            }
        }
        return height
    }

    private fun segmentHeight(segment: DoubleArray, fraction: Double): Double? {
        val start = endpointHeight(segment[0], segment[1]) ?: return null
        val end = endpointHeight(segment[2], segment[3]) ?: return null
        return (start + fraction * (end - start)).takeIf { it.isFinite() }
    }

    internal fun crossing(
        p: MeasurePoint, r: Double, segments: List<DoubleArray>, options: SnapOptions?,
    ): SnapHit? {
        val apparent = options == null || SnapMode.APPARENT_INTERSECTION in options
        val real = options != null && SnapMode.INTERSECTION in options
        val heights = arrayOfNulls<Pair<Double, Double>>(segments.size)
        fun elevation(index: Int, fraction: Double): Double? {
            val s = segments[index]
            val ends = heights[index] ?: run {
                val start = endpointHeight(s[0], s[1]) ?: Double.NaN
                val end = endpointHeight(s[2], s[3]) ?: Double.NaN
                (start to end).also { heights[index] = it }
            }
            return (ends.first + (ends.second - ends.first) * fraction).takeIf { it.isFinite() }
        }
        var best = r * r
        var hit: SnapHit? = null
        for (i in segments.indices) for (j in i + 1 until segments.size) {
            val a = segments[i]
            val b = segments[j]
            if (a[4] == 1.0 && b[4] == 1.0) continue
            val dx = a[2] - a[0]
            val dy = a[3] - a[1]
            val ex = b[2] - b[0]
            val ey = b[3] - b[1]
            val det = dx * ey - dy * ex
            if (kotlin.math.abs(det) <= 1e-10 * hypot(dx, dy) * hypot(ex, ey)) continue
            val qx = b[0] - a[0]
            val qy = b[1] - a[1]
            val t = (qx * ey - qy * ex) / det
            val u = (qx * dy - qy * dx) / det
            if (t < 0 || t > 1 || u < 0 || u > 1) continue
            val x = a[0] + t * dx
            val y = a[1] + t * dy
            val d = (x - p.x) * (x - p.x) + (y - p.y) * (y - p.y)
            if (d < best) {
                val za = if (real) elevation(i, t) else null
                val zb = if (real) elevation(j, u) else null
                val z = if (za != null && zb != null && kotlin.math.abs(za - zb) <= 1e-8)
                    (za + zb) * .5 else null
                if (z == null && !apparent) continue
                best = d
                val kind = if (z != null || options == null) 4 else 11
                hit = SnapHit(MeasurePoint(x, y), kind, z, layerVersion)
            }
        }
        return hit
    }

    companion object {
        private const val GRID_MAGIC = 0x47524431 // GRD1

        // A fresh grid only reads the point section. Build the independent
        // segment tree on the caller, then publish both together. Always wait
        // for the reader before its memory files can be released or reused.
        internal fun buildParallel(
            file: File,
            source: SceneInput?,
            scene: RenderScene,
            executor: java.util.concurrent.Executor,
            treeReady: () -> Unit = {},
        ): SnapIndex {
            val grid = java.util.concurrent.CompletableFuture.supplyAsync({ read(file, null, source) }, executor)
            val tree = try {
                SegmentSpatialIndex(scene).also { treeReady() }
            } catch (failure: Throwable) {
                // Wait even on tree failure, without masking the original exception.
                grid.handle { _, _ -> Unit }.join()
                throw failure
            }
            val index = try {
                grid.join()
            } catch (failure: java.util.concurrent.CompletionException) {
                throw failure.cause ?: failure
            }
            index.segments = tree
            index.current = scene
            return index
        }

        fun read(file: File, packed: ByteBuffer? = null, source: SceneInput? = null): SnapIndex =
            // Native point features are optional; segment snapping must still be attached.
            if (source == null && (!file.isFile || file.length() == 0L)) SnapIndex(ByteBuffer.allocate(0), 12, packed)
            else
                (source ?: SceneInput()).reader(file).use { f ->
                    if (f.length() == 0L) return SnapIndex(ByteBuffer.allocate(0), 12, packed)
                    require(f.length() <= 48000000)
                    val bytes = f.channel.map(java.nio.channels.FileChannel.MapMode.READ_ONLY, 0, f.length())
                    val magic = if (bytes.limit() >= 4) bytes.getInt(0) else 0
                    val materials = magic == 0x58595a33 // XYZ3
                    if (magic == 0x58595a32 || materials) { // XYZ2 or XYZ3
                        require(bytes.limit() >= 12)
                        bytes.order(ByteOrder.LITTLE_ENDIAN)
                        val points = bytes.getInt(4)
                        val curves = bytes.getInt(8)
                        val curveBytes = if (materials) 92L else 88L
                        require(points >= 0 && curves >= 0 &&
                            12L + points * 20L + curves * curveBytes == bytes.limit().toLong())
                        val end = 12 + points * 20
                        bytes.position(12)
                        val xyz = bytes.slice().order(ByteOrder.LITTLE_ENDIAN)
                        xyz.limit(points * 20)
                        bytes.position(end)
                        return SnapIndex(xyz, 20, packed, materials).also {
                            if (curves > 0) {
                                val ellipses = bytes.slice().order(ByteOrder.LITTLE_ENDIAN)
                                ellipses.limit(curves * 88)
                                bytes.position(end + curves * 88)
                                it.curves = CurveSnaps(ellipses, if (materials) bytes.asIntBuffer() else null)
                            }
                        }
                    }
                    val xyz = magic == 0x58595a31 // XYZ1
                    val stride = if (xyz) 20 else 12
                    if (xyz) bytes.position(4)
                    require(bytes.remaining() % stride == 0)
                    SnapIndex(bytes.slice().order(ByteOrder.nativeOrder()), stride, packed)
                }
    }
}
