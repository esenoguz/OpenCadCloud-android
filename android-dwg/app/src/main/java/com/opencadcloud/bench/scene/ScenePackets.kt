package com.opencadcloud.bench

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Immutable, painter-ordered packets. No geometry is simplified or discarded. */
internal class ScenePackets(
    val scene: RenderScene,
    fillBarriers: Set<Int> = emptySet(),
    private val splitPlacements: Boolean = true,
    cancelled: () -> Boolean = { false },
) {
    private val sourceFillBarriers = (fillBarriers + scene.imageFillBoundaries.orEmpty()).toSortedSet()
    sealed class OrderedCommand {
        data class Vector(val packet: Packet) : OrderedCommand()
        data class Image(val index: Int) : OrderedCommand()
    }
    data class Packet(
        val data: ByteBuffer,
        val first: Int,
        val count: Int,
        val stride: Int,
        val triangles: Boolean,
        val source: Int,
        val matrix: FloatArray,
        val bounds: FrameCoverage,
        val palette: FloatArray? = null,
        val transforms: ByteBuffer? = null,
        val instances: Int = 0,
        val instanceOffset: Int = 0,
        val fillOrderSegment: Int = 0,
        val screenMarker: Boolean = false,
    )

    companion object {
        const val PALETTE_SIZE = 64
        const val BATCH_BYTES = 16 * 1024 * 1024
        const val MAX_VERTICES = 8190 // divisible by both 2 and 3; bounds one submission
        val IDENTITY = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)

        fun bounds(t: RenderTile, m: FloatArray): FrameCoverage {
            if (m === IDENTITY) return FrameCoverage(t.minX, t.minY, t.maxX, t.maxY)
            var l = Float.POSITIVE_INFINITY
            var b = l
            var r = -l
            var top = r
            for (x in floatArrayOf(t.minX, t.maxX)) for (y in floatArrayOf(t.minY, t.maxY)) {
                val px = m[0] * x + m[3] * y + m[6]
                val py = m[1] * x + m[4] * y + m[7]
                l = minOf(l, px)
                b = minOf(b, py)
                r = maxOf(r, px)
                top = maxOf(top, py)
            }
            return FrameCoverage(l, b, r, top)
        }
    }

    val fills: List<Packet>
    val lines: List<List<Packet>>
    var batchBytes = 0
        private set

    var batchedCommands = 0
        private set

    private val instanceBases = HashMap<Int, Int>()
    private val instanceData: ByteBuffer

    init {
        // Root lines and block transforms are immutable before fill batching.
        // Join even on cancellation so no worker outlives the mapped scene.
        fun prepareStrokes() = scene.levels.map { linePackets(it) } to buildTransforms()
        val overlap = scene.fillCommands.size >= 8192 &&
            Runtime.getRuntime().availableProcessors() >= 6
        val pending = if (overlap) java.util.concurrent.CompletableFuture.supplyAsync { prepareStrokes() } else null
        fills = try {
            prepareFills(cancelled)
        } finally {
            pending?.join()
        }
        val ready = pending?.join() ?: prepareStrokes()
        lines = ready.first
        instanceData = ready.second
    }

    private fun prepareFills(cancelled: () -> Boolean): List<Packet> {
        val barriers = sourceFillBarriers
        require(barriers.all { it in 0..scene.fillCommands.size }) { "Invalid source fill boundary" }
        // Reordering may operate within a segment, never across a raster insertion.
        val commands = if (barriers.isEmpty()) scene.renderFillCommands else buildList {
            var start = 0
            for (end in (barriers + scene.fillCommands.size).sorted()) {
                addAll(FillBatchOrder.reorder(scene.fillCommands.subList(start, end), scene.blocks))
                start = end
            }
        }
        val output = ArrayList<Packet>()
        fun meshAt(index: Int): Int {
            val instance = commands.getOrNull(index)?.instance ?: return -1
            return if (instance < 0) -1 else scene.blocks.placements[instance].mesh
        }

        // Consecutive copies use one mesh and a transform stream. Charging their vertices
        // here would crowd out distinct labels that actually need palette storage.
        // The write-side limit still applies if the transform stream fills up.
        val costs = java.util.TreeMap<Int, Long>()
        for (index in commands.indices) {
            val mesh = meshAt(index)
            if (mesh < 0) continue
            if (index !in barriers && meshAt(index - 1) == mesh) continue
            if (index + 1 !in barriers && meshAt(index + 1) == mesh) continue
            val vertices = scene.blocks.fillCount(mesh)
            if (vertices in 1..1536) {
                costs[vertices] = (costs[vertices] ?: 0L) + vertices * 16L
            }
        }
        var plannedBytes = 0L
        var paletteVertexLimit = 0
        for ((n, bytes) in costs) {
            if (plannedBytes + bytes > BATCH_BYTES) break
            plannedBytes += bytes
            paletteVertexLimit = n
        }
        // Whole-mesh instancing keeps painter order for consecutive equal fills. Larger meshes
        // remain per-placement: transposing their vertex pages would change overlap order.
        val fillTransforms =
            ByteBuffer.allocateDirect(
                    minOf(
                            commands.count { it.instance >= 0 }.toLong() * 24,
                            (8L * 1024 * 1024 -
                                    scene.blocks.groups.values.sumOf { it.size.toLong() } * 24)
                                .coerceAtLeast(0),
                        )
                        .toInt()
                )
                .order(ByteOrder.nativeOrder())
        val repeated = ArrayList<BlockPlacement>()
        fun flushRepeated() {
            if (repeated.isEmpty()) return
            val meshId = repeated.first().mesh
            val mesh = scene.blocks.fillMeshes[meshId]
            if (repeated.size == 1) {
                val p = repeated.single()
                output.add(
                    Packet(
                        mesh,
                        0,
                        scene.blocks.fillCount(meshId),
                        12,
                        true,
                        meshId + 1,
                        p.matrix,
                        bounds(p.bounds, IDENTITY),
                    )
                )
                repeated.clear()
                return
            }
            val offset = fillTransforms.position()
            var box = bounds(repeated.first().bounds, IDENTITY)
            for (p in repeated) {
                val m = p.matrix
                fillTransforms
                    .putFloat(m[0])
                    .putFloat(m[1])
                    .putFloat(m[3])
                    .putFloat(m[4])
                    .putFloat(m[6])
                    .putFloat(m[7])
                box = box.union(bounds(p.bounds, IDENTITY))
            }
            output.add(
                Packet(
                    mesh,
                    0,
                    scene.blocks.fillCount(meshId),
                    12,
                    true,
                    meshId + 1,
                    IDENTITY,
                    box,
                    transforms = fillTransforms,
                    instances = repeated.size,
                    instanceOffset = offset,
                )
            )
            repeated.clear()
        }
        val run = ArrayList<BlockPlacement>()
        var source = -1
        var runVertices = 0
        // Reuse one bounded scratch array. Copy packed XY/ink words in bulk
        // before interleaving the palette id, preserving exact float bits.
        var scratch = IntArray(0)
        fun flush() {
            if (run.isEmpty()) return
            val vertices = runVertices
            if (run.size > 1) {
                val data = ByteBuffer.allocateDirect(vertices * 16).order(ByteOrder.nativeOrder())
                val matrices = FloatArray(PALETTE_SIZE * 9)
                if (scratch.size < vertices * 4) scratch = IntArray(vertices * 4)
                var word = 0
                var box: FrameCoverage? = null
                run.forEachIndexed { index, p ->
                    p.matrix.copyInto(matrices, index * 9)
                    val mesh = scene.blocks.fillMeshes[p.mesh]
                    val count = mesh.limit() / 12
                    val base = word
                    mesh.duplicate().order(mesh.order()).apply { position(0) }
                        .asIntBuffer().get(scratch, base, count * 3)
                    val palette = index.toFloat().toRawBits()
                    // Expand backwards so unread vertices are never overwritten.
                    for (i in count - 1 downTo 0) {
                        val src = base + i * 3
                        val dst = base + i * 4
                        scratch[dst + 3] = palette
                        scratch[dst + 2] = scratch[src + 2]
                        scratch[dst + 1] = scratch[src + 1]
                        scratch[dst] = scratch[src]
                    }
                    word += count * 4
                    val pb = bounds(p.bounds, IDENTITY)
                    box = box?.union(pb) ?: pb
                }
                data.asIntBuffer().put(scratch, 0, word)
                output.add(Packet(data, 0, vertices, 16, true, source--, IDENTITY, box!!, matrices))
                batchBytes += vertices * 16
                batchedCommands += run.size
            } else {
                val p = run.single()
                val mesh = scene.blocks.fillMeshes[p.mesh]
                output.add(
                    Packet(
                        mesh,
                        0,
                        scene.blocks.fillCount(p.mesh),
                        12,
                        true,
                        p.mesh + 1,
                        p.matrix,
                        bounds(p.bounds, IDENTITY),
                    )
                )
            }
            run.clear()
            runVertices = 0
        }
        var segmentStart = 0
        var stamped = 0
        fun stampSegment() {
            if (barriers.isEmpty()) return
            for (i in stamped until output.size) output[i] = output[i].copy(fillOrderSegment = segmentStart)
            stamped = output.size
        }
        for ((commandIndex, c) in commands.withIndex()) {
            if (cancelled()) throw InterruptedException()
            if (commandIndex in barriers) {
                flushRepeated()
                flush()
                stampSegment()
                segmentStart = commandIndex
            }
            if (c.instance < 0) {
                flushRepeated()
                flush()
                scene.fills?.let {
                    output.add(
                        Packet(
                            it,
                            c.tile.first,
                            c.tile.count,
                            scene.stride,
                            true,
                            0,
                            scene.rootMatrix,
                            bounds(c.tile, IDENTITY),
                        )
                    )
                }
            } else {
                val p = scene.blocks.placements[c.instance]
                val mesh = scene.blocks.fillMeshes[p.mesh]
                val n = scene.blocks.fillCount(p.mesh)
                if (n == 0) continue
                if (
                    // Even small consecutive copies can share one mesh and transform stream.
                    (n > paletteVertexLimit || repeated.lastOrNull()?.mesh == p.mesh ||
                        (commandIndex + 1 !in barriers && meshAt(commandIndex + 1) == p.mesh)) &&
                        n * 12 <= GpuPageLayout.WHOLE_FILL_BYTES &&
                        fillTransforms.remaining() >= (repeated.size + 1) * 24
                ) {
                    flush()
                    if (
                        repeated.isNotEmpty() &&
                            (repeated.first().mesh != p.mesh || repeated.size == 128)
                    )
                        flushRepeated()
                    repeated.add(p)
                    continue
                }
                flushRepeated()
                if (
                    n <= paletteVertexLimit &&
                        batchBytes +
                            (runVertices + n) *
                                16 <= BATCH_BYTES
                ) {
                    if (
                        run.size == PALETTE_SIZE ||
                            runVertices + n >
                                DrawRuns.PAGE_VERTICES
                    )
                        flush()
                    run.add(p)
                    runVertices += n
                } else {
                    flush()
                    output.add(
                        Packet(
                            mesh,
                            0,
                            n,
                            12,
                            true,
                            p.mesh + 1,
                            p.matrix,
                            bounds(p.bounds, IDENTITY),
                        )
                    )
                }
            }
        }
        flushRepeated()
        fillTransforms.flip()
        flush()
        stampSegment()
        return merge(output)
    }

    private fun linePackets(level: List<RenderTile>): List<Packet> {
        // All root lines share data, matrix and layout. Apply the same contiguous
        // range rule as merge() before allocating packets. Keep ordered inks apart.
        val mergeLines = scene.gpuLayers?.ordered != true
        val packets = ArrayList<Packet>(level.size)
        var first = 0
        var count = 0
        var left = 0f
        var bottom = 0f
        var right = 0f
        var top = 0f
        fun emit() {
            packets.add(
                Packet(
                    scene.vertices, first, count, scene.stride, false, 0, scene.rootMatrix,
                    FrameCoverage(left, bottom, right, top),
                )
            )
        }
        level.forEachLineTile { id, start, length, l, b, r, t ->
            if (mergeLines && id > 0 && first + count == start && count + length <= MAX_VERTICES) {
                count += length
                left = minOf(left, l)
                bottom = minOf(bottom, b)
                right = maxOf(right, r)
                top = maxOf(top, t)
            } else {
                if (id > 0) emit()
                first = start
                count = length
                left = l
                bottom = b
                right = r
                top = t
            }
        }
        if (level.isNotEmpty()) emit()
        return packets
    }

    private fun merge(input: List<Packet>): List<Packet> {
        val result = ArrayList<Packet>()
        for (p in input) {
            val old = result.lastOrNull()
            if (
                old != null &&
                    old.fillOrderSegment == p.fillOrderSegment &&
                    old.data === p.data &&
                    old.matrix === p.matrix &&
                    old.transforms == null &&
                    p.transforms == null &&
                    old.palette == null &&
                    p.palette == null &&
                    old.first + old.count == p.first &&
                    old.count + p.count <= MAX_VERTICES
            ) {
                result[result.lastIndex] =
                    old.copy(count = old.count + p.count, bounds = old.bounds.union(p.bounds))
            } else result.add(p)
        }
        return result
    }

    private val fillIndex by lazy { OrderedBoundsIndex(fills.map { it.bounds }) }
    private val lineIndices by lazy { lines.map { list -> OrderedBoundsIndex(list.map { it.bounds }) } }
    private val placementIndices by lazy {
        scene.blocks.groups.mapValues { (_, group) ->
            OrderedBoundsIndex(group.map { bounds(it.bounds, IDENTITY) })
        }
    }

    /** Lazy traversal lets the render scheduler yield between bounded packets. */
    fun orderedVisible(view: FrameCoverage, pixelsPerUnit: Float,
        imageFillBoundaries: List<Int>): Iterator<OrderedCommand> {
        require(imageFillBoundaries.size == scene.images.size && scene.images.size <= 100000)
        val boundaries = imageFillBoundaries.toList()
        require(boundaries.all { it in sourceFillBarriers }) { "Image boundary was not preserved during preparation" }
        val images = boundaries.indices.sortedWith(compareBy<Int> { boundaries[it] }.thenBy { it })
        return sequence {
            var image = 0
            for (packet in visible(view, pixelsPerUnit)) {
                while (image < images.size && (!packet.triangles ||
                        boundaries[images[image]] <= packet.fillOrderSegment)) {
                    yield(OrderedCommand.Image(images[image++]))
                }
                yield(OrderedCommand.Vector(packet))
            }
            // Images keep their order even when all associated fills are culled.
            // The image renderer performs its own bounds/tile visibility test.
            while (image < images.size) yield(OrderedCommand.Image(images[image++]))
        }.iterator()
    }

    private fun lineLevel(pixelsPerUnit: Float): Int {
        val level = RenderScene.level(pixelsPerUnit * kotlin.math.abs(scene.rootMatrix[0]))
        return if (lines.getOrNull(level).isNullOrEmpty()) 0 else level
    }

    private inline fun split(packet: Packet, emit: (Packet) -> Unit) {
        if (packet.transforms != null) {
            val size = (131040 / packet.count.coerceAtLeast(1)).coerceIn(1, 128)
            if (packet.instances in 1..size) {
                emit(packet)
                return
            }
            for (offset in 0 until packet.instances step size) {
                emit(packet.copy(
                    instances = minOf(size, packet.instances - offset),
                    instanceOffset = packet.instanceOffset + offset * 24,
                ))
            }
            return
        }
        var first = packet.first
        val end = first + packet.count
        while (first < end) {
            val count = minOf(MAX_VERTICES, end - first, DrawRuns.PAGE_VERTICES - first % DrawRuns.PAGE_VERTICES)
            emit(if (count == packet.count) packet else packet.copy(first = first, count = count))
            first += count
        }
    }

    /** Lazy traversal lets the render scheduler yield between bounded packets. */
    fun visible(view: FrameCoverage, pixelsPerUnit: Float): Iterator<Packet> =
        sequence {
            for (id in fillIndex.query(view)) split(fills[id]) { yield(it) }
            val level = lineLevel(pixelsPerUnit)
            if (level < lines.size) {
                for (id in lineIndices[level].query(view)) split(lines[level][id]) { yield(it) }
            }
            yieldAll(blockPackets(view))
        }.iterator()

    private class UploadLevel(
        private val fills: List<Packet>,
        private val lines: List<Packet>,
        private val blocks: List<Packet>,
    ) : AbstractList<Packet>(), RandomAccess {
        override val size = fills.size + lines.size + blocks.size
        override fun get(index: Int): Packet = when {
            index < fills.size -> fills[index]
            index < fills.size + lines.size -> lines[index - fills.size]
            else -> blocks[index - fills.size - lines.size]
        }
    }

    /** Vulkan uploads the same fill prefix and block suffix at each detail level. */
    fun uploadPackets(view: FrameCoverage): (Float) -> List<Packet> {
        val prefix = ArrayList<Packet>(fills.size)
        for (packet in fills) {
            if (view.intersects(packet.bounds)) split(packet) { prefix.add(it) }
        }
        val suffix = blockPackets(view, uploading = true).toList()
        return { pixelsPerUnit ->
            val strokes = lines.getOrNull(lineLevel(pixelsPerUnit)).orEmpty()
            val result = ArrayList<Packet>(strokes.size)
            for (packet in strokes) {
                if (view.intersects(packet.bounds)) split(packet) { result.add(it) }
            }
            UploadLevel(prefix, result, suffix)
        }
    }

    private fun buildTransforms(): ByteBuffer =
        ByteBuffer.allocateDirect(scene.blocks.groups.values.sumOf { it.size } * 24)
            .order(ByteOrder.nativeOrder())
            .apply {
                for ((mesh, group) in scene.blocks.groups) {
                    instanceBases[mesh] = position()
                    for (p in group) {
                        val m = p.matrix
                        putFloat(m[0])
                            .putFloat(m[1])
                            .putFloat(m[3])
                            .putFloat(m[4])
                            .putFloat(m[6])
                            .putFloat(m[7])
                    }
                }
                flip()
            }

    private val blockViews = LinkedHashMap<FrameCoverage, List<Packet>>(4, .75f, true)
    private var blockViewBytes = 0L

    private fun bytes(packets: List<Packet>): Long {
        val transforms = java.util.IdentityHashMap<ByteBuffer, Boolean>()
        var size = packets.size * 128L
        for (p in packets) p.transforms?.let {
            if (it !== instanceData && transforms.put(it, true) == null) size += it.limit()
        }
        return size
    }

    // Conservative upper bound for all three Vulkan command lists. One extra
    // packet per page boundary, at worst one placement per block page.
    private val canSplit by lazy(LazyThreadSafetyMode.NONE) {
        fun cost(list: List<Packet>) = list.sumOf { p ->
            if (p.transforms != null) p.instances.toLong()
            else 2L + p.count / MAX_VERTICES + p.count / DrawRuns.PAGE_VERTICES
        }
        val blocks = scene.blocks.groups.entries.sumOf { (id, group) ->
            val count = scene.blocks.meshes[id].limit() / 12
            group.size.toLong() * ((count + 32765) / 32766)
        }
        blocks + cost(fills) + (lines.maxOfOrNull { cost(it) } ?: 0L) < 1_000_000 / 3
    }

    private fun blockPackets(view: FrameCoverage, uploading: Boolean = false): Sequence<Packet> = sequence {
        blockViews[view]?.let {
            yieldAll(it)
            return@sequence
        }
        val result = ArrayList<Packet>()
        var size = 0L
        var retain = true
        // Spend a bounded number of extra commands on expensive line meshes.
        // Smaller placement groups allow offscreen copies to be culled.
        var extraPages = if (splitPlacements && scene.blocks.groups.isNotEmpty() && canSplit) 1024 else 0
        // Match the legacy 1024-instance / 32766-vertex page ordering exactly.
        // Split instances *inside* each page, never pages inside each instance chunk.
        for ((meshId, group) in scene.blocks.groups) {
            val mesh = scene.blocks.meshes[meshId]
            val count = mesh.limit() / 12
            if (count == 0) continue
            // A full Vulkan upload needs the original sequence, not a second
            // copy of every placement box and a spatial index for each label.
            val visible = if (uploading && group.all {
                    val b = it.bounds
                    b.minX >= view.left && b.maxX <= view.right &&
                        b.minY >= view.bottom && b.maxY <= view.top
                }) group.indices.toList()
                else placementIndices.getValue(meshId).query(view)
            // Compact only genuinely fragmented visibility. Preserve filtered instance order,
            // including the original 1024-instance windows and page-major iteration below.
            var gaps = 0
            for (i in 1 until visible.size) if (visible[i] != visible[i - 1] + 1) gaps++
            val fragmented = gaps >= 4
            val marker = group.first().flags == BlockMeshes.SCREEN_MARKER
            // Marker matrices are four endpoint offsets, not world transforms.
            // Keep them in a separate buffer so a Vulkan model table always
            // has one interpretation for every entry in each source buffer.
            if (marker) require(group.size <= 30 && group.all { it.flags == BlockMeshes.SCREEN_MARKER })
            val compact =
                if (marker || (fragmented && visible.size * 24L + size < 4L * 1024 * 1024))
                    ByteBuffer.allocateDirect(visible.size * 24)
                        .order(ByteOrder.nativeOrder())
                        .apply {
                            for (id in visible) {
                                val m = group[id].matrix
                                putFloat(m[0])
                                    .putFloat(m[1])
                                    .putFloat(m[3])
                                    .putFloat(m[4])
                                    .putFloat(m[6])
                                    .putFloat(m[7])
                            }
                            flip()
                        }
                else null
            if (compact != null) size += compact.limit()
            for (windowStart in visible.indices step 1024) {
                val window = visible.subList(windowStart, minOf(windowStart + 1024, visible.size))
                val pageSize = minOf(32766, count)
                val defaultSize = (131040 / pageSize).coerceIn(1, 128)
                val tighterSize = (16384 / pageSize).coerceIn(1, 128)
                val extra = (window.size - 1) / tighterSize * ((count + 32765) / 32766)
                val batchSize = if (extra in 1..extraPages && tighterSize < defaultSize) {
                    extraPages -= extra
                    tighterSize
                } else defaultSize
                val chunks = ArrayList<Packet>()
                var at = 0
                while (at < window.size) {
                    val start = at
                    val initial = group[window[at]].bounds
                    var left = initial.minX
                    var bottom = initial.minY
                    var right = initial.maxX
                    var top = initial.maxY
                    at++
                    while (
                        at < window.size &&
                            at - start < batchSize &&
                            (compact != null || window[at] == window[at - 1] + 1)
                    ) {
                        val next = group[window[at]].bounds
                        left = minOf(left, next.minX)
                        bottom = minOf(bottom, next.minY)
                        right = maxOf(right, next.maxX)
                        top = maxOf(top, next.maxY)
                        at++
                    }
                    chunks.add(
                        Packet(
                            mesh,
                            0,
                            0,
                            12,
                            false,
                            meshId + 1,
                            IDENTITY,
                            FrameCoverage(left, bottom, right, top),
                            transforms = compact ?: instanceData,
                            instances = at - start,
                            screenMarker = marker,
                            instanceOffset =
                                if (compact != null) (windowStart + start) * 24
                                else instanceBases.getValue(meshId) + window[start] * 24,
                        )
                    )
                }
                for (first in 0 until count step 32766) for (chunk in chunks) {
                    val packet = chunk.copy(first = first, count = minOf(32766, count - first))
                    // Bound metadata as well as transform data before expanding a large block.
                    if (retain) {
                        size += 128L
                        if (size > 8L * 1024 * 1024 || result.size >= 16_384) {
                            retain = false
                            result.clear()
                        } else result.add(packet)
                    }
                    yield(packet)
                }
            }
        }
        if (retain) {
            val old = blockViews.entries.iterator()
            while (
                (blockViewBytes + size > 8L * 1024 * 1024 || blockViews.size >= 64) && old.hasNext()
            ) {
                val entry = old.next()
                blockViewBytes -= bytes(entry.value)
                old.remove()
            }
            blockViews[view] = result
            blockViewBytes += size
        }
    }
}
