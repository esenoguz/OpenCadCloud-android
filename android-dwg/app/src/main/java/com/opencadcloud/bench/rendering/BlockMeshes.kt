package com.opencadcloud.bench

import java.io.File

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

data class BlockPlacement(
    val mesh: Int,
    val matrix: FloatArray,
    val bounds: RenderTile,
    val flags: Int = 1,
)

class BlockMeshes(
    val meshes: List<ByteBuffer>,
    val placements: List<BlockPlacement>,
    val fillMeshes: List<ByteBuffer> = emptyList(),
) {
    // Only the file reader can supply this immutable, file-backed mapping.
    private var backing: ByteBuffer? = null
    private val packed = java.util.IdentityHashMap<ByteBuffer, Int>()
    internal fun packedBytes(data: ByteBuffer) = packed[data]
    internal fun fillCount(id: Int): Int {
        val data = fillMeshes[id]
        return (packed[data] ?: data.limit()) / 12
    }

    internal fun releaseUploadedPages(cool: (ByteBuffer) -> Unit) {
        backing?.let(cool)
    }

    val groups =
        placements.filter { it.flags and 1 != 0 || it.flags == SCREEN_MARKER }.groupBy { it.mesh }

    companion object {
        // Marker pairs are visible, but never model edges for intersection picking.
        internal const val SCREEN_MARKER = 4

        fun read(file: File, source: SceneInput? = null): BlockMeshes {
            if (source == null && !file.isFile) return BlockMeshes(emptyList(), emptyList())
            return (source ?: SceneInput()).reader(file).use { f ->
                // Read metadata from one mapping instead of issuing four file reads for
                // every int/float. Mesh slices keep the mapping alive without vertex copies.
                val mapped =
                    if (f.length() in 1..Int.MAX_VALUE.toLong())
                        f.channel
                            .map(FileChannel.MapMode.READ_ONLY, 0, f.length())
                            .order(ByteOrder.LITTLE_ENDIAN)
                    else null
                fun position(): Long = mapped?.position()?.toLong() ?: f.filePointer
                fun seek(at: Long) {
                    if (mapped != null) mapped.position(at.toInt()) else f.seek(at)
                }
                fun int() = mapped?.int ?: Integer.reverseBytes(f.readInt())
                fun float() = Float.fromBits(int()).also { require(it.isFinite()) }
                val magic = int()
                require(magic == 0x43474231 || magic == 0x43474232 || magic == 0x43474234)
                val version2 = magic >= 0x43474232
                val indexed = magic == 0x43474234
                var expanded = 0L
                val count = int()
                val instances = int()
                require(count in 0..1000000 && instances in 0..10000000)
                val packedSizes = java.util.IdentityHashMap<ByteBuffer, Int>()
                fun buffer(arity: Int, previous: List<ByteBuffer>): ByteBuffer {
                    val tag = int()
                    if (indexed && tag < 0) {
                        val id = tag.inv()
                        require(id in previous.indices && previous[id].limit() > 0)
                        return previous[id]
                    }
                    // Bounded copies preserve the existing picking and palette layout.
                    if (indexed && tag and 0x20000000 != 0) {
                        val id = tag xor 0x20000000
                        require(id in previous.indices)
                        val src = previous[id]
                        require(src.limit() > 0 && !packedSizes.containsKey(src))
                        expanded += src.limit()
                        require(expanded <= (8L shl 20))
                        val color = int()
                        val dst = ByteBuffer.allocateDirect(src.limit()).order(ByteOrder.nativeOrder())
                        for (at in 0 until src.limit() step 12)
                            dst.putLong(src.getLong(at)).putInt(color)
                        dst.flip()
                        return dst
                    }
                    val compressed = indexed && tag and 0x40000000 != 0
                    val n = if (compressed) tag xor 0x40000000 else tag
                    val size = if (compressed) {
                        require(arity == 3 && n > 1536 && n <= Int.MAX_VALUE / 12)
                        val triangles = n / 3L
                        val footer = (triangles + 31) / 32 * 16
                        int().toLong().also {
                            require(it in (triangles * 6 + footer)..(triangles * 28 + footer))
                        }
                    } else n.toLong() * 12
                    require(
                        n >= 0 &&
                            n % arity == 0 &&
                            size < Int.MAX_VALUE &&
                            size <= f.length() - position()
                    )
                    val at = position()
                    val data =
                        if (size == 0L) ByteBuffer.allocateDirect(0)
                        else if (mapped != null)
                            mapped
                                .duplicate()
                                .apply {
                                    position(at.toInt())
                                    limit((at + size).toInt())
                                }
                                .slice()
                                .order(ByteOrder.nativeOrder())
                        else
                            f.channel
                                .map(FileChannel.MapMode.READ_ONLY, at, size)
                                .order(ByteOrder.nativeOrder())
                    seek(at + size)
                    if (compressed) packedSizes[data] = n * 12
                    return data
                }
                val fills = ArrayList<ByteBuffer>(count)
                val meshes = ArrayList<ByteBuffer>(count)
                repeat(count) {
                    meshes.add(buffer(2, meshes))
                    fills.add(if (version2) buffer(3, fills) else ByteBuffer.allocateDirect(0))
                }
                val places =
                    List(instances) {
                        val id = int()
                        require(id in meshes.indices)
                        val flags = if (version2) int() else 1
                        require(flags in 0..SCREEN_MARKER)
                        val a = float()
                        val b = float()
                        val c = float()
                        val d = float()
                        val x = float()
                        val y = float()
                        BlockPlacement(
                            id,
                            floatArrayOf(a, b, 0f, c, d, 0f, x, y, 1f),
                            RenderTile(0, 0, float(), float(), float(), float()),
                            flags,
                        )
                    }
                require(position() == f.length())
                BlockMeshes(meshes, places, fills).also { it.backing = mapped
                    it.packed.putAll(packedSizes) }
            }
        }
    }
}
