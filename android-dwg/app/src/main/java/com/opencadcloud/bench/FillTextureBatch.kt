package com.opencadcloud.bench

import android.opengl.GLES30.*
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Vertex pulling keeps shared geometry once, while a compact triangle->command table preserves the
 * exact paint order. No tessellation or pixels are dropped.
 */
class FillTextureBatch(private val scene: RenderScene, limit: Long) {
    private val width = 4096
    private val chunk = width * 32
    private val textures = IntArray(5)
    private var program = 0
    private val starts = IntArray(scene.renderFillCommands.size + 1)
    private val commands = scene.renderFillCommands
    private val sources = ArrayList<ByteBuffer>()
    private val bases = IntArray(scene.blocks.fillMeshes.size)
    private var vertices = 0
    var drawCalls = 0
        private set

    val allocatedBytes: Long

    init {
        scene.fills?.let {
            sources.add(it)
            vertices += it.limit() / 12
        }
        for ((i, data) in scene.blocks.fillMeshes.withIndex()) {
            bases[i] = vertices
            if (data.limit() > 0) {
                sources.add(data)
                vertices += data.limit() / 12
            }
        }
        for (i in commands.indices) {
            val c = commands[i]
            val count =
                if (c.instance < 0) c.tile.count
                else scene.blocks.fillMeshes[scene.blocks.placements[c.instance].mesh].limit() / 12
            starts[i + 1] = Math.addExact(starts[i], count / 3)
        }
        allocatedBytes =
            vertices.toLong() * 12 +
                starts.last().toLong() * 4 +
                commands.size.toLong() * 40 +
                width * 64
        require(allocatedBytes <= limit) { "Fill texture working set exceeds adaptive budget" }
        val max = IntArray(1)
        glGetIntegerv(GL_MAX_TEXTURE_SIZE, max, 0)
        require(
            width <= max[0] &&
                (vertices.toLong() + width - 1) / width <= max[0] &&
                (starts.last().toLong() + width - 1) / width <= max[0]
        )
        try {
            glGenTextures(5, textures, 0)
            allocate(0, GL_RG32F, vertices)
            allocate(1, GL_RGBA8, vertices)
            allocate(2, GL_R32UI, starts.last())
            allocate(3, GL_RGBA32F, commands.size * 2)
            allocate(4, GL_RG32UI, commands.size)
            val xy = ByteBuffer.allocateDirect(chunk * 8).order(ByteOrder.nativeOrder())
            val color = ByteBuffer.allocateDirect(chunk * 4).order(ByteOrder.nativeOrder())
            var at = 0
            var row = 0
            fun flushVertices() {
                if (at == 0) return
                xy.position(at * 8)
                color.position(at * 4)
                xy.flip()
                color.flip()
                upload(0, row, at, GL_RG, GL_FLOAT, xy)
                upload(1, row, at, GL_RGBA, GL_UNSIGNED_BYTE, color)
                xy.clear()
                color.clear()
                row += (at + width - 1) / width
                at = 0
            }
            for (data in sources) {
                var i = 0
                while (i < data.limit()) {
                    val n = minOf(chunk - at, (data.limit() - i) / 12)
                    NativeFill.pack(data, i, n, xy, color, at)
                    i += n * 12
                    at += n
                    if (at == chunk) flushVertices()
                }
            }
            flushVertices()
            val ids = ByteBuffer.allocateDirect(chunk * 4).order(ByteOrder.nativeOrder())
            at = 0
            row = 0
            for (i in commands.indices) {
                var remaining = starts[i + 1] - starts[i]
                while (remaining > 0) {
                    val n = minOf(chunk - at, remaining)
                    NativeFill.repeat(ids, at, n, i)
                    at += n
                    remaining -= n
                    if (at == chunk) {
                        ids.position(at * 4)
                        ids.flip()
                        upload(2, row, at, GL_RED_INTEGER, GL_UNSIGNED_INT, ids)
                        row += chunk / width
                        ids.clear()
                        at = 0
                    }
                }
            }
            if (at > 0) {
                ids.position(at * 4)
                ids.flip()
                upload(2, row, at, GL_RED_INTEGER, GL_UNSIGNED_INT, ids)
            }
            val matrices =
                ByteBuffer.allocateDirect(commands.size * 32).order(ByteOrder.nativeOrder())
            val meta = ByteBuffer.allocateDirect(commands.size * 8).order(ByteOrder.nativeOrder())
            for ((i, c) in commands.withIndex()) {
                val placement = if (c.instance >= 0) scene.blocks.placements[c.instance] else null
                val m = placement?.matrix ?: scene.rootMatrix
                matrices
                    .putFloat(m[0])
                    .putFloat(m[1])
                    .putFloat(m[3])
                    .putFloat(m[4])
                    .putFloat(m[6])
                    .putFloat(m[7])
                    .putFloat(if (placement == null) 0f else 1f)
                    .putFloat(0f)
                meta.putInt(if (placement == null) c.tile.first else bases[placement.mesh])
                meta.putInt(starts[i])
            }
            fun whole(
                unit: Int,
                data: ByteBuffer,
                pixels: Int,
                bytes: Int,
                format: Int,
                type: Int,
            ) {
                var offset = 0
                var rowId = 0
                while (offset < pixels) {
                    val n = minOf(chunk, pixels - offset)
                    val part =
                        data.duplicate().apply {
                            position(offset * bytes)
                            limit((offset + n) * bytes)
                        }
                    upload(unit, rowId, n, format, type, part.slice())
                    rowId += (n + width - 1) / width
                    offset += n
                }
            }
            whole(3, matrices, commands.size * 2, 16, GL_RGBA, GL_FLOAT)
            whole(4, meta, commands.size, 8, GL_RG_INTEGER, GL_UNSIGNED_INT)
            val vs =
                shader(
                    GL_VERTEX_SHADER,
                    """#version 300 es
precision highp float;
precision highp int;
uniform highp sampler2D positions;
uniform highp sampler2D colors;
uniform highp usampler2D owners;
uniform highp sampler2D matrices;
uniform highp usampler2D metadata;
uniform vec2 scale;
uniform vec2 pan;
uniform float light;
uniform mat3 model;
out vec4 tint;
ivec2 address(uint n){return ivec2(int(n%4096u),int(n/4096u));}
void main(){
 uint triangle=uint(gl_VertexID)/3u;
 uint id=texelFetch(owners,address(triangle),0).r;
 uvec2 info=texelFetch(metadata,address(id),0).rg;
 uint vertex=info.x+(triangle-info.y)*3u+uint(gl_VertexID)%3u;
 vec2 p=texelFetch(positions,address(vertex),0).rg;
 vec4 color=texelFetch(colors,address(vertex),0);
 vec4 m=texelFetch(matrices,address(id*2u),0);
 vec4 translation=texelFetch(matrices,address(id*2u+1u),0);

 tint=vec4(mod(floor(color.a*255.0+0.5),2.0)<0.5?mix(vec3(1.0),vec3(0.12),light):color.rgb,1.0);
 gl_Position=vec4(mix((model*vec3(p,1.0)).xy,m.xy*p.x+m.zw*p.y+translation.xy,translation.z)*scale+pan,0.0,1.0);
}""",
                )
            val fs =
                shader(
                    GL_FRAGMENT_SHADER,
                    """#version 300 es
precision mediump float;
in vec4 tint;
out vec4 outColor;
void main(){outColor=tint;}
""",
                )
            program = glCreateProgram()
            glAttachShader(program, vs)
            glAttachShader(program, fs)
            glLinkProgram(program)
            glDeleteShader(vs)
            glDeleteShader(fs)
            val ok = IntArray(1)
            glGetProgramiv(program, GL_LINK_STATUS, ok, 0)
            check(ok[0] != 0) { glGetProgramInfoLog(program) }
            glUseProgram(program)
            for ((i, name) in
                listOf("positions", "colors", "owners", "matrices", "metadata")
                    .withIndex()) glUniform1i(glGetUniformLocation(program, name), i)
            check(glGetError() == GL_NO_ERROR)
            android.util.Log.i(
                "TadilatFill",
                "textureBytes=$allocatedBytes triangles=${starts.last()} commands=${commands.size}",
            )
        } catch (e: Throwable) {
            close()
            throw e
        }
    }

