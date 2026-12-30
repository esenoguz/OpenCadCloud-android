package com.opencadcloud.bench

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.hypot

data class SnapHit(
    val point: MeasurePoint, val kind: Int, val z: Double? = null,
    internal val layerVersion: Long? = null,
)

internal fun SnapHit.coordinatePoint() = point.copy(z = if (kind == 9 || kind == 11) null else z)

internal fun SnapHit.coincides(x: Double, y: Double) = hypot(point.x - x, point.y - y) <= 1e-12

internal fun SnapHit.consistentHeight(other: Double?) =
    if (z == null || (other != null && kotlin.math.abs(z - other) <= 1e-8)) this else copy(z = null)

internal object SnapGridValidation {
    internal val native by lazy {
        try {
            System.loadLibrary("cgretained")
            true
        } catch (_: UnsatisfiedLinkError) {
            false
        }
    }

    external fun validAttributes(data: ByteBuffer, offset: Int, points: Int, entries: Int): Boolean

    private external fun checkMapped(ids: java.nio.IntBuffer, count: Int): Boolean

    private external fun gridMapped(
        data: ByteBuffer, count: Int, stride: Int, offsets: IntArray, ids: IntArray, bounds: FloatArray,
    ): Boolean

    fun build(data: ByteBuffer, count: Int, stride: Int, offsets: IntArray, ids: IntArray, bounds: FloatArray): Boolean =
        count >= 16384 && data.isDirect && data.order() == ByteOrder.LITTLE_ENDIAN &&
            data.position() == 0 && native && gridMapped(data, count, stride, offsets, ids, bounds)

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

/** The coordinate plane stays mapped. No expanded point array is needed. */
private class SnapAttributes(val bytes: ByteBuffer, val points: Int, val curves: Int, materials: Boolean, val prefix: Boolean) {
    val entries = bytes.getInt(12).also { require(it in 1..minOf(65536, points)) }
    private val width = if (entries <= 256) 1 else 2
    private val payload = 16 + ((points + 31) / 32) * 4
    private val ids = if (!prefix) 16 + points * 16 else {
        require(payload <= bytes.limit())
        var length = 0
        for (i in 0 until points step 32) {
            val page = bytes.getInt(16 + (i / 32) * 4)
            val code = page ushr 25
            require(code <= 80 && (page and 0x1ffffff) * 4 == length)
            val size = (minOf(32, points - i) - 1) * (code / 9 + code % 9)
            length += 16 + ((size + 3) and -4)
        }
        (payload + length).also { require(it <= 16 + points * 16) }
    }

    // Load the low bytes from an eight-byte window ending at the suffix.
    // Even the first suffix has a complete 16-byte anchor before it.
    fun bits(i: Int, axis: Int): Long {
        val page = bytes.getInt(16 + (i / 32) * 4)
        val code = page ushr 25
        val x = code / 9
        val y = code % 9
        val width = if (axis == 0) x else y
        val base = payload + (page and 0x1ffffff) * 4
        val anchor = bytes.getLong(base + axis * 8)
        val j = i % 32
        if (j == 0 || width == 0) return anchor
        val end = base + 16 + (j - 1) * (x + y) + x + axis * y
        val shift = 64 - width * 8
        return (anchor and (-1L ushr shift).inv()) or (bytes.getLong(end - 8) ushr shift)
    }
    private val table = ids + ((points * width + 3) and -4)
    val end = table + entries * 12

    init {
        require(end.toLong() + curves * (if (materials) 92L else 88L) == bytes.limit().toLong())
        require(end <= 12 + points * 28)
        if (entries != 256 && entries != 65536) {
            if (bytes.isDirect && SnapGridValidation.native)
                require(SnapGridValidation.validAttributes(bytes, ids, points, entries))
            else for (i in 0 until points) require(id(i) < entries)
        }
    }

    private fun id(i: Int): Int =
        if (width == 1) bytes.get(ids + i).toInt() and 255
        else bytes.getShort(ids + 2 * i).toInt() and 65535

