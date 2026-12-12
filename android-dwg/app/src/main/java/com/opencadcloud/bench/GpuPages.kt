package com.opencadcloud.bench

import android.opengl.GLES20.*
import java.nio.ByteBuffer

/** Bounded GPU working set. The complete, immutable geometry stays on disk. */
class GpuPages(private var budget: Int = 48 * 1024 * 1024) {
    companion object {
        fun memoryBudget(context: android.content.Context): Int {
            val am = context.getSystemService(android.app.ActivityManager::class.java)
            val info = android.app.ActivityManager.MemoryInfo()
            am.getMemoryInfo(info)
            // Allocate on demand. Leave threshold + 256 MiB
            // untouched, and never let GPU residency exceed one fifth of device RAM.
            val available = (info.availMem - info.threshold - 256L * 1024 * 1024).coerceAtLeast(0)
            val limit =
                minOf(info.totalMem / 5, available / 2)
                    .coerceIn(48L * 1024 * 1024, 768L * 1024 * 1024)
                    .toInt()
            android.util.Log.i(
                "TadilatGpu",
                "budgetBytes=$limit availableBytes=${info.availMem} totalBytes=${info.totalMem}",
            )
            return limit
        }
    }

    private data class Key(val source: Int, val kind: Int, val first: Int, val count: Int)

    private data class Page(val id: Int, val bytes: Int)

    private val pages = LinkedHashMap<Key, Page>(128, .75f, true)
    private var bytes = 0
    var allocationNanos = 0L
        private set

    var uploads = 0L
        private set

    var evictions = 0L
        private set

    var draws = 0
        private set

    internal val drawKinds = IntArray(4)
    @Volatile private var rendering = false
    @Volatile private var uploader: SharedGpuUpload? = null
    private var reserved = 0L

    internal fun prepareShared(scene: ScenePackets, wake: () -> Unit) {
        if (uploader != null) return
        val sources = ArrayList<SharedGpuUpload.Source>()
        for (i in scene.scene.blocks.meshes.indices) {
            scene.scene.blocks.fillMeshes.getOrNull(i)?.let {
                sources.add(SharedGpuUpload.Source(it, GL_TRIANGLES, 12, i + 1))
            }
            sources.add(SharedGpuUpload.Source(scene.scene.blocks.meshes[i], GL_LINES, 12, i + 1))
        }
        for (p in scene.fills) if (p.source < 0)
            sources.add(SharedGpuUpload.Source(p.data, GL_TRIANGLES, p.stride, p.source))
        // Zooming out needs coarse line levels, not the first byte range of the file.
        for (level in scene.lines) for (p in level) sources.add(
            SharedGpuUpload.Source(p.data, GL_LINES, p.stride, 0, p.first, p.count)
        )
        // Root fills were omitted from the worker, causing large foreground uploads on zoom-out.
        for (p in scene.fills) if (p.source == 0)
            sources.add(SharedGpuUpload.Source(p.data, GL_TRIANGLES, p.stride, 0, p.first, p.count))
        // Keep the existing bounded reservation inside the adaptive GPU budget.
        reserved = minOf(128L * 1024 * 1024, (budget - bytes).toLong().coerceAtLeast(0))
        val resident =
            pages.keys.mapTo(HashSet()) { SharedGpuUpload.PageKey(it.source, it.kind, it.first) }
        uploader = SharedGpuUpload.start(sources, reserved, resident, wake) { rendering }
        if (uploader == null) reserved = 0
    }

    private fun receiveUploads() {
        val worker = uploader ?: return
        while (true) {
            val ready = worker.completed.poll() ?: break
            reserved = (reserved - ready.bytes).coerceAtLeast(0)
            val key = Key(ready.source, ready.kind, ready.first, ready.count)
            if (pages.containsKey(key) || bytes.toLong() + ready.bytes > budget - reserved) {
                glDeleteBuffers(1, intArrayOf(ready.id), 0)
            } else {
                pages[key] = Page(ready.id, ready.bytes)
                bytes += ready.bytes
            }
        }
        if (worker.finished && worker.completed.isEmpty()) reserved = 0
    }