    private fun allocate(i: Int, format: Int, count: Int) {
        glActiveTexture(GL_TEXTURE0 + i)
        glBindTexture(GL_TEXTURE_2D, textures[i])
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
        glTexStorage2D(GL_TEXTURE_2D, 1, format, width, maxOf(1, (count + width - 1) / width))
        check(glGetError() == GL_NO_ERROR) { "GPU fill allocation failed" }
    }

    private fun upload(i: Int, row: Int, count: Int, format: Int, type: Int, data: ByteBuffer) {
        glActiveTexture(GL_TEXTURE0 + i)
        glBindTexture(GL_TEXTURE_2D, textures[i])
        val stride = data.remaining() / count
        val full = count / width
        val rest = count % width
        if (full > 0) glTexSubImage2D(GL_TEXTURE_2D, 0, 0, row, width, full, format, type, data)
        if (rest > 0) {
            val tail = data.duplicate().apply { position(data.position() + full * width * stride) }
            glTexSubImage2D(GL_TEXTURE_2D, 0, 0, row + full, rest, 1, format, type, tail.slice())
        }
        check(glGetError() == GL_NO_ERROR) { "GPU fill upload failed" }
    }

    private fun shader(type: Int, source: String): Int {
        val id = glCreateShader(type)
        glShaderSource(id, source)
        glCompileShader(id)
        val ok = IntArray(1)
        glGetShaderiv(id, GL_COMPILE_STATUS, ok, 0)
        check(ok[0] != 0) { glGetShaderInfoLog(id) }
        return id
    }