    fun address(offset: Int): Int = table + id(offset / 16) * 12
}

/** Sorted native entity features, not artificial arc tessellation vertices. */
class SnapIndex private constructor(
    private val data: ByteBuffer, private val stride: Int, packed: ByteBuffer?,
    private val materialPoints: Boolean = false,
    private val precise: ByteBuffer? = null,
    private val attributes: SnapAttributes? = null,
) {
    constructor(data: ByteBuffer, stride: Int = 12) : this(data, stride, null)

    internal val gridHit: Boolean
    private var curves: CurveSnaps? = null
    private var segments: SegmentSpatialIndex? = null
    private var current: RenderScene? = null
    private val layerVersion get() = current?.gpuLayers?.version

    // XYZ3 stores (material + 1) above the three feature bits. A zero prefix
    // is independent of the palette. Older files store the full kind directly.
    private fun rawKind(offset: Int) =
        attributes?.let { it.bytes.getInt(it.address(offset)) } ?: data.getInt(offset + kindOffset)

    private fun heightBits(offset: Int) =
        attributes?.let { it.bytes.getLong(it.address(offset) + 4) } ?: data.getLong(offset + heightOffset)

    private fun elevation(offset: Int) = Double.fromBits(heightBits(offset))

    // Compare decoded data to XYZ6/7 captures on demand, outside the opening path.
    internal fun decodedSnapChecksum(): Long? {
        if (BuildConfig.PRODUCTION) return null
        val a = attributes ?: return null
        val crc = java.util.zip.CRC32()
        val batch = ByteBuffer.allocate(28 * 1024).order(ByteOrder.LITTLE_ENDIAN)
        fun flush() {
            crc.update(batch.array(), 0, batch.position())
            batch.clear()
        }
        batch.put(if (materialPoints) "XYZ7".toByteArray() else "XYZ6".toByteArray())
        batch.putInt(count).putInt(a.curves)
        flush()
        for (i in 0 until count) {
            val offset = i * stride
            batch.putLong(xyBits(offset, 0)).putLong(xyBits(offset, 1))
            batch.putInt(rawKind(offset)).putLong(heightBits(offset))
            if (!batch.hasRemaining()) flush()
        }
        flush()
        val tail = a.bytes.duplicate()
        tail.position(a.end)
        crc.update(tail)
        return crc.value
    }

    private fun pointKind(offset: Int): Int {
        val packed = rawKind(offset)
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
        val restored = restoreTree(scene, packed)
        segments = restored ?: SegmentSpatialIndex(scene)
        current = scene
        return restored != null
    }

    internal fun writeTree(out: java.io.DataOutputStream): Boolean {
        val bytes = GRID_PREFIX_BYTES + 4L * count
        if (bytes > MAX_GRID_BYTES) return false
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
        return segments?.write(out) == true
    }

    private fun restoreGrid(input: ByteBuffer): Boolean {
        val bytes = GRID_PREFIX_BYTES + 4L * count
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

    // XYZ6–9 store double XY. Grid cells still use the same rounded
    // coordinates as rendered line endpoints. Only final picks use exact XY.
    private val inlineXY = stride == 28 || attributes != null
    private val kindOffset = if (inlineXY) 16 else 8
    private val heightOffset = kindOffset + 4
    private fun xyBits(offset: Int, axis: Int): Long =
        if (attributes?.prefix == true) attributes.bits(offset / 16, axis)
        else data.getLong(offset + axis * 8)

    private fun gridValue(offset: Int, axis: Int): Float =
        if (inlineXY) Double.fromBits(xyBits(offset, axis)).toFloat() else data.getFloat(offset + axis * 4)

    private val count = attributes?.points ?: (data.limit() / stride)
    private val grid = GRID_SIZE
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
            val ids = IntArray(count)
            val bounds = FloatArray(4)
            if (SnapGridValidation.build(data, count, if (attributes?.prefix == true) -16 else stride, offsets, ids, bounds)) {
                minX = bounds[0]
                minY = bounds[1]
                width = bounds[2]
                height = bounds[3]
            } else {
                offsets.fill(0)
                buildGrid(ids)
            }
            order = java.nio.IntBuffer.wrap(ids)
        }
    }

