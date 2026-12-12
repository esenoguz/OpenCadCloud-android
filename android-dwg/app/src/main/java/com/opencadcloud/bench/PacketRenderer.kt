package com.opencadcloud.bench

import android.opengl.GLES20.*

/** Bounded vector work; a job retains its ordered cursor across display frames. */
internal class PacketRenderer(private val pages: GpuPages) {
    private var program = 0
    private var position = 0
    private var color = 0
    private var index = 0
    private var model = 0
    private var palette = 0
    private var paletteMode = 0
    private var instanceMode = 0
    private var instanceAttributes = IntArray(3)
    private val instanceBuffers = java.util.IdentityHashMap<java.nio.ByteBuffer, Int>()
    private val instanceOrder = java.util.ArrayDeque<java.nio.ByteBuffer>()
    private var instanceBytes = 0
    private var scale = 0
    private var pan = 0
    private var light = 0

    class Job(val bounds: FrameCoverage, val width: Int, val height: Int, val packets: DrawRuns) {
        internal var ordered: OrderedJob? = null
        var started = false
        var complete = false
    }
    class OrderedJob(val bounds: FrameCoverage, val width: Int, val height: Int,
        internal val segments: OrderedDrawRuns) {
        internal var active: Job? = null
        var complete = false
            internal set
    }

    fun close(delete: Boolean = true) {
        if (delete) {
            if (program != 0) glDeleteProgram(program)
            instanceBuffers.values.forEach { glDeleteBuffers(1, intArrayOf(it), 0) }
        }
        instanceBuffers.clear()
        instanceOrder.clear()
        instanceBytes = 0
        program = 0
    }

    fun prepare(): Boolean {
        if (program != 0) return true
        fun shader(type: Int, src: String): Int {
            val id = glCreateShader(type)
            glShaderSource(id, src)
            glCompileShader(id)
            return id
        }
        val vs =
            shader(
                GL_VERTEX_SHADER,
                """
            attribute vec2 p; attribute vec4 color; attribute float mi;
            attribute vec2 ma;attribute vec2 mb;attribute vec2 mt;uniform float instanceMode;
            uniform mat3 model; uniform mat3 models[${ScenePackets.PALETTE_SIZE}]; uniform float paletteMode;
            uniform vec2 scale; uniform vec2 pan; uniform float light; varying vec4 tint;
            void main(){
                vec2 q;
                if(paletteMode>0.5) { mat3 m=models[int(mi)]; q=m[0].xy*p.x+m[1].xy*p.y+m[2].xy; }
                else if(instanceMode>0.5) q=ma*p.x+mb*p.y+mt;
                else q=(model*vec3(p,1.0)).xy;
                tint=vec4(mod(floor(color.a*255.0+0.5),2.0)<0.5?mix(vec3(1.0),vec3(0.12),light):color.rgb,1.0);
                gl_Position=vec4(q*scale+pan,0.0,1.0);
            }
        """
                    .trimIndent(),
            )
        val fs =
            shader(
                GL_FRAGMENT_SHADER,
                "precision mediump float;varying vec4 tint;void main(){gl_FragColor=tint;}",
            )
        program = glCreateProgram()
        glAttachShader(program, vs)
        glAttachShader(program, fs)
        glLinkProgram(program)
        glDeleteShader(vs)
        glDeleteShader(fs)
        val ok = IntArray(1)
        glGetProgramiv(program, GL_LINK_STATUS, ok, 0)
        if (ok[0] == 0) {
            android.util.Log.w("PacketRenderer", glGetProgramInfoLog(program))
            close()
            return false
        }
        instanceMode = glGetUniformLocation(program, "instanceMode")
        instanceAttributes =
            intArrayOf(
                glGetAttribLocation(program, "ma"),
                glGetAttribLocation(program, "mb"),
                glGetAttribLocation(program, "mt"),
            )
        position = glGetAttribLocation(program, "p")
        color = glGetAttribLocation(program, "color")
        index = glGetAttribLocation(program, "mi")
        model = glGetUniformLocation(program, "model")
        palette = glGetUniformLocation(program, "models[0]")
        paletteMode = glGetUniformLocation(program, "paletteMode")
        scale = glGetUniformLocation(program, "scale")
        pan = glGetUniformLocation(program, "pan")
        light = glGetUniformLocation(program, "light")
        return true
    }

    /** Already projected XY/RGBA triangles. Caller supplies the current viewport's
     * buffer at its ordered draw position; no world/camera transform is applied. */
    fun drawProjectedFill(vertices: java.nio.ByteBuffer, lightValue: Float): Boolean {
        return drawProjected(vertices, lightValue, true)
    }

    /** Current-view clip XY/RGBA pairs. Caller owns ordering and line-width policy. */
    fun drawProjectedLines(vertices: java.nio.ByteBuffer, lightValue: Float): Boolean {
        return drawProjected(vertices, lightValue, false)
    }

