package com.opencadcloud.bench

/** Plain readable fallback for CAD formatting; original strings remain in the DWG. */
object DwgText {
    fun plain(raw: String): String {
        var value =
            raw.replace(Regex("(?i)%%d"), "°")
                .replace(Regex("(?i)%%p"), "±")
                .replace(Regex("(?i)%%c"), "Ø")
        value =
            Regex("\\\\U\\+([0-9a-fA-F]{4})").replace(value) {
                it.groupValues[1].toInt(16).toChar().toString()
            }
        val out = StringBuilder()
        var i = 0
        while (i < value.length) {
            val c = value[i++]
            if (c == '{' || c == '}') continue
            if (c != '\\' || i == value.length) {
                out.append(c)
                continue
            }
            when (val command = value[i++]) {
                'P',
                'X' -> out.append('\n')
                '~' -> out.append(' ')
                '\\',
                '{',
                '}' -> out.append(command)
                'L',
                'l',
                'O',
                'o',
                'K',
                'k' -> Unit
                'S' -> {
                    val end = value.indexOf(';', i).let { if (it < 0) value.length else it }
                    out.append(value.substring(i, end).replace('^', '/').replace('#', '/'))
                    i = minOf(end + 1, value.length)
                }
                'A',
                'C',
                'c',
                'F',
                'f',
                'H',
                'Q',
                'T',
                'W',
                'p' -> {
                    val end = value.indexOf(';', i)
                    if (end >= 0) i = end + 1
                }
                else -> {
                    out.append('\\')
                    out.append(command)
                }
            }
        }
        return out.toString()
    }
}
