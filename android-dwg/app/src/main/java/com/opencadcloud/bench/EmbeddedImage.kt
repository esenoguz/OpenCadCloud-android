package com.opencadcloud.bench

import android.opengl.GLES20.*
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

data class EmbeddedImage(
    val width: Int,
    val height: Int,
    val vertices: ByteBuffer,
    val pixels: ByteBuffer,
) {
    companion object {
        fun read(file: File): List<EmbeddedImage> {
            if (!file.isFile) return emptyList()
            return RandomAccessFile(file, "r").use { f ->
                fun integer() = Integer.reverseBytes(f.readInt())
                require(integer() == 0x43474931)
                val count = integer()
                require(count in 0..100000)
                val result =
                    List(count) {
                        val w = integer()
                        val h = integer()
                        val n = integer()
                        require(
                            w > 0 &&
                                h > 0 &&
                                w.toLong() * h <= 32L * 1024 * 1024 &&
                                n >= 0 &&
                                n % 3 == 0
                        )
                        val size = n.toLong() * 16
                        val pixelSize = w.toLong() * h * 4
                        require(
                            size < Int.MAX_VALUE && size + pixelSize <= f.length() - f.filePointer
                        )
                        val v =
                            if (size == 0L) ByteBuffer.allocateDirect(0)
                            else
                                f.channel
                                    .map(FileChannel.MapMode.READ_ONLY, f.filePointer, size)
                                    .order(ByteOrder.nativeOrder())
                        f.seek(f.filePointer + size)
                        val pixels =
                            f.channel.map(FileChannel.MapMode.READ_ONLY, f.filePointer, pixelSize)
                        f.seek(f.filePointer + pixelSize)
                        EmbeddedImage(w, h, v, pixels)
                    }
                require(f.filePointer == f.length())
                result
            }
        }
    }
}

/** Original straight-RGBA pixels; bounded LRU textures survive pans. Ordered
 * callers may filter premultiplied samples, with original neighbour gutters. */
class EmbeddedImageBatch(private val images: List<EmbeddedImage>, private val filtered: Boolean = false) {
    // LRU keys use identity: texture IDs and ByteBuffer positions change during
    // uploads/draws and therefore cannot participate in equality or hashing.
    private class Tile(
        val imageIndex: Int,
        val image: EmbeddedImage,
        val x: Int,
        val y: Int,
        val w: Int,
        val h: Int,
        val vertices: ByteBuffer,
        var texture: Int = 0,
    )

    private val tiles = mutableListOf<Tile>()
    private val resident = LinkedHashSet<Tile>()
    private var allocated = 0L
    private val budget = 32L * 1024 * 1024

    private fun shader(kind: Int, source: String): Int {
        val s = glCreateShader(kind)
        glShaderSource(s, source)
        glCompileShader(s)
        val ok = IntArray(1)
        glGetShaderiv(s, GL_COMPILE_STATUS, ok, 0)
        check(ok[0] != 0) { glGetShaderInfoLog(s) }
        return s
    }

    private val program: Int

