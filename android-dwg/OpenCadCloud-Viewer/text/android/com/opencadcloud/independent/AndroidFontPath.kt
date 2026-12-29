package com.opencadcloud.independent

import android.graphics.Path
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

/** Mechanical path adapter, in design units with Android's downward Y axis.
 * The drawing owner applies scale/placement; no font parsing or layout here.
 */
object AndroidFontPath {
    /** Planar native edges only. Caller must keep the array stable during use. */
    fun fromEdges(edges: DoubleArray, cancellation: AtomicBoolean? = null): Path {
        require(edges.size % 6 == 0 && edges.size <= 6000000)
        fun checkpoint() { if (cancellation?.get() == true) throw CancellationException("Font mesh path cancelled") }
        fun value(number: Double): Float = number.toFloat().also { require(it.isFinite()) }
        checkpoint(); val path = Path().apply { fillType = Path.FillType.WINDING }
        var open = false; var sx = 0.0; var sy = 0.0; var lastX = 0.0; var lastY = 0.0
        for (p in edges.indices step 6) {
            checkpoint(); require(edges[p+2] == 0.0 && edges[p+5] == 0.0)
            val x = edges[p]; val y = edges[p+1]; val endX = edges[p+3]; val endY = edges[p+4]
            val ax = value(x); val ay = value(-y); val bx = value(endX); val by = value(-endY)
            if (!open) { sx = x; sy = y; path.moveTo(ax, ay); open = true }
            else require(lastX == x && lastY == y) { "Broken font mesh contour" }
            path.lineTo(bx, by); lastX = endX; lastY = endY
            if (endX == sx && endY == sy) { path.close(); open = false }
        }
        require(!open) { "Unclosed font mesh contour" }; checkpoint(); return path
    }
    fun create(glyph: FontGlyphResult, cancellation: AtomicBoolean? = null): Path {
        fun checkpoint() { if (cancellation?.get() == true) throw CancellationException("Font path cancelled") }
        fun value(number: Double): Float = number.toFloat().also { require(it.isFinite()) }
        checkpoint()
        require(!glyph.hasAlternateGlyphTables) { "Color/SVG/bitmap glyph presentation is not implemented" }
        val path = Path().apply { fillType = Path.FillType.WINDING }
        for (command in glyph.commands) {
            checkpoint()
            val x = value(command.x); val y = value(-command.y)
            when (command.verb) {
                FontGlyphResult.Verb.MOVE -> path.moveTo(x, y)
                FontGlyphResult.Verb.LINE -> path.lineTo(x, y)
                FontGlyphResult.Verb.QUADRATIC -> path.quadTo(value(command.controlX), value(-command.controlY), x, y)
                FontGlyphResult.Verb.CLOSE -> path.close()
            }
        }
        checkpoint(); return path
    }
}
