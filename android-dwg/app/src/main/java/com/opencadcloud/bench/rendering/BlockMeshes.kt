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
                require(magic == 0x43474231 || magic == 0x43474232)
                val version2 = magic == 0x43474232
                val count = int()
                val instances = int()
                require(count in 0..1000000 && instances in 0..10000000)
                fun buffer(arity: Int): ByteBuffer {
                    val n = int()
                    val size = n.toLong() * 12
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
                    return data
                }
                val fills = mutableListOf<ByteBuffer>()
                val meshes =
                    List(count) {
                        val lines = buffer(2)
                        fills.add(if (version2) buffer(3) else ByteBuffer.allocateDirect(0))
                        lines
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
                BlockMeshes(meshes, places, fills).also { it.backing = mapped }
            }
        }
    }
}