    private fun drawProjected(vertices: java.nio.ByteBuffer, lightValue: Float, triangles: Boolean): Boolean {
        require(lightValue.isFinite())
        if(!prepare())return false
        glUseProgram(program)
        glUniform2f(scale,1f,1f);glUniform2f(pan,0f,0f);glUniform1f(light,lightValue)
        glUniform1f(instanceMode,0f);glUniform1f(paletteMode,0f)
        glUniformMatrix3fv(model,1,false,floatArrayOf(1f,0f,0f,0f,1f,0f,0f,0f,1f),0)
        glEnableVertexAttribArray(position);glEnableVertexAttribArray(color)
        glDisableVertexAttribArray(index);glVertexAttrib1f(index,0f)
        pages.beginBatch()
        try {
            if (triangles) pages.drawTransientTriangles(vertices,position,color)
            else pages.drawTransientLines(vertices,position,color)
        }
        finally { pages.endBatch() }
        return true
    }

    fun job(scene: ScenePackets, bounds: FrameCoverage, width: Int, height: Int,
        imageFillBoundaries: List<Int>? = scene.scene.imageFillBoundaries): Job =
        if (imageFillBoundaries == null)
            Job(bounds, width, height, DrawRuns(scene.visible(bounds, width / bounds.width)))
        else Job(bounds, width, height, DrawRuns(emptyList<ScenePackets.Packet>().iterator())).apply {
            ordered = orderedJob(scene, bounds, width, height, imageFillBoundaries)
        }

    fun orderedJob(scene: ScenePackets, bounds: FrameCoverage, width: Int, height: Int,
        imageFillBoundaries: List<Int>): OrderedJob = OrderedJob(bounds, width, height,
            OrderedDrawRuns(scene.orderedVisible(bounds, width / bounds.width, imageFillBoundaries)))

    /** One image or one bounded vector slice per call. Caller publishes its target
     * only when complete; incomplete jobs retain their exact cursor across frames.
     * Image sampling/composition is configured by EmbeddedImageBatch. Main-view/cache
     * callers must supply source boundaries to job() to select this path. */
    fun advanceOrdered(job: OrderedJob, lightValue: Float, images: EmbeddedImageBatch,
        unlimited: Boolean = false, moving: Boolean = true,
        availableNanos: Long = Long.MAX_VALUE): Boolean {
        if (job.complete || availableNanos <= 0) return true
        if (job.active == null) {
            when (val segment = job.segments.next()) {
                null -> { job.complete = true; return true }
                is OrderedDrawRuns.Segment.Image -> {
                    images.drawImage(segment.index, 2f / job.bounds.width, 2f / job.bounds.height,
                        -(job.bounds.left + job.bounds.right) / job.bounds.width,
                        -(job.bounds.bottom + job.bounds.top) / job.bounds.height)
                    return true
                }
                is OrderedDrawRuns.Segment.Vectors -> {
                    job.active = Job(job.bounds, job.width, job.height, segment.runs).apply { started = true }
                }
            }
        }
        val active = job.active!!
        // advance() restores the vector program, uniforms, attributes and buffer
        // bindings, and ends instancing state before yielding to an image.
        if (!advance(active, lightValue, null, unlimited, moving, availableNanos)) return false
        if (active.complete) job.active = null
        return true
    }