    private fun buildGrid(ids: IntArray) {
        var maxX = Float.NEGATIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        for (i in 0 until count) {
            val x = gridValue(i * stride, 0)
            val y = gridValue(i * stride, 1)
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
                cellY(gridValue(i * stride, 1).toDouble()) * grid +
                    cellX(gridValue(i * stride, 0).toDouble())
            offsets[cell + 1]++
        }
        for (i in 1 until offsets.size) offsets[i] += offsets[i - 1]
        val cursor = offsets.copyOf()
        for (i in 0 until count) {
            val cell =
                cellY(gridValue(i * stride, 1).toDouble()) * grid +
                    cellX(gridValue(i * stride, 0).toDouble())
            ids[cursor[cell]++] = i
        }
    }

    // Distant geometry can collapse a whole building into one coarse cell.
    // Refine only crowded cells and keep the original indices and exact XYZ.
    // Quantile cuts avoid a second collapse when a cell itself contains outliers.
    private inner class Subgrid(val first: Int, private val size: Int) {
        val side = Integer.highestOneBit(kotlin.math.sqrt(size / 8.0).toInt()).coerceIn(16, 512)
        val heads = IntArray(side * side) { -1 }
        val next = IntArray(size)

        private fun cuts(axis: Int): DoubleArray {
            val samples = minOf(size, 8192)
            val sample = DoubleArray(samples) { i ->
                coordinate(order[first + (i.toLong() * size / samples).toInt()], axis)
            }
            sample.sort()
            return DoubleArray(side - 1) { sample[(it + 1) * sample.size / side] }
        }

        private val xs = cuts(0)
        private val ys = cuts(1)
        private fun bucket(cuts: DoubleArray, value: Double): Int {
            var lo = 0
            var hi = cuts.size
            while (lo < hi) {
                val mid = (lo + hi) ushr 1
                if (cuts[mid] < value) lo = mid + 1 else hi = mid
            }
            return lo
        }
        fun x(value: Double) = bucket(xs, value)
        fun y(value: Double) = bucket(ys, value)

        init {
            for (j in size - 1 downTo 0) {
                val i = order[first + j]
                val bin = y(coordinate(i, 1)) * side + x(coordinate(i, 0))
                next[j] = heads[bin]
                heads[bin] = j
            }
        }
    }

    @Volatile private var subgrids: Map<Int, Subgrid>? = null

    // Never wait for refinement on the UI thread. Until publication the normal
    // scan remains authoritative. No cached visibility or elevation decisions.
    @Synchronized internal fun refineDenseCells() {
        if (subgrids != null) return
        val heap = Runtime.getRuntime()
        val free = heap.maxMemory() - (heap.totalMemory() - heap.freeMemory())
        if (free < 5L * count + (16L shl 20)) return
        val result = mutableMapOf<Int, Subgrid>()
        for (cell in 0 until offsets.lastIndex) {
            val size = offsets[cell + 1] - offsets[cell]
            if (size >= 4096) result[cell] = Subgrid(offsets[cell], size)
        }
        subgrids = result
    }

    private inline fun visitNearby(cell: Int, x: Double, y: Double, radius: Double, visit: (Int) -> Unit) {
        val sub = subgrids?.get(cell)
        if (sub == null) {
            for (j in offsets[cell] until offsets[cell + 1]) visit(order[j])
            return
        }
        val left = sub.x(Math.nextDown(x - radius))
        val right = sub.x(Math.nextUp(x + radius))
        for (row in sub.y(Math.nextDown(y - radius))..sub.y(Math.nextUp(y + radius))) {
            for (column in left..right) {
                var j = sub.heads[row * sub.side + column]
                while (j >= 0) {
                    visit(order[sub.first + j])
                    j = sub.next[j]
                }
            }
        }
    }

