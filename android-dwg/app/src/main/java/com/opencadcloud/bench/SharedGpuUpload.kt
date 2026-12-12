package com.opencadcloud.bench

import android.opengl.EGL14.*
import android.opengl.GLES20.*
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentLinkedQueue

/** Optional shared-context uploader. Only GPU-complete immutable buffers cross to the renderer. */
internal class SharedGpuUpload
private constructor(
    private val display: android.opengl.EGLDisplay,
    private val context: android.opengl.EGLContext,
    private val surface: android.opengl.EGLSurface,
    private val sources: List<Source>,
    private val limit: Long,
    private val resident: Set<PageKey>,
    private val wake: () -> Unit,
    private val rendererBusy: () -> Boolean,
) {
    data class Source(
        val data: ByteBuffer,
        val kind: Int,
        val stride: Int,
        val source: Int,
        val first: Int = 0,
        val count: Int = data.limit() / stride,
    )

    data class Ready(
        val source: Int,
        val kind: Int,
        val first: Int,
        val count: Int,
        val id: Int,
        val bytes: Int,
    )

    data class PageKey(val source: Int, val kind: Int, val first: Int)

    data class Planned(val source: Source, val first: Int, val count: Int) {
        val bytes
            get() = count * source.stride
    }

    val completed = ConcurrentLinkedQueue<Ready>()
    @Volatile private var cancelled = false
    @Volatile
    var finished = false
        private set

    fun cancel() {
        cancelled = true
    }

    private fun run() {
        val pending = ArrayList<Ready>()
        try {
            if (!eglMakeCurrent(display, surface, surface, context)) return
            for (page in plan(sources, limit, resident)) {
                val source = page.source
                val first = page.first
                while (!cancelled && rendererBusy()) Thread.sleep(1)
                if (cancelled) break
                val count = page.count
                val bytes = page.bytes
                val id = IntArray(1)
                glGenBuffers(1, id, 0)
                glBindBuffer(GL_ARRAY_BUFFER, id[0])
                val data =
                    source.data
                        .duplicate()
                        .apply {
                            position(first * source.stride)
                            limit((first + count) * source.stride)
                        }
                        .slice()
                glBufferData(GL_ARRAY_BUFFER, bytes, data, GL_STATIC_DRAW)
                if (glGetError() != GL_NO_ERROR) {
                    glDeleteBuffers(1, id, 0)
                    break
                }
                pending.add(Ready(source.source, source.kind, first, count, id[0], bytes))
                if (pending.size >= 8) {
                    glFinish() // Wait only on this worker; renderer never waits for
                    // publication.
                    completed.addAll(pending)
                    pending.clear()
                    wake()
                }
            }
            if (pending.isNotEmpty() && !cancelled) {
                glFinish()
                completed.addAll(pending)
                pending.clear()
                wake()
            }
        } catch (_: InterruptedException) {
            cancelled = true
        } catch (failure: RuntimeException) {
            android.util.Log.w("CADGpuUpload", "Optional upload unavailable", failure)
        } finally {
            pending.forEach { glDeleteBuffers(1, intArrayOf(it.id), 0) }
            if (cancelled)
                while (true) {
                    val page = completed.poll() ?: break
                    glDeleteBuffers(1, intArrayOf(page.id), 0)
                }
            finished = true
            // Keep completed buffers alive in the render context's shared group.
            eglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT)
            eglDestroySurface(display, surface)
            eglDestroyContext(display, context)
            wake()
        }
    }

    companion object {
        /** Snapshot residency on the GL thread; never read its mutable LRU from this worker. */
        fun plan(sources: List<Source>, limit: Long, resident: Set<PageKey>): Sequence<Planned> =
            sequence {
                var used = 0L
                val seen = HashSet(resident)
                for (source in sources) {
                    if (source.count <= 0) continue
                    val capacity =
                        GpuPageLayout.vertices(
                            source.data.limit(),
                            source.stride,
                            source.source > 0 && source.kind == GL_TRIANGLES,
                        )
                    for (first in
                        source.first / capacity * capacity until
                            source.first + source.count step
                            capacity) {
                        if (!seen.add(PageKey(source.source, source.kind, first))) continue
                        val count = minOf(capacity, source.data.limit() / source.stride - first)
                        val page = Planned(source, first, count)
                        if (used + page.bytes > limit) return@sequence
                        used += page.bytes
                        yield(page)
                    }
                }
            }

        fun start(
            sources: List<Source>,
            limit: Long,
            resident: Set<PageKey>,
            wake: () -> Unit,
            rendererBusy: () -> Boolean,
        ): SharedGpuUpload? {
            val display = eglGetCurrentDisplay()
            val share = eglGetCurrentContext()
            if (display == EGL_NO_DISPLAY || share == EGL_NO_CONTEXT || limit <= 0) return null
            val configId = IntArray(1)
            if (!eglQueryContext(display, share, EGL_CONFIG_ID, configId, 0)) return null
            val configs = arrayOfNulls<android.opengl.EGLConfig>(1)
            val count = IntArray(1)
            if (
                !eglChooseConfig(
                    display,
                    intArrayOf(EGL_CONFIG_ID, configId[0], EGL_NONE),
                    0,
                    configs,
                    0,
                    1,
                    count,
                    0,
                ) || count[0] == 0
            )
                return null
            val context =
                eglCreateContext(
                    display,
                    configs[0],
                    share,
                    intArrayOf(EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE),
                    0,
                )
            if (context == EGL_NO_CONTEXT) return null
            val surface =
                eglCreatePbufferSurface(
                    display,
                    configs[0],
                    intArrayOf(EGL_WIDTH, 1, EGL_HEIGHT, 1, EGL_NONE),
                    0,
                )
            if (surface == EGL_NO_SURFACE) {
                eglDestroyContext(display, context)
                return null
            }
            return SharedGpuUpload(
                    display,
                    context,
                    surface,
                    sources,
                    limit,
                    resident,
                    wake,
                    rendererBusy,
                )
                .also {
                    Thread({ it.run() }, "CAD-GPU-upload").apply {
                        priority = Thread.MIN_PRIORITY
                        start()
                    }
                }
        }
    }
}