    private var stream = 0
    private var streamKey: Key? = null
    private val touched = HashSet<Key>()
    internal var protectTouched = true

    fun resize(bytes: Int) {
        reset()
        budget = bytes
    }

    fun trimMemory() {
        reset()
        budget = maxOf(48 * 1024 * 1024, budget / 2)
    }

    internal val uploading
        get() = uploader?.finished == false

    internal fun cancelBackground() {
        uploader?.cancel()
    }

    fun endFrame() {
        rendering = false
    }

    fun beginFrame() {
        rendering = true
        receiveUploads()
        uploads = 0
        allocationNanos = 0L
        evictions = 0
        draws = 0
        drawKinds.fill(0)
        touched.clear()
    }

    fun reset(delete: Boolean = true) {
        uploader?.let { worker ->
            worker.cancel()
            while (true) {
                val page = worker.completed.poll() ?: break
                if (delete) glDeleteBuffers(1, intArrayOf(page.id), 0)
            }
        }
        uploader = null
        reserved = 0
        if (delete) pages.values.forEach { glDeleteBuffers(1, intArrayOf(it.id), 0) }
        pages.clear()
        bytes = 0
        if (delete && stream != 0) glDeleteBuffers(1, intArrayOf(stream), 0)
        stream = 0
        streamKey = null
        touched.clear()
    }

    // Valid only inside an explicit PacketRenderer batch; other renderers may change attributes.
    private var batch = false
    private var boundBuffer = -1
    private var attributeBuffer = -1
    private var attributeStride = -1
    private var attributeIndex = -2

    internal fun beginBatch() {
        batch = true
        invalidateBinding()
        attributeBuffer = -1
    }

    internal fun endBatch() {
        batch = false
    }

    internal fun invalidateBinding() {
        boundBuffer = -1
    }

    private fun bindBuffer(id: Int) {
        if (!batch || boundBuffer != id) {
            glBindBuffer(GL_ARRAY_BUFFER, id)
            boundBuffer = id
        }
    }

    /** Camera-dependent clip geometry must never enter the immutable page cache.
     * Reuse the bounded overflow VBO, invalidating its old contents after upload. */
    internal fun drawTransientTriangles(data: ByteBuffer, position: Int, color: Int) {
        drawTransient(data, position, color, GL_TRIANGLES, 3)
    }

    internal fun drawTransientLines(data: ByteBuffer, position: Int, color: Int) {
        drawTransient(data, position, color, GL_LINES, 2)
    }

    private fun drawTransient(data: ByteBuffer, position: Int, color: Int, primitive: Int, verticesPerPrimitive: Int) {
        require(data.isDirect && data.order() == java.nio.ByteOrder.nativeOrder())
        require(data.limit()%(verticesPerPrimitive*12)==0 && data.limit()<=64*1024*1024)
        if(data.limit()==0)return
        if(stream==0){val ids=IntArray(1);glGenBuffers(1,ids,0);stream=ids[0]}
        streamKey=null
        bindBuffer(stream)
        attributeBuffer=-1
        var at=0
        while(at<data.limit()){
            val capacity=GpuPageLayout.VERTICES/verticesPerPrimitive*verticesPerPrimitive*12
            val size=minOf(capacity,data.limit()-at)
            val slice=data.duplicate().apply{position(at);limit(at+size)}.slice()
            glBufferData(GL_ARRAY_BUFFER,size,slice,GL_STREAM_DRAW)
            uploads+=size
            if(glGetError()!=GL_NO_ERROR)throw SceneMemoryException()
            glVertexAttribPointer(position,2,GL_FLOAT,false,12,0)
            glVertexAttribPointer(color,4,GL_UNSIGNED_BYTE,true,12,8)
            glDrawArrays(primitive,0,size/12)
            draws++;at+=size
        }
    }

