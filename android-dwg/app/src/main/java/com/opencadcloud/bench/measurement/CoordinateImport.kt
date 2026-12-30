package com.opencadcloud.bench

import java.io.InputStream
import java.nio.ByteBuffer
import java.util.Locale

/** Parsed points use the same normalized XY and drawing-unit Z as a manual pick. */
internal object CoordinateImport {
    const val MAX_BYTES = 256 * 1024
    class InvalidRow(val line: Int) : IllegalArgumentException()
    class TooManyRows : IllegalArgumentException()
    class FileTooLarge : IllegalArgumentException()
    data class Row(val sourceNo: String?, val point: MeasurePoint)
    data class Preview(val rows: List<Row>, val columns: String)

    private val spaces = Regex("\\s+")
    private val number = Regex("""[+-]?(?:\d+(?:[.,]\d*)?|[.,]\d+)(?:[eE][+-]?\d+)?""")

    fun read(input: InputStream, frame: List<Double>, existing: Int): List<Preview> {
        // SAF providers may omit or understate the stream size.
        val buffer = ByteArray(MAX_BYTES + 1)
        var size = 0
        while (size < buffer.size) {
            val count = input.read(buffer, size, buffer.size - size)
            if (count < 0) break
            require(count > 0)
            size += count
        }
        if (size > MAX_BYTES) throw FileTooLarge()
        val text = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(buffer, 0, size)).toString()
        return parse(text, frame, existing)
    }

    fun parse(text: String, frame: List<Double>, existing: Int): List<Preview> {
        require(frame.size == 3 && frame.all(Double::isFinite) && frame[2] > 0 && existing in 0..255)
        val lines = text.removePrefix("\uFEFF").lineSequence().withIndex()
            .filter { it.value.isNotBlank() }.take(257).toList()
        require(lines.isNotEmpty())
        val first = lines.first().value.trim(' ')
        val separator = when {
            '\t' in first -> '\t'
            ';' in first -> ';'
            // NCN may contain decimal commas. A CSV with spaces after commas is still CSV.
            first.trim().split(spaces).let { it.size in 3..4 && it.drop(1).all { s ->
                !s.endsWith(',') && (s.matches(number) || s == "-" || s == "—")
            } && !it.first().endsWith(',') } -> null
            ',' in first -> ','
            else -> null
        }
        val rows = lines.map { (index, raw) ->
            if (raw.length > 1024) throw InvalidRow(index + 1)
            val fields = if (separator == null) raw.trim().split(spaces) else split(raw, separator)
            if (fields.size !in 2..4 || fields.any { it.length > 80 || it.any(Char::isISOControl) })
                throw InvalidRow(index + 1)
            fields
        }
        val fields = rows.first()
        val names = fields.map {
            when (val key = it.uppercase(Locale.ROOT)) {
                "NO", "ID", "NOKTA", "NOKTA NO", "NAME", "POINT NAME", "AD", "ADI", "NOKTA ADI", "NOKTA İSMİ" -> "No"
                "KOT" -> "Z"
                else -> key
            }
        }
        val header = "X" in names && "Y" in names
        if (header && (names.distinct().size != names.size || names.any { it !in setOf("No","X","Y","Z") }))
            throw InvalidRow(lines.first().index + 1)
        val start = if (header) 1 else 0
        require(rows.size > start)
        if (existing + rows.size - start > 255) throw TooManyRows()
        val layouts = when {
            header -> listOf(names)
            fields.size == 2 -> listOf(listOf("X","Y"))
            fields.size == 4 -> listOf(listOf("No","X","Y","Z"))
            separator == null -> listOf(listOf("No","X","Y"))
            // Three unlabeled CSV fields may be either a numbered 2D point or an XYZ triple.
            else -> listOf(listOf("No","X","Y"), listOf("X","Y","Z"))
        }
        var badLine = 0
        val previews = layouts.mapNotNull { columns ->
            val points = mutableListOf<Row>()
            for (i in start until rows.size) {
                val row = rows[i]
                try {
                    require(row.size == columns.size)
                    fun field(key: String) = row.getOrNull(columns.indexOf(key))
                    fun coordinate(value: String): Double {
                        require(number.matches(value))
                        val d = value.replace(',', '.').toDouble()
                        require(d.isFinite() && xyValue(d).length <= 18)
                        return d
                    }
                    val east = coordinate(field("X")!!)
                    val north = coordinate(field("Y")!!)
                    val z = field("Z")?.takeUnless { it == "" || it == "-" || it == "—" }?.let(::coordinate)
                    // Headerless NCN Y (east), X (north) are DWG X,Y in the same order.
                    val point = MeasurePoint((east-frame[0])/frame[2], (north-frame[1])/frame[2], z)
                    require(point.x.isFinite() && point.y.isFinite())
                    val roundTrip = point.absoluteXY(frame)
                    require(kotlin.math.abs(roundTrip.x-east) < .00005 && kotlin.math.abs(roundTrip.y-north) < .00005)
                    val no = field("No")
                    require(no == null || no.isNotBlank())
                    points.add(Row(no, point))
                } catch (_: IllegalArgumentException) {
                    badLine = maxOf(badLine, lines[i].index + 1)
                    return@mapNotNull null
                }
            }
            Preview(points, columns.joinToString(" · "))
        }
        if (previews.isEmpty()) throw InvalidRow(badLine)
        return previews
    }

    /** Single-line CSV fields. A quote in a quoted field is escaped by doubling it. */
    private fun split(raw: String, separator: Char): List<String> {
        var quoted = false
        var closed = false
        val fields = mutableListOf<String>()
        val value = StringBuilder()
        var i = 0
        while (i < raw.length) {
            val c = raw[i++]
            when {
                c == '"' && quoted && raw.getOrNull(i) == '"' -> { value.append(c); i++ }
                c == '"' && quoted -> { quoted = false; closed = true }
                c == '"' && !closed && value.isBlank() -> quoted = true
                !quoted && c == separator -> { fields.add(value.toString().trim()); value.clear(); closed = false }
                c == '"' || (closed && !c.isWhitespace()) -> return emptyList()
                else -> value.append(c)
            }
        }
        if (quoted) return emptyList()
        fields.add(value.toString().trim())
        return fields
    }
}
