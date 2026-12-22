package com.opencadcloud.bench

/** Coalesce adjacent work, never sort by material or cross a primitive/instance order boundary. */
internal class DrawRuns(private val input: Iterator<ScenePackets.Packet>) {
    private var pending: ScenePackets.Packet? = null

    fun hasNext() = pending != null || input.hasNext()

    fun next(unlimited: Boolean): ScenePackets.Packet {
        var run = pending ?: input.next()
        pending = null
        while (input.hasNext()) {
            val next = input.next()
            val combined = combine(run, next, unlimited)
            if (combined == null) {
                pending = next
                break
            }
            run = combined
        }
        return run
    }

    companion object {
        const val PAGE_VERTICES = 32766

        fun combine(
            a: ScenePackets.Packet,
            b: ScenePackets.Packet,
            unlimited: Boolean,
        ): ScenePackets.Packet? {
            if (
                a.data !== b.data ||
                    a.matrix !== b.matrix ||
                    a.palette !== b.palette ||
                    a.transforms !== b.transforms ||
                    a.stride != b.stride ||
                    a.triangles != b.triangles ||
                    a.source != b.source ||
                    a.fillOrderSegment != b.fillOrderSegment
            )
                return null
            if (a.transforms == null) {
                val capacity =
                    if (unlimited)
                        GpuPageLayout.vertices(
                            a.data.limit(),
                            a.stride,
                            a.source > 0 && a.triangles,
                        )
                    else PAGE_VERTICES
                if (
                    a.first + a.count != b.first ||
                        a.first / capacity != (b.first + b.count - 1) / capacity
                )
                    return null
                return a.copy(count = a.count + b.count, bounds = a.bounds.union(b.bounds))
            }
            // Joining whole instance runs is safe only within this exact vertex page.
            if (
                a.first != b.first ||
                    a.count != b.count ||
                    a.instanceOffset + a.instances * 24 != b.instanceOffset
            )
                return null
            val limit =
                if (unlimited) 1024 else (131040 / a.count.coerceAtLeast(1)).coerceIn(1, 128)
            if (a.instances + b.instances > limit) return null
            return a.copy(instances = a.instances + b.instances, bounds = a.bounds.union(b.bounds))
        }
    }
}