    init {
        val v =
            shader(
                GL_VERTEX_SHADER,
                "attribute vec2 p; attribute vec2 uv; varying vec2 t; uniform vec2 scale; uniform vec2 pan; void main(){t=uv;gl_Position=vec4(p*scale+pan,0.,1.);}",
            )
        val f =
            shader(
                GL_FRAGMENT_SHADER,
                """
                precision highp float;
                varying vec2 t; uniform sampler2D bitmap;
                uniform vec2 textureSize; uniform float filtered;
                vec4 samplePremult(vec2 uv) { vec4 c=texture2D(bitmap,uv); return vec4(c.rgb*c.a,c.a); }
                void main(){
                    if(filtered<0.5) { gl_FragColor=texture2D(bitmap,t); return; }
                    vec2 p=t*textureSize-0.5; vec2 f=fract(p);
                    vec2 base=(floor(p)+0.5)/textureSize; vec2 d=1.0/textureSize;
                    vec4 a=mix(samplePremult(base),samplePremult(base+vec2(d.x,0.0)),f.x);
                    vec4 b=mix(samplePremult(base+vec2(0.0,d.y)),samplePremult(base+d),f.x);
                    gl_FragColor=mix(a,b,f.y);
                }
                """.trimIndent(),
            )
        program = glCreateProgram()
        glAttachShader(program, v)
        glAttachShader(program, f)
        glLinkProgram(program)
        glDeleteShader(v)
        glDeleteShader(f)
        val max = IntArray(1)
        glGetIntegerv(GL_MAX_TEXTURE_SIZE, max, 0)
        val step = minOf(2048, max[0] - if (filtered) 2 else 0)
        require(step > 0)
        for ((imageIndex, image) in images.withIndex()) for (y in 0 until image.height step step) for (x in
            0 until image.width step step) {
            val w = minOf(step, image.width - x)
            val h = minOf(step, image.height - y)
            // One original neighbour texel on each interior edge makes manual
            // bilinear filtering continuous across independently resident tiles.
            val uploadX = if (filtered) maxOf(0, x - 1) else x
            val uploadY = if (filtered) maxOf(0, y - 1) else y
            val uploadW = (if (filtered) minOf(image.width, x + w + 1) else x + w) - uploadX
            val uploadH = (if (filtered) minOf(image.height, y + h + 1) else y + h) - uploadY
            val output = ArrayList<Float>()
            val limits =
                floatArrayOf(
                    x.toFloat() / image.width,
                    (x + w).toFloat() / image.width,
                    y.toFloat() / image.height,
                    (y + h).toFloat() / image.height,
                )
            for (start in 0 until image.vertices.limit() step 48) {
                var poly =
                    List(3) { i ->
                        FloatArray(4) { k -> image.vertices.getFloat(start + i * 16 + k * 4) }
                    }
                for (edge in 0..3) {
                    val axis = if (edge < 2) 2 else 3
                    val bound = limits[edge]
                    val positive = edge % 2 == 0
                    val next = ArrayList<FloatArray>()
                    if (poly.isEmpty()) break
                    for (i in poly.indices) {
                        val a = poly[i]
                        val b = poly[(i + 1) % poly.size]
                        val insideA = if (positive) a[axis] >= bound else a[axis] <= bound
                        val insideB = if (positive) b[axis] >= bound else b[axis] <= bound
                        if (insideA) next.add(a)
                        if (insideA != insideB) {
                            val t = (bound - a[axis]) / (b[axis] - a[axis])
                            next.add(FloatArray(4) { a[it] + (b[it] - a[it]) * t })
                        }
                    }
                    poly = next
                }
                for (i in 2 until poly.size) for (p in listOf(poly[0], poly[i - 1], poly[i])) {
                    output.add(p[0])
                    output.add(p[1])
                    output.add((p[2] * image.width - uploadX) / uploadW)
                    output.add((p[3] * image.height - uploadY) / uploadH)
                }
            }
            if (output.isNotEmpty()) {
                val data = ByteBuffer.allocateDirect(output.size * 4).order(ByteOrder.nativeOrder())
                output.forEach { data.putFloat(it) }
                data.flip()
                tiles.add(Tile(imageIndex, image, uploadX, uploadY, uploadW, uploadH, data))
            }
        }
    }

    fun close(delete: Boolean = true) {
        if (delete) {
            resident.forEach { glDeleteTextures(1, intArrayOf(it.texture), 0) }
            glDeleteProgram(program)
        }
        resident.clear()
        tiles.clear()
        allocated = 0
    }

    fun draw(sx: Float, sy: Float, px: Float, py: Float) {
        drawSelected(null, sx, sy, px, py)
    }