    fun draw(
        left: Float,
        bottom: Float,
        right: Float,
        top: Float,
        sx: Float,
        sy: Float,
        px: Float,
        py: Float,
        light: Float,
        drawRoot: (Int, Int) -> Unit,
    ) {
        glUseProgram(program)
        for (i in textures.indices) {
            glActiveTexture(GL_TEXTURE0 + i)
            glBindTexture(GL_TEXTURE_2D, textures[i])
        }
        glUniform2f(glGetUniformLocation(program, "scale"), sx, sy)
        glUniform2f(glGetUniformLocation(program, "pan"), px, py)
        glUniform1f(glGetUniformLocation(program, "light"), light)
        glUniformMatrix3fv(
            glGetUniformLocation(program, "model"),
            1,
            false,
            floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f),
            0,
        )
        // Root coordinates may be much larger than normalized block coordinates.
        // Keep root fills on the established vertex-attribute path, in painter order.
        var begin = -1
        var end = 0
        drawCalls = 0
        var rootFirst = 0
        var rootCount = 0
        fun flush() {
            if (begin >= 0 && end > begin) {
                glDrawArrays(GL_TRIANGLES, begin * 3, (end - begin) * 3)
                drawCalls++
            }
            begin = -1
        }
        fun flushRoot() {
            if (rootCount > 0) {
                drawRoot(rootFirst, rootCount)
                rootCount = 0
                glUseProgram(program)
            }
        }
        fun command(i: Int) {
            val c = commands[i]
            val b = if (c.instance < 0) c.tile else scene.blocks.placements[c.instance].bounds
            if (!b.intersects(left, bottom, right, top)) return
            if (c.instance < 0) {
                flush()
                if (rootCount > 0 && rootFirst + rootCount != c.tile.first) flushRoot()
                if (rootCount == 0) rootFirst = c.tile.first
                rootCount += c.tile.count
                return
            }
            flushRoot()
            if (begin >= 0 && end != starts[i]) flush()
            if (begin < 0) begin = starts[i]
            end = starts[i + 1]
        }
        scene.fillVisibility?.visit(left, bottom, right, top) { command(it) }
            ?: commands.indices.forEach { command(it) }
        flush()
        flushRoot()
    }

    fun close(delete: Boolean = true) {
        if (delete) {
            glDeleteTextures(textures.size, textures, 0)
            if (program != 0) glDeleteProgram(program)
        }
        textures.fill(0)
        program = 0
    }
}
