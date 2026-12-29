package com.opencadcloud.independent

import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/** Development-only stateless bridge. Library loading remains the host's job.
 * Result: version, unitsPerEm, glyph, coverage (0 missing/1 mapped/2 last-resort),
 * stored advance, stored left bearing, flags, command count; then five doubles
 * per command: verb (move/line/quadratic/close = 0/1/2/3), end x/y, control x/y.
 * Flags: 1 instructions, 2 grid-rounding requested, 4 metric inheritance,
 * 8 variable font, 16 variation sequences, 32 color/SVG/bitmap table presence.
 * These features are not evaluated. Mesh refuses alternate glyph presentation.
 * No shaping, scaling, paths opened, source writes or persistent native handles.
 */
object NativeFontBridge {
    /** Ordered edges: x0,y0,z0,x1,y1,z1. Transform is row-major affine 3x4;
     * tolerance is in transformed units. No layout, projection or triangulation.
     */
    @JvmStatic @Throws(IOException::class)
    fun mesh(glyph: FontGlyphResult, tolerance: Double,
             transform: DoubleArray = doubleArrayOf(1.0,0.0,0.0,0.0, 0.0,1.0,0.0,0.0, 0.0,0.0,1.0,0.0),
             edgeBudget: Int = 196608, cancellation: AtomicBoolean? = null): DoubleArray {
        fun checkpoint() { if (cancellation?.get() == true) throw java.util.concurrent.CancellationException("Glyph mesh cancelled") }
        checkpoint(); require(tolerance.isFinite() && tolerance > 0 && edgeBudget in 0..1000000)
        require(!glyph.hasAlternateGlyphTables) { "Color/SVG/bitmap glyph presentation is not implemented" }
        require(transform.size == 12)
        val matrix = transform.clone(); require(matrix.all { it.isFinite() })
        val packet = DoubleArray(glyph.commands.size * 5)
        glyph.commands.forEachIndexed { index, command ->
            checkpoint(); val p = index * 5
            packet[p] = command.verb.ordinal.toDouble(); packet[p+1] = command.x; packet[p+2] = command.y
            packet[p+3] = command.controlX; packet[p+4] = command.controlY
        }
        return meshNative(packet, matrix, tolerance, edgeBudget, cancellation)
    }
    /** Unshaped scalar batch; budget applies to the sum of all path commands.
     * No persistent native handle. Input array must be stable while copied.
     */
    @JvmStatic @Throws(IOException::class)
    fun glyphs(input: FontInput, scalars: IntArray, commandBudget: Int = 196608,
               cancellation: AtomicBoolean? = null): Array<DoubleArray> {
        require(scalars.size in 1..256)
        require(commandBudget in 0..196608)
        if (cancellation?.get() == true) throw java.util.concurrent.CancellationException("Font batch cancelled")
        val snapshot = scalars.clone()
        require(snapshot.all { it in 0..0x10ffff && it !in 0xd800..0xdfff })
        return decodeBatch(input.copyBytes(), snapshot, commandBudget, cancellation)
    }
    @JvmStatic @Throws(IOException::class)
    fun glyphResults(input: FontInput, scalars: IntArray, commandBudget: Int = 196608,
                     cancellation: AtomicBoolean? = null): List<FontGlyphResult> {
        val packets = glyphs(input, scalars, commandBudget, cancellation)
        return java.util.Collections.unmodifiableList(packets.map { FontGlyphResult.decode(it, commandBudget, cancellation) })
    }
    @JvmStatic @Throws(IOException::class)
    fun glyphResult(input: FontInput, scalar: Int, commandBudget: Int = 196608,
                    cancellation: AtomicBoolean? = null): FontGlyphResult =
        FontGlyphResult.decode(glyph(input, scalar, commandBudget, cancellation), commandBudget, cancellation)
    @JvmStatic @Throws(IOException::class)
    fun glyph(input: FontInput, scalar: Int, commandBudget: Int = 196608,
              cancellation: AtomicBoolean? = null): DoubleArray {
        require(scalar in 0..0x10ffff && scalar !in 0xd800..0xdfff)
        require(commandBudget in 0..196608)
        if (cancellation?.get() == true) throw java.util.concurrent.CancellationException("Font glyph cancelled")
        return decode(input.copyBytes(), scalar, commandBudget, cancellation)
    }
    @JvmStatic private external fun decode(bytes: ByteArray, scalar: Int, commandBudget: Int,
                                          cancellation: AtomicBoolean?): DoubleArray
    @JvmStatic private external fun decodeBatch(bytes: ByteArray, scalars: IntArray, commandBudget: Int,
                                               cancellation: AtomicBoolean?): Array<DoubleArray>
    @JvmStatic private external fun meshNative(commands: DoubleArray, transform: DoubleArray, tolerance: Double,
                                              edgeBudget: Int, cancellation: AtomicBoolean?): DoubleArray
}
