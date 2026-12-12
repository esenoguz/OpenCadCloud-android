package com.opencadcloud.bench

import android.opengl.GLES20.*
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** One bounded GPU image used only while moving; the authoritative scene stays unchanged. */
internal class GestureFrame {
    private var texture = 0
    private var framebuffer = 0
    private var overscan = 1f
    private var textureWidth = 0
    private var textureHeight = 0
    private var program = 0
    private var width = 0
    private var height = 0
    private var zoom = 0f
    private var x = 0f
    private var y = 0f
    private var coverage: FrameCoverage? = null
    private var authoritative = false

    fun matchesExact(w: Int, h: Int, z: Float, px: Float, py: Float) =
        authoritative &&
            coverage != null &&
            w == width &&
            h == height &&
            z == zoom &&
            px == x &&
            py == y

    private val quad =
        ByteBuffer.allocateDirect(16 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(floatArrayOf(-1f, -1f, 0f, 0f, 1f, -1f, 1f, 0f, -1f, 1f, 0f, 1f, 1f, 1f, 1f, 1f))
            flip()
        }

    fun invalidate() {
        coverage = null
        authoritative = false
    }

    fun close(delete: Boolean = true) {
        if (delete) {
            if (texture != 0) glDeleteTextures(1, intArrayOf(texture), 0)
            if (framebuffer != 0) glDeleteFramebuffers(1, intArrayOf(framebuffer), 0)
            if (program != 0) glDeleteProgram(program)
        }
        texture = 0
        framebuffer = 0
        program = 0
        width = 0
        height = 0
        textureWidth = 0
        textureHeight = 0
        invalidate()
    }

    /** Overscan retains geometry just outside the screen for safe panning. */
    fun begin(w: Int, h: Int): Float {
        invalidate()
        val max = IntArray(1)
        glGetIntegerv(GL_MAX_TEXTURE_SIZE, max, 0)
        if (w <= 0 || h <= 0) return 1f
        val factor =
            minOf(
                1.5f,
                max[0].toFloat() / w,
                max[0].toFloat() / h,
                kotlin.math.sqrt(32f * 1024 * 1024 / (w.toFloat() * h * 4)),
            )
        if (factor < 1.1f || !prepareProgram()) return 1f
        // An even border keeps the center viewport aligned with original pixels.
        val borderX = ((w * (factor - 1) / 2).toInt() / 2) * 2
        val borderY = ((h * (factor - 1) / 2).toInt() / 2) * 2
        val tw = w + 2 * borderX
        val th = h + 2 * borderY
        if (texture == 0) {
            val ids = IntArray(1)
            glGenTextures(1, ids, 0)
            texture = ids[0]
        }
        glActiveTexture(GL_TEXTURE0)
        glBindTexture(GL_TEXTURE_2D, texture)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
        if (textureWidth != tw || textureHeight != th)
            glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, tw, th, 0, GL_RGBA, GL_UNSIGNED_BYTE, null)
        if (framebuffer == 0) {
            val ids = IntArray(1)
            glGenFramebuffers(1, ids, 0)
            framebuffer = ids[0]
        }
        glBindFramebuffer(GL_FRAMEBUFFER, framebuffer)
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, texture, 0)
        if (
            glCheckFramebufferStatus(GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE ||
                glGetError() != GL_NO_ERROR
        ) {
            glBindFramebuffer(GL_FRAMEBUFFER, 0)
            close()
            return 1f
        }
        textureWidth = tw
        textureHeight = th
        width = w
        height = h
        overscan = tw.toFloat() / w
        glViewport(0, 0, tw, th)
        return overscan
    }

    val verticalOverscan
        get() = textureHeight.toFloat() / height

    fun finish(z: Float, px: Float, py: Float, scene: FrameCoverage, fullDetail: Boolean = false) {
        zoom = z
        x = px
        y = py
        authoritative = fullDetail
        val aspect = width.toFloat() / height
        val sx = z / maxOf(1f, aspect)
        val sy = sx * aspect
        coverage =
            FrameCoverage(
                (-overscan - px) / sx,
                (-verticalOverscan - py) / sy,
                (overscan - px) / sx,
                (verticalOverscan - py) / sy,
            )
        glBindFramebuffer(GL_FRAMEBUFFER, 0)
        glViewport(0, 0, width, height)
        draw(width, height, z, px, py, scene)
    }

    private fun prepareProgram(): Boolean {
        if (program == 0) {
            fun shader(type: Int, source: String): Int {
                val id = glCreateShader(type)
                glShaderSource(id, source)
                glCompileShader(id)
                return id
            }
            val vs =
                shader(
                    GL_VERTEX_SHADER,
                    "attribute vec2 p;attribute vec2 uv;uniform vec4 camera;varying vec2 t;void main(){t=uv;gl_Position=vec4(p*camera.xy+camera.zw,0.,1.);}",
                )
            val fs =
                shader(
                    GL_FRAGMENT_SHADER,
                    "precision highp float;uniform sampler2D image;varying vec2 t;void main(){gl_FragColor=texture2D(image,t);}",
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
                close()
                return false
            }
        }
        return true
    }

    fun draw(w: Int, h: Int, z: Float, px: Float, py: Float, scene: FrameCoverage): Boolean {
        val old = coverage ?: return false
        val ratio = z / zoom
        if (w != width || h != height || ratio !in .75f..1.35f) return false
        val current = FrameCoverage.viewport(w, h, z, px, py)
        if (!old.contains(current) && !old.contains(scene)) return false
        if (!prepareProgram()) return false
        glUseProgram(program)
        glUniform4f(
            glGetUniformLocation(program, "camera"),
            ratio * overscan,
            ratio * verticalOverscan,
            px - ratio * x,
            py - ratio * y,
        )
        glActiveTexture(GL_TEXTURE0)
        glBindTexture(GL_TEXTURE_2D, texture)
        glUniform1i(glGetUniformLocation(program, "image"), 0)
        glBindBuffer(GL_ARRAY_BUFFER, 0)
        val p = glGetAttribLocation(program, "p")
        val uv = glGetAttribLocation(program, "uv")
        quad.position(0)
        glEnableVertexAttribArray(p)
        glVertexAttribPointer(p, 2, GL_FLOAT, false, 16, quad)
        quad.position(2)
        glEnableVertexAttribArray(uv)
        glVertexAttribPointer(uv, 2, GL_FLOAT, false, 16, quad)
        glDrawArrays(GL_TRIANGLE_STRIP, 0, 4)
        glDisableVertexAttribArray(p)
        glDisableVertexAttribArray(uv)
        return true
    }
}
