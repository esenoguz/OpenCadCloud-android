package com.opencadcloud.independent

import java.util.Collections
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

class FontGlyphResult private constructor(
    val unitsPerEm: Int, val glyph: Int, val coverage: Coverage,
    val storedAdvance: Int, val storedLeftBearing: Int, val unevaluatedFlags: Int,
    val commands: List<Command>
) {
    /** Font-level color/SVG/bitmap presence; glyph-level presentation is unevaluated. */
    val hasAlternateGlyphTables: Boolean get() = unevaluatedFlags and 32 != 0
    enum class Coverage { MISSING, MAPPED, LAST_RESORT }
    enum class Verb { MOVE, LINE, QUADRATIC, CLOSE }
    data class Command(val verb: Verb, val x: Double, val y: Double,
                       val controlX: Double, val controlY: Double)
    companion object {
        /** Caller must not mutate packet concurrently. No packet storage escapes. */
        fun decode(packet: DoubleArray, budget: Int = 196608,
                   cancellation: AtomicBoolean? = null): FontGlyphResult {
            fun checkpoint() { if (cancellation?.get() == true) throw CancellationException("Font result cancelled") }
            checkpoint()
            require(budget in 0..196608 && packet.size >= 8 && packet.size <= 8 + budget * 5)
            fun integer(index: Int, low: Int, high: Int): Int {
                val value = packet[index]
                require(value.isFinite() && value >= low && value <= high && value == value.toInt().toDouble())
                return value.toInt()
            }
            require(packet[0] == 1.0)
            val units = integer(1, 16, 16384); val glyph = integer(2, 0, 65534)
            val coverage = Coverage.entries[integer(3, 0, 2)]
            require((glyph == 0) == (coverage == Coverage.MISSING))
            val advance = integer(4, 0, 65535); val bearing = integer(5, -32768, 32767)
            val flags = integer(6, 0, 63); val count = integer(7, 0, budget)
            require(packet.size == 8 + count * 5)
            val commands = ArrayList<Command>(count)
            var open = false; var startX = 0.0; var startY = 0.0
            repeat(count) { index ->
                checkpoint(); val p = 8 + index * 5
                val verb = Verb.entries[integer(p, 0, 3)]
                val x = packet[p + 1]; val y = packet[p + 2]
                val cx = packet[p + 3]; val cy = packet[p + 4]
                require(x.isFinite() && y.isFinite() && cx.isFinite() && cy.isFinite())
                when (verb) {
                    Verb.MOVE -> { require(!open); open = true; startX = x; startY = y }
                    Verb.CLOSE -> { require(open && x == startX && y == startY); open = false }
                    else -> require(open)
                }
                if (verb != Verb.QUADRATIC) require(cx == 0.0 && cy == 0.0)
                commands.add(Command(verb, x, y, cx, cy))
            }
            require(!open); checkpoint()
            return FontGlyphResult(units, glyph, coverage, advance, bearing, flags,
                Collections.unmodifiableList(commands))
        }
    }
}