    /** Draw one source image at its ordered scene position. The caller restores
     * vector program/attributes afterwards, as with draw(). Original pixels and
     * source bytes are retained. Filtering, when enabled, premultiplies each
     * sample before interpolation. Blend state is restored before vectors. */
    fun drawImage(index: Int, sx: Float, sy: Float, px: Float, py: Float) {
        require(index in images.indices) { "Invalid source image index" }
        val enabled = glIsEnabled(GL_BLEND)
        val names = intArrayOf(GL_BLEND_SRC_RGB, GL_BLEND_DST_RGB,
            GL_BLEND_SRC_ALPHA, GL_BLEND_DST_ALPHA, GL_BLEND_EQUATION_RGB,
            GL_BLEND_EQUATION_ALPHA)
        val saved = IntArray(names.size)
        for (i in names.indices) glGetIntegerv(names[i], saved, i)
        try {
            glEnable(GL_BLEND)
            glBlendEquationSeparate(GL_FUNC_ADD, GL_FUNC_ADD)
            glBlendFuncSeparate(if (filtered) GL_ONE else GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA,
                GL_ONE, GL_ONE_MINUS_SRC_ALPHA)
            drawSelected(index, sx, sy, px, py)
        } finally {
            glBlendFuncSeparate(saved[0], saved[1], saved[2], saved[3])
            glBlendEquationSeparate(saved[4], saved[5])
            if (!enabled) glDisable(GL_BLEND)
        }
    }

    private fun drawSelected(imageIndex: Int?, sx: Float, sy: Float, px: Float, py: Float) {
        glUseProgram(program)
        glUniform2f(glGetUniformLocation(program, "scale"), sx, sy)
        glUniform2f(glGetUniformLocation(program, "pan"), px, py)
        glUniform1i(glGetUniformLocation(program, "bitmap"), 0)
        glUniform1f(glGetUniformLocation(program, "filtered"), if (filtered) 1f else 0f)
        glActiveTexture(GL_TEXTURE0)
        glBindBuffer(GL_ARRAY_BUFFER, 0)
        val a = glGetAttribLocation(program, "p")
        val u = glGetAttribLocation(program, "uv")
        glEnableVertexAttribArray(a)
        glEnableVertexAttribArray(u)
        for (tile in tiles) {
            if (imageIndex != null && tile.imageIndex != imageIndex) continue
            var l = Float.POSITIVE_INFINITY
            var b = l
            var r = Float.NEGATIVE_INFINITY
            var t = r
            for (i in 0 until tile.vertices.limit() step 16) {
                val x = tile.vertices.getFloat(i) * sx + px
                val y = tile.vertices.getFloat(i + 4) * sy + py
                l = minOf(l, x)
                r = maxOf(r, x)
                b = minOf(b, y)
                t = maxOf(t, y)
            }
            if (r < -1 || l > 1 || t < -1 || b > 1) continue
            if (tile.texture == 0) {
                val bytes = tile.w.toLong() * tile.h * 4
                while (allocated + bytes > budget && resident.isNotEmpty()) {
                    val old = resident.first()
                    resident.remove(old)
                    glDeleteTextures(1, intArrayOf(old.texture), 0)
                    old.texture = 0
                    allocated -= old.w.toLong() * old.h * 4
                }
                val pixels = ByteBuffer.allocateDirect(bytes.toInt())
                val source = tile.image.pixels.duplicate()
                for (y in tile.y until tile.y + tile.h) {
                    source.limit(source.capacity())
                    source.position((y * tile.image.width + tile.x) * 4)
                    source.limit(source.position() + tile.w * 4)
                    pixels.put(source)
                }
                pixels.flip()
                val id = IntArray(1)
                glGenTextures(1, id, 0)
                tile.texture = id[0]
                glBindTexture(GL_TEXTURE_2D, id[0])
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST)
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST)
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE)
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
                glTexImage2D(
                    GL_TEXTURE_2D,
                    0,
                    GL_RGBA,
                    tile.w,
                    tile.h,
                    0,
                    GL_RGBA,
                    GL_UNSIGNED_BYTE,
                    pixels,
                )
                allocated += bytes
            }
            resident.remove(tile)
            resident.add(tile)
            glBindTexture(GL_TEXTURE_2D, tile.texture)
            glUniform2f(glGetUniformLocation(program, "textureSize"), tile.w.toFloat(), tile.h.toFloat())
            tile.vertices.position(0)
            glVertexAttribPointer(a, 2, GL_FLOAT, false, 16, tile.vertices)
            tile.vertices.position(8)
            glVertexAttribPointer(u, 2, GL_FLOAT, false, 16, tile.vertices)
            glDrawArrays(GL_TRIANGLES, 0, tile.vertices.limit() / 16)
        }
        glDisableVertexAttribArray(a)
        glDisableVertexAttribArray(u)
    }
}