    /** Soft CPU budget plus submission/vertex caps; no glFinish in the production loop. */
    fun advance(
        job: Job,
        lightValue: Float,
        images: EmbeddedImageBatch?,
        unlimited: Boolean = false,
        moving: Boolean = true,
        availableNanos: Long = Long.MAX_VALUE,
    ): Boolean {
        job.ordered?.let { ordered ->
            if (job.complete || availableNanos <= 0) return true
            // Missing resources cannot silently publish a vector-only result.
            if (images == null) return false
            do {
                if (!advanceOrdered(ordered, lightValue, images, unlimited, moving, availableNanos))
                    return false
                job.started = true
                job.complete = ordered.complete
                // Bounded callers retain the existing per-call upload/draw caps,
                // even when their time budget is large or unspecified.
            } while (!job.complete && unlimited)
            return true
        }
        if (!prepare()) return false
        val sx = 2f / job.bounds.width
        val sy = 2f / job.bounds.height
        val px = -(job.bounds.left + job.bounds.right) / job.bounds.width
        val py = -(job.bounds.bottom + job.bounds.top) / job.bounds.height
        if (!job.started) {
            images?.draw(sx, sy, px, py)
            job.started = true
        }
        glUseProgram(program)
        glUniform2f(scale, sx, sy)
        glUniform2f(pan, px, py)
        glUniform1f(light, lightValue)
        glEnableVertexAttribArray(position)
        glEnableVertexAttribArray(color)
        var lastModel: FloatArray? = null
        var lastPalette: FloatArray? = null
        var usingPalette = false
        var usingInstances = false
        var instanceBuffer = -1
        var instanceOffset = -1
        glUniform1f(instanceMode, 0f)
        pages.beginBatch()
        glDisableVertexAttribArray(index)
        glVertexAttrib1f(index, 0f)
        glUniform1f(paletteMode, 0f)
        val start = System.nanoTime()
        val uploadStart = pages.uploads
        val uploadBudget = if (moving) 512L * 1024 else 2L * 1024 * 1024
        var draws = 0
        var vertices = 0
        val drawBudget = if (moving) 32 else 96
        val vertexBudget = if (moving) 131040 else 524160
        val timeBudget = minOf(availableNanos, if (moving) 2_000_000L else 6_000_000L)
        while (job.packets.hasNext()) {
            val p = job.packets.next(unlimited)
            if (lastModel !== p.matrix) {
                glUniformMatrix3fv(model, 1, false, p.matrix, 0)
                lastModel = p.matrix
            }
            if (p.palette != null) {
                if (!usingPalette) {
                    glEnableVertexAttribArray(index)
                    glUniform1f(paletteMode, 1f)
                    usingPalette = true
                }
                if (lastPalette !== p.palette) {
                    glUniformMatrix3fv(palette, ScenePackets.PALETTE_SIZE, false, p.palette, 0)
                    lastPalette = p.palette
                }
            } else if (usingPalette) {
                glDisableVertexAttribArray(index)
                glVertexAttrib1f(index, 0f)
                glUniform1f(paletteMode, 0f)
                usingPalette = false
            }
            if (p.transforms != null) {
                if (!usingInstances) {
                    glUniform1f(instanceMode, 1f)
                    instanceAttributes.forEach { a ->
                        glEnableVertexAttribArray(a)
                        android.opengl.GLES30.glVertexAttribDivisor(a, 1)
                    }
                    usingInstances = true
                }
                val buffer =
                    instanceBuffers[p.transforms]
                        ?: run {
                            while (
                                instanceBytes + p.transforms.limit() > 8 * 1024 * 1024 &&
                                    instanceOrder.isNotEmpty()
                            ) {
                                val old = instanceOrder.removeFirst()
                                instanceBytes -= old.limit()
                                instanceBuffers.remove(old)?.let {
                                    glDeleteBuffers(1, intArrayOf(it), 0)
                                }
                            }
                            val ids = IntArray(1)
                            glGenBuffers(1, ids, 0)
                            glBindBuffer(GL_ARRAY_BUFFER, ids[0])
                            glBufferData(
                                GL_ARRAY_BUFFER,
                                p.transforms.limit(),
                                p.transforms.duplicate(),
                                GL_STATIC_DRAW,
                            )
                            // A deleted GL name can be reused; refresh captured attribute bindings.
                            instanceBuffer = -1
                            pages.invalidateBinding()
                            instanceBuffers[p.transforms] = ids[0]
                            instanceOrder.addLast(p.transforms)
                            instanceBytes += p.transforms.limit()
                            ids[0]
                        }
                if (instanceBuffer != buffer || instanceOffset != p.instanceOffset) {
                    glBindBuffer(GL_ARRAY_BUFFER, buffer)
                    instanceAttributes.forEachIndexed { i, a ->
                        glVertexAttribPointer(a, 2, GL_FLOAT, false, 24, p.instanceOffset + i * 8)
                    }
                    instanceBuffer = buffer
                    instanceOffset = p.instanceOffset
                    pages.invalidateBinding()
                }
            } else if (usingInstances) {
                glUniform1f(instanceMode, 0f)
                instanceAttributes.forEach { a ->
                    android.opengl.GLES30.glVertexAttribDivisor(a, 0)
                    glDisableVertexAttribArray(a)
                }
                usingInstances = false
                instanceBuffer = -1
            }
            pages.draw(
                p.data,
                if (p.triangles) GL_TRIANGLES else GL_LINES,
                p.first,
                p.count,
                p.stride,
                position,
                color,
                p.source,
                instances = p.instances,
                modelIndex = if (p.palette != null) index else -1,
            )
            draws++
            vertices += p.count * maxOf(1, p.instances)
            if (
                !unlimited &&
                    (draws >= drawBudget ||
                        pages.uploads - uploadStart >= uploadBudget ||
                        vertices >= vertexBudget ||
                        System.nanoTime() - start >= timeBudget)
            )
                break
        }
        if (usingInstances)
            instanceAttributes.forEach { a ->
                android.opengl.GLES30.glVertexAttribDivisor(a, 0)
                glDisableVertexAttribArray(a)
            }
        pages.endBatch()
        job.complete = !job.packets.hasNext()
        glDisableVertexAttribArray(position)
        glDisableVertexAttribArray(color)
        glDisableVertexAttribArray(index)
        return true
    }
}
