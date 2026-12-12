package com.opencadcloud.bench

import android.opengl.GLES20.*
import java.nio.ByteBuffer

/** Draws one glyph into a target whose stencil attachment is caller-owned scratch.
 * Fans are signed, projected XY/RGBA triangles. Cover is a projected rectangle.
 * This clears stencil contents; it restores GL state, not prior stencil pixels. */
internal class WindingFillRenderer(private val renderer: PacketRenderer) {
    fun draw(fans: ByteBuffer, cover: ByteBuffer, light: Float): Boolean {
        // GpuPages consumes [0, limit), so position must not hide triangles from
        // the accumulator-capacity check. Reject before changing any GL state.
        for (data in listOf(fans, cover)) require(data.position() == 0 && data.isDirect &&
            data.order() == java.nio.ByteOrder.nativeOrder())
        require(fans.remaining() % 36 == 0 && cover.remaining() == 72 && light.isFinite())
        fun integer(key: Int): Int = IntArray(1).also { glGetIntegerv(key, it, 0) }[0]
        val bits = integer(GL_STENCIL_BITS).coerceAtMost(8)
        require(bits > 0 && fans.remaining() / 36 < (1 shl bits)) { "Insufficient winding accumulator" }
        require(!glIsEnabled(GL_STENCIL_TEST)) { "Stencil already in use" }
        if (!renderer.prepare()) return false
        val keys = intArrayOf(GL_STENCIL_FUNC, GL_STENCIL_REF, GL_STENCIL_VALUE_MASK,
            GL_STENCIL_WRITEMASK, GL_STENCIL_FAIL, GL_STENCIL_PASS_DEPTH_FAIL, GL_STENCIL_PASS_DEPTH_PASS,
            GL_STENCIL_BACK_FUNC, GL_STENCIL_BACK_REF, GL_STENCIL_BACK_VALUE_MASK,
            GL_STENCIL_BACK_WRITEMASK, GL_STENCIL_BACK_FAIL, GL_STENCIL_BACK_PASS_DEPTH_FAIL, GL_STENCIL_BACK_PASS_DEPTH_PASS)
        val saved = keys.map { integer(it) }
        val capabilities = intArrayOf(GL_DEPTH_TEST, GL_CULL_FACE, GL_SCISSOR_TEST, GL_BLEND)
        val enabled = capabilities.map { glIsEnabled(it) }
        val colorMask = BooleanArray(4); glGetBooleanv(GL_COLOR_WRITEMASK, colorMask, 0)
        val clear = integer(GL_STENCIL_CLEAR_VALUE)
        try {
            capabilities.forEach { glDisable(it) }
            glEnable(GL_STENCIL_TEST); glStencilMask(0xff); glClearStencil(0)
            glClear(GL_STENCIL_BUFFER_BIT); glColorMask(false, false, false, false)
            glStencilFunc(GL_ALWAYS, 0, 0xff)
            glStencilOpSeparate(GL_FRONT, GL_KEEP, GL_KEEP, GL_INCR_WRAP)
            glStencilOpSeparate(GL_BACK, GL_KEEP, GL_KEEP, GL_DECR_WRAP)
            if (!renderer.drawProjectedFill(fans, light)) return false
            glColorMask(colorMask[0], colorMask[1], colorMask[2], colorMask[3])
            if (enabled[3]) glEnable(GL_BLEND)
            if (enabled[2]) glEnable(GL_SCISSOR_TEST)
            glStencilMask(0); glStencilFunc(GL_NOTEQUAL, 0, 0xff)
            glStencilOp(GL_KEEP, GL_KEEP, GL_KEEP)
            return renderer.drawProjectedFill(cover, light)
        } finally {
            glColorMask(colorMask[0], colorMask[1], colorMask[2], colorMask[3])
            for ((index, face) in intArrayOf(GL_FRONT, GL_BACK).withIndex()) {
                val at = index * 7
                glStencilFuncSeparate(face, saved[at], saved[at + 1], saved[at + 2])
                glStencilMaskSeparate(face, saved[at + 3])
                glStencilOpSeparate(face, saved[at + 4], saved[at + 5], saved[at + 6])
            }
            glClearStencil(clear); glDisable(GL_STENCIL_TEST)
            capabilities.forEachIndexed { i, cap -> if (enabled[i]) glEnable(cap) else glDisable(cap) }
        }
    }
}
