package com.opencadcloud.bench

/** One complete non-streaming scene. No references to an Activity, Surface or mapped drawing. */
internal data class InactiveTab(val source: PreviewSource, val handle: Long, val bytes: Long) {
    companion object {
        const val MIN_GEOMETRY = 64L shl 20
        private const val RESERVE = 128L shl 20

        fun limit(budget: Long) = (budget - RESERVE).coerceIn(0L, 384L shl 20)

        // A screen-sized POINT now uses a shared mesh even in small drawings.
        // Bound its contribution conservatively per stroke and retain the
        // existing eviction rule for arbitrary block and texture workloads.
        fun incomingBytes(scene: RenderScene): Long? {
            val blocks = scene.blocks
            if (scene.images.isNotEmpty() || blocks.placements.size > 1024) return null
            var bytes = scene.vertices.limit().toLong() + (scene.fills?.limit() ?: 0)
            for (placement in blocks.placements) {
                if (placement.flags != BlockMeshes.SCREEN_MARKER) return null
                val mesh = blocks.meshes.getOrNull(placement.mesh) ?: return null
                bytes += mesh.limit() + 32L
            }
            return bytes
        }
    }

    fun remaining(budget: Long, incoming: Long): Long? {
        if (bytes <= 0 || bytes > limit(budget) || incoming < 0) return null
        val remaining = budget - bytes
        return remaining.takeIf { incoming <= it - RESERVE }
    }
}