    private fun coordinate(index: Int, axis: Int): Double =
        if (inlineXY) Double.fromBits(xyBits(index * stride, axis))
        else precise?.getDouble(index * 16 + axis * 8) ?: data.getFloat(index * stride + axis * 4).toDouble()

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
        var tied = false
        // Grid membership is based on float XY even when the final hit uses doubles.
        fun lower(v: Double) = if (!inlineXY && precise == null) v else minOf(v, v.toFloat().toDouble())
        fun upper(v: Double) = if (!inlineXY && precise == null) v else maxOf(v, v.toFloat().toDouble())
        for (y in cellY(lower(p.y - radius))..cellY(upper(p.y + radius))) for (x in
            cellX(lower(p.x - radius))..cellX(upper(p.x + radius))) {
            val cell = y * grid + x
            visitNearby(cell, p.x, p.y, radius) { i ->
                val kind = pointKind(i * stride)
                if (!options.accepts(kind)) return@visitNearby
                val dx = coordinate(i, 0) - p.x
                val dy = coordinate(i, 1) - p.y
                val distance = dx * dx + dy * dy
                if (distance == best && selected >= 0) tied = true
                if (distance < best || (distance == best && i > selected)) {
                    if (distance < best) tied = false
                    best = distance
                    selected = i
                    selectedKind = kind
                }
            }
        }
        if (selected < 0) return null
        val point = MeasurePoint(coordinate(selected, 0), coordinate(selected, 1))
        val z = if (stride == 20 || inlineXY) elevation(selected * stride).takeIf { it.isFinite() } else null
        if (tied && z != null) {
            // Only the winning XY can have an ambiguous elevation. Other locations
            // at the same distance may have been visited in any grid order.
            val cell = cellY(gridValue(selected * stride, 1).toDouble()) * grid +
                cellX(gridValue(selected * stride, 0).toDouble())
            visitNearby(cell, point.x, point.y, 0.0) { i ->
                if (i != selected && options.accepts(pointKind(i * stride)) &&
                    coordinate(i, 0) == point.x && coordinate(i, 1) == point.y &&
                    elevation(i * stride) != z
                ) {
                    return SnapHit(point, selectedKind, null, layerVersion = layerVersion)
                }
            }
        }
        return SnapHit(point, selectedKind, z, layerVersion)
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
        if (curve != null && curve.kind != 5 && curve.kind != 8) return curve
        var parallelHit: SnapHit? = null
        var parallelDistance = radius * radius
        if (anchor != null && (SnapMode.PERPENDICULAR in options || SnapMode.PARALLEL in options)) {
            var hit = curve?.takeIf { it.kind == 8 }
            var best = hit?.point?.let { (it.x - p.x) * (it.x - p.x) + (it.y - p.y) * (it.y - p.y) } ?: (radius * radius)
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
                    if (hypot(q.x - anchor.x, q.y - anchor.y) <= 1e-12) return
                    val previous = hit
                    val same = previous != null && previous.coincides(q.x, q.y)
                    if (distance < best) {
                        best = distance
                        val next = SnapHit(q, 8, segmentHeight(segment, fraction), layerVersion)
                        hit = if (same) next.consistentHeight(previous?.z) else next
                    } else if (same && distance < radius * radius && previous?.z != null) {
                        hit = previous.consistentHeight(segmentHeight(segment, fraction))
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
                    hypot(line.point.x - p.x, line.point.y - p.y) + radius * .001)) {
                return if (line != null && curve.coincides(line.point.x, line.point.y))
                    curve.consistentHeight(line.z) else curve
            }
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
        limit: Int = 96,
    ): List<DoubleArray> {
        val candidates = segments?.query(p, r, limit = limit, modelOnly = modelOnly).orEmpty()
        if (candidates.isEmpty() || (!inlineXY && precise == null)) return candidates
        // Share the same worst-case scan budget across the edges actually in
        // the aperture. A single line may sit in a dense point grid cell.
        val cellBudget = 128 * limit / candidates.size
        // The renderer queries float line vertices. Reconstruct a straight edge
        // only when both visible endpoints are unambiguous and its original
        // midpoint agrees. Clipped edges and curve chords stay as rendered.
        for (s in candidates) {
            if (s[4] != 0.0) continue
            val start = originalEndpoint(s[0], s[1], cellBudget = cellBudget) ?: continue
            val end = originalEndpoint(s[2], s[3], cellBudget = cellBudget) ?: continue
            val x = (start.x + end.x) / 2
            val y = (start.y + end.y) / 2
            val middle = originalEndpoint(x.toFloat().toDouble(), y.toFloat().toDouble(),
                kind = 1, cellBudget = cellBudget) ?: continue
            if (hypot(middle.x - x, middle.y - y) > 1e-13) continue
            s[0] = start.x
            s[1] = start.y
            s[2] = end.x
            s[3] = end.y
        }
        return candidates
    }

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
            val same = hit?.coincides(q.x, q.y) == true
            if (d < best) {
                best = d
                val next = SnapHit(q, 5, segmentHeight(s, t), layerVersion)
                hit = if (same) next.consistentHeight(hit?.z) else next
            } else if (same && d < radius * radius && hit?.z != null) {
                hit = hit.consistentHeight(segmentHeight(s, t))
            }
        }
        return hit
    }

    private fun intersection(p: MeasurePoint, r: Double, options: SnapOptions? = null): SnapHit? {
        val local = localSegments(p, r)
        val initial = crossing(p, r, local, options)
        // A truncated list of parallel lines may hide the first transverse edge.
        if (initial != null || local.size < 96) return initial
        val wider = localSegments(p, r, limit = 256)
        return crossing(p, r, wider, options)
    }

    private fun endpointHeight(x: Double, y: Double): Double? {
        if ((!inlineXY && stride != 20) || count == 0) return null
        val tolerance = 4.0 * maxOf(Math.ulp(x.toFloat()), Math.ulp(y.toFloat()), 1e-10f)
        var height: Double? = null
        // Rendering stores XY as floats. If several 3D endpoints collapse into
        // the same precision window, their order cannot identify the segment.
        for (row in cellY(y - tolerance)..cellY(y + tolerance)) {
            for (column in cellX(x - tolerance)..cellX(x + tolerance)) {
                val cell = row * grid + column
                visitNearby(cell, x, y, tolerance) { i ->
                    val offset = i * stride
                    // Stored kind 5 supplies only the height of a clipped straight edge.
                    val kind = pointKind(offset)
                    if (kind != 0 && kind != 5) return@visitNearby
                    val dx = coordinate(i, 0) - x
                    val dy = coordinate(i, 1) - y
                    if (dx * dx + dy * dy > tolerance * tolerance) return@visitNearby
                    val value = elevation(offset)
                    if (!value.isFinite() || (height != null && height != value)) return null
                    height = value
                }
            }
        }
        return height
    }

    // An exact endpoint needs no information from the opposite end. Only an
    // interior projection requires two unambiguous elevations.
    private fun heightAt(start: Double?, end: Double?, fraction: Double): Double? = when {
        fraction == 0.0 -> start
        fraction == 1.0 -> end
        start == null || end == null -> null
        else -> (start + fraction * (end - start)).takeIf { it.isFinite() }
    }

    private fun segmentHeight(segment: DoubleArray, fraction: Double): Double? = heightAt(
        if (fraction == 1.0) null else endpointHeight(segment[0], segment[1]),
        if (fraction == 0.0) null else endpointHeight(segment[2], segment[3]),
        fraction,
    )

    // A float XY must identify exactly one visible feature of the requested
    // kind. Keep the per-segment lookup bounded in densely populated cells.
    // A distant, isolated LINE may share a clamped cell with many unrelated
    // points outside the sampled bounds. Allow a larger but bounded scan there.
    private fun precisionLimit(x: Double, y: Double): Int =
        if (count >= 65536 && (x < minX || x - minX > width || y < minY || y - minY > height))
            32768 else 128

    private fun originalEndpoint(
        x: Double, y: Double, kind: Int = 0, cellBudget: Int = Int.MAX_VALUE,
    ): MeasurePoint? {
        if (!inlineXY && precise == null || count == 0) return null
        val cell = cellY(y) * grid + cellX(x)
        if (offsets[cell + 1] - offsets[cell] > maxOf(cellBudget, precisionLimit(x, y))) return null
        var point: MeasurePoint? = null
        for (j in offsets[cell] until offsets[cell + 1]) {
            val index = order[j]
            val offset = index * stride
            if (pointKind(offset) != kind || gridValue(offset, 0).toDouble() != x ||
                gridValue(offset, 1).toDouble() != y) continue
            val candidate = MeasurePoint(coordinate(index, 0), coordinate(index, 1))
            if (!candidate.x.isFinite() || !candidate.y.isFinite() ||
                candidate.x.toFloat().toDouble() != x || candidate.y.toFloat().toDouble() != y ||
                (point != null && point != candidate)) return null
            point = candidate
        }
        return point
    }

    private fun hasLineMidpoint(s: DoubleArray): Boolean {
        val x = (s[0] + s[2]) * .5
        val y = (s[1] + s[3]) * .5
        val radius = 2e-7
        val cell = cellY(y) * grid + cellX(x)
        if (offsets[cell + 1] - offsets[cell] > precisionLimit(x, y)) return false
        for (j in offsets[cell] until offsets[cell + 1]) {
            val index = order[j]
            if (pointKind(index * stride) == 1 &&
                hypot(coordinate(index, 0) - x, coordinate(index, 1) - y) <= radius) return true
        }
        return false
    }

    internal fun crossing(
        p: MeasurePoint, r: Double, segments: List<DoubleArray>, options: SnapOptions?,
    ): SnapHit? {
        val apparent = options == null || SnapMode.APPARENT_INTERSECTION in options
        val real = options != null && SnapMode.INTERSECTION in options
        val heights = arrayOfNulls<Pair<Double?, Double?>>(segments.size)
        fun elevation(index: Int, fraction: Double): Double? {
            val s = segments[index]
            val ends = heights[index] ?: run {
                val start = endpointHeight(s[0], s[1])
                val end = endpointHeight(s[2], s[3])
                (start to end).also { heights[index] = it }
            }
            return heightAt(ends.first, ends.second, fraction)
        }
        var best = r * r
        var hit: SnapHit? = null
        var rawX = Double.NaN
        var rawY = Double.NaN
        fun sameLocation(x: Double, y: Double) =
            kotlin.math.abs(x - rawX) <= 1e-12 && kotlin.math.abs(y - rawY) <= 1e-12
        fun offer(x: Double, y: Double, d: Double, z: Double?, endpoint: MeasurePoint? = null) {
            if (!d.isFinite() || d >= r * r || (z == null && !apparent)) return
            val previous = hit
            if (previous != null && sameLocation(x, y)) {
                // A projected crossing cannot mask a physical intersection. Two
                // real floors at the same XY give a valid location but no unique Z.
                if (z == null) return
                if (previous.kind == 4) {
                    hit = previous.consistentHeight(z)
                    return
                }
            } else if (d >= best) return
            best = d
            rawX = x
            rawY = y
            val kind = if (z != null || options == null) 4 else 11
            hit = SnapHit(endpoint ?: MeasurePoint(x, y), kind, z, layerVersion)
        }
        fun analytic(x: Double, y: Double, za: Double, zb: Double?) {
            val d = (x - p.x) * (x - p.x) + (y - p.y) * (y - p.y)
            val sameHeight = real && zb != null && kotlin.math.abs(za - zb) <= 1e-8
            offer(x, y, d, if (sameHeight) za else null)
        }

        val nearby = curves?.crossingCandidates(p, r, current?.gpuLayers).orEmpty()
        // A display chord can carry ordinary line ink on older or weighted
        // scenes. Match both samples, retaining independent straight entities
        // whose own midpoint was recorded at the same position.
        val owners = if (nearby.isEmpty()) null else Array<SnapEllipse?>(segments.size) { i ->
            val s = segments[i]
            if (s[4] == 1.0) return@Array null
            val owner = nearby.firstOrNull {
                it.containsSample(s[0], s[1]) && it.containsSample(s[2], s[3])
            } ?: return@Array null
            if (s[4] == 0.0 && hasLineMidpoint(s)) null else owner
        }
        var workspace: RootIntervals? = null
        val offerCurve = ::analytic
        for ((k, curve) in nearby.withIndex()) {
            // All remaining pairs include a curve at least this far from the pointer.
            if (curve.apertureLowerBound * curve.apertureLowerBound > best) break
            for ((i, segment) in segments.withIndex()) {
                if (segment[4] == 2.0 || owners?.get(i) != null) continue
                curve.intersectLine(segment) { x, y, z, fraction ->
                    analytic(x, y, z, if (real && segment[4] == 0.0) elevation(i, fraction) else null)
                }
            }
            for (j in 0 until k) {
                val other = nearby[j]
                if (curve.isCircle() && other.isCircle()) curve.intersectCircle(other, offerCurve)
                else {
                    val roots = workspace ?: RootIntervals().also { workspace = it }
                    curve.intersectEllipse(other, roots, offerCurve)
                }
            }
        }
        for (i in segments.indices) for (j in i + 1 until segments.size) {
            val a = segments[i]
            val b = segments[j]
            if (a[4] == 1.0 && b[4] == 1.0) continue
            // Never let a chord approximation outrank the analytic solution
            // or resurrect a rejected crossing outside the arc or Z range.
            if (owners != null) {
                val left = owners[i]
                val right = owners[j]
                if (left != null && right != null) continue
                if ((left != null && b[4] != 2.0) || (right != null && a[4] != 2.0)) continue
            }
            // A joint between consecutive samples on a curve is not a crossing.
            // Retain interior intersections and independently drawn straight edges.
            if (a[4] == 2.0 && b[4] == 2.0 &&
                ((a[2] == b[0] && a[3] == b[1]) || (b[2] == a[0] && b[3] == a[1]))) continue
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
            if (d < best || (real && sameLocation(x, y))) {
                val za = if (real) elevation(i, t) else null
                val zb = if (real) elevation(j, u) else null
                val z = if (za != null && zb != null && kotlin.math.abs(za - zb) <= 1e-8)
                    (za + zb) * .5 else null
                if (z == null && (!apparent || d >= best)) continue
                val end = when {
                    sameLocation(x, y) && hit?.kind == 4 -> null
                    t == 0.0 -> originalEndpoint(a[0], a[1])
                    t == 1.0 -> originalEndpoint(a[2], a[3])
                    u == 0.0 -> originalEndpoint(b[0], b[1])
                    u == 1.0 -> originalEndpoint(b[2], b[3])
                    else -> null
                }
                offer(x, y, d, z, end)
            }
        }
        return hit
    }

    companion object {
        // Point IDs stay mapped read-only. Keep the heap-backed segment tree
        // under its own limit even when all XYZ7 points are present.
        private const val MAX_INLINE_POINTS = 6_065_536
        private const val GRID_SIZE = 128
        private const val GRID_PREFIX_BYTES = 24L + 4L * (GRID_SIZE * GRID_SIZE + 1)
        private const val MAX_GRID_BYTES = GRID_PREFIX_BYTES + 4L * MAX_INLINE_POINTS
        internal const val MAX_INDEX_BYTES = MAX_GRID_BYTES + SegmentSpatialIndex.MAX_BYTES
        private const val GRID_MAGIC = 0x47524432 // GRD2: adaptive bounds on dense drawings

        private fun restoreTree(scene: RenderScene, packed: ByteBuffer?): SegmentSpatialIndex? {
            if (packed == null || !packed.hasRemaining() || packed.remaining() > SegmentSpatialIndex.MAX_BYTES) {
                return null
            }
            return try {
                SegmentSpatialIndex(scene, packed)
            } catch (_: IllegalArgumentException) {
                null
            } catch (_: java.nio.BufferUnderflowException) {
                null
            } catch (_: IndexOutOfBoundsException) {
                null
            }
        }

        // GRD2 has a fixed cell table followed by one ID per point. Give the
        // tree reader its own cursor. Only a verified grid can authorize reuse.
        private fun treeSection(packed: ByteBuffer): ByteBuffer? {
            if (packed.remaining() < GRID_PREFIX_BYTES || packed.getInt(packed.position()) != GRID_MAGIC) return null
            val count = packed.getInt(packed.position() + 4)
            if (count !in 0..MAX_INLINE_POINTS) return null
            val bytes = GRID_PREFIX_BYTES + count * 4L
            if (bytes >= packed.remaining()) return null
            return packed.duplicate().order(packed.order()).apply { position(position() + bytes.toInt()) }
        }

        internal fun buildParallel(
            file: File,
            source: SceneInput?,
            scene: RenderScene,
            executor: java.util.concurrent.Executor,
            packed: ByteBuffer? = null,
            beforeTree: () -> Unit = {},
            treeReady: (Boolean) -> Unit = {},
        ): SnapIndex {
            val section = packed?.let { treeSection(it) }
            val grid = java.util.concurrent.CompletableFuture.supplyAsync({ read(file, packed, source) }, executor)
            val restored: Boolean
            val tree = try {
                beforeTree()
                val cached = restoreTree(scene, section)
                restored = cached != null
                (cached ?: SegmentSpatialIndex(scene)).also { treeReady(restored) }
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
            if (restored && !index.gridHit) {
                index.geometry = scene
                treeReady(false)
            } else {
                index.segments = tree
                index.current = scene
            }
            return index
        }

        fun read(file: File, packed: ByteBuffer? = null, source: SceneInput? = null): SnapIndex =
            // Native point features are optional; segment snapping must still be attached.
            if (source == null && (!file.isFile || file.length() == 0L)) SnapIndex(ByteBuffer.allocate(0), 12, packed)
            else
                (source ?: SceneInput()).reader(file).use { f ->
                    if (f.length() == 0L) return SnapIndex(ByteBuffer.allocate(0), 12, packed)
                    // The XYZ4/5 precision appendix adds 16 bytes per retained point.
                    val maxPoints = 2_065_536
                    val recordBudget = 48_000_000L
                    // High-memory block views can retain up to 40 MiB of ordered
                    // curves. Point quotas and double precision stay unchanged.
                    val extendedBudget = 80_000_000L
                    require(f.length() <= 208_000_000L)
                    val bytes = f.channel.map(java.nio.channels.FileChannel.MapMode.READ_ONLY, 0, f.length())
                    val magic = if (bytes.limit() >= 4) bytes.getInt(0) else 0
                    val prefix = magic == 0x58595a41 || magic == 0x58595a42
                    val indexed = prefix || magic == 0x58595a38 || magic == 0x58595a39
                    val inline = indexed || magic == 0x58595a36 || magic == 0x58595a37
                    val materials = magic == 0x58595a42 || magic == 0x58595a39 || magic == 0x58595a33 || magic == 0x58595a35 || magic == 0x58595a37
                    val doubles = magic == 0x58595a34 || magic == 0x58595a35
                    if (!doubles && !inline) require(f.length() <= recordBudget)
                    if (magic == 0x58595a32 || materials || doubles || inline) {
                        val pointSize = if (inline) 28 else if (doubles) 36 else 20
                        require(bytes.limit() >= 12)
                        bytes.order(ByteOrder.LITTLE_ENDIAN)
                        val points = bytes.getInt(4)
                        val curves = bytes.getInt(8)
                        val curveBytes = if (materials) 92L else 88L
                        require(points >= 0 && curves >= 0)
                        if (!indexed) require(12L + points * pointSize.toLong() + curves * curveBytes == bytes.limit().toLong())
                        if (inline) {
                            require(points <= MAX_INLINE_POINTS && curves <= 404_000)
                        } else {
                            require(!doubles || points <= maxPoints)
                            val records = 12L + points * 20L + curves * curveBytes
                            require(records <= recordBudget ||
                                (doubles && curves <= 404_000 && records <= extendedBudget))
                        }
                        val attributes = if (indexed) {
                            require(bytes.limit() >= 16)
                            SnapAttributes(bytes, points, curves, materials, prefix)
                        } else null
                        val end = attributes?.end ?: (12 + points * pointSize)
                        bytes.position(if (indexed) 16 else 12)
                        val xyz = bytes.slice().order(ByteOrder.LITTLE_ENDIAN)
                        val stride = if (indexed) 16 else if (inline) 28 else 20
                        if (!prefix) xyz.limit(points * stride)
                        val precise = if (doubles) {
                            bytes.position(12 + points * 20)
                            bytes.slice().order(ByteOrder.LITTLE_ENDIAN).apply { limit(points * 16) }
                        } else null
                        bytes.position(end)
                        return SnapIndex(xyz, stride, packed, materials, precise, attributes).also {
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