    fun draw(
        data: ByteBuffer,
        kind: Int,
        first: Int,
        count: Int,
        stride: Int,
        position: Int,
        color: Int,
        source: Int = 0,
        instances: Int = 0,
        modelIndex: Int = -1,
    ) {
        var at = first
        val end = first + count
        val capacity =
            GpuPageLayout.vertices(data.limit(), stride, source > 0 && kind == GL_TRIANGLES)
        while (at < end) {
            val pageFirst = at / capacity * capacity
            val pageCount = minOf(capacity, data.limit() / stride - pageFirst)
            val n = minOf(end - at, pageFirst + pageCount - at)
            val key = Key(source, kind, pageFirst, pageCount)
            var page = pages[key]
            if (page == null) {
                val allocationStart = if (BuildConfig.DEBUG) System.nanoTime() else 0L
                val size = pageCount * stride
                // Never evict a page already used this frame. A scene larger than the
                // budget streams overflow through one reusable VBO instead of invalidating
                // the entire resident working set on every traversal.
                var resident = true
                while (bytes.toLong() + size > budget - reserved && pages.isNotEmpty()) {
                    val entry = pages.entries.iterator()
                    var removed = false
                    while (entry.hasNext()) {
                        val old = entry.next()
                        if (
                            (protectTouched && old.key in touched) ||
                                (source == 0 && old.key.source > 0)
                        )
                            continue
                        glDeleteBuffers(1, intArrayOf(old.value.id), 0)
                        bytes -= old.value.bytes
                        entry.remove()
                        evictions++
                        removed = true
                        break
                    }
                    if (!removed) {
                        resident = false
                        break
                    }
                }
                if (bytes.toLong() + size > budget - reserved) resident = false
                val id =
                    if (resident) {
                        val ids = IntArray(1)
                        glGenBuffers(1, ids, 0)
                        ids[0]
                    } else {
                        if (stream == 0) {
                            val ids = IntArray(1)
                            glGenBuffers(1, ids, 0)
                            stream = ids[0]
                        }
                        stream
                    }
                bindBuffer(id)
                attributeBuffer = -1
                val slice = data.duplicate()
                slice.position(pageFirst * stride)
                slice.limit((pageFirst + pageCount) * stride)
                if (resident || streamKey != key) {
                    glBufferData(
                        GL_ARRAY_BUFFER,
                        size,
                        slice.slice(),
                        if (resident) GL_STATIC_DRAW else GL_STREAM_DRAW,
                    )
                    uploads += size
                    if (!resident) streamKey = key
                }
                if (glGetError() != GL_NO_ERROR) {
                    if (resident) glDeleteBuffers(1, intArrayOf(id), 0)
                    throw SceneMemoryException()
                }
                if (BuildConfig.DEBUG) allocationNanos += System.nanoTime() - allocationStart
                page = Page(id, size)
                if (resident) {
                    pages[key] = page
                    bytes += size
                }
            } else bindBuffer(page.id)
            touched.add(key)
            draws++
            if (BuildConfig.DEBUG)
                drawKinds[
                    if (source == 0) 0 else if (source < 0) 1 else if (instances > 0) 2 else 3]++
            if (
                !batch ||
                    attributeBuffer != page.id ||
                    attributeStride != stride ||
                    attributeIndex != modelIndex
            ) {
                glVertexAttribPointer(position, 2, GL_FLOAT, false, stride, 0)
                glVertexAttribPointer(color, 4, GL_UNSIGNED_BYTE, true, stride, 8)
                if (modelIndex >= 0)
                    glVertexAttribPointer(modelIndex, 1, GL_FLOAT, false, stride, 12)
                attributeBuffer = page.id
                attributeStride = stride
                attributeIndex = modelIndex
            }
            if (instances > 0)
                android.opengl.GLES30.glDrawArraysInstanced(kind, at - pageFirst, n, instances)
            else glDrawArrays(kind, at - pageFirst, n)
            at += n
        }
    }
}
