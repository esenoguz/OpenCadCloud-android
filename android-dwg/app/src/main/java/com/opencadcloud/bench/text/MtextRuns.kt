package com.opencadcloud.bench

// DWG font paths are identifiers only. Never open a path supplied by a drawing.
internal fun cadFontName(filename: String): String =
    filename.substringAfterLast('\\').substringAfterLast('/').trim()
        .lowercase(java.util.Locale.ROOT).removeSuffix(".shx")

/** Scoped MTEXT presentation. Color is ACI, or -(trueColor + 1); 0 inherits. */
object MtextRuns {
    private val caretCode = Regex("\\^([ -~])")
    private val control = Regex("[\u0000-\u0008\u000b-\u001f]")

    fun decodeControls(raw: String): String {
        if (raw.none { it == '^' || it < ' ' }) return raw
        return caretCode
            .replace(raw) { ((it.groupValues[1][0].code - 64 + 126) % 126).toChar().toString() }
            .replace("\r\n", "\n")
            .replace(control, " ")
    }

    fun nextTab(position: Float, height: Float): Float {
        require(position.isFinite() && height.isFinite() && height > 0)
        val interval = 4 * height
        return (kotlin.math.floor(position / interval + 1e-7f) + 1) * interval
    }

    data class Style(
        val width: Float = 1f,
        val height: Float = 1f,
        val tracking: Float = 1f,
        val color: Int = 0,
        val bold: Boolean = false,
        val italic: Boolean = false,
        val font: String? = null,
    )

    data class Run(val text: String, val style: Style)

    fun parse(input: String, baseHeight: Float = 1f): List<Run> {
        // Ordinary labels need neither a formatting stack nor a second text buffer.
        if (input.isNotEmpty() && input.none {
                it < ' ' || it == '^' || it == '\\' || it == '{' || it == '}' || it == '%'
            }) return listOf(Run(input, Style()))
        val raw = decodeControls(input)
        val runs = mutableListOf<Run>()
        val stack = java.util.ArrayDeque<Style>()
        var style = Style()
        val text = StringBuilder()
        fun flush() {
            if (text.isNotEmpty()) {
                runs.add(Run(DwgText.plain(text.toString()), style))
                text.clear()
            }
        }
        var i = 0
        while (i < raw.length) {
            val c = raw[i++]
            if (c == '{') {
                flush()
                stack.push(style)
                continue
            }
            if (c == '}') {
                flush()
                if (stack.isNotEmpty()) style = stack.pop()
                continue
            }
            if (c != '\\' || i >= raw.length) {
                text.append(c)
                continue
            }
            val command = raw[i++]
            when (command) {
                '\\',
                '{',
                '}' -> {
                    text.append('\\').append(command)
                }
                'P',
                'X' -> text.append('\n')
                '~' -> text.append(' ')
                'U' -> {
                    text.append("\\U")
                }
                'L',
                'l',
                'O',
                'o',
                'K',
                'k' -> Unit
                else -> {
                    val end = raw.indexOf(';', i)
                    if (end < 0) {
                        text.append('\\').append(command)
                        continue
                    }
                    val value = raw.substring(i, end)
                    i = end + 1
                    when (command) {
                        'W',
                        'H',
                        'T',
                        'C',
                        'c',
                        'f',
                        'F' -> {
                            flush()
                            val number = when (command) {
                                'W', 'H', 'T' -> value.removeSuffix("x").toFloatOrNull()
                                else -> null
                            }
                            style =
                                when (command) {
                                    'W' ->
                                        if (number != null && number.isFinite() && number > 0)
                                            style.copy(width = number.coerceIn(.01f, 100f))
                                        else style
                                    'H' ->
                                        if (number != null && number.isFinite() && number > 0)
                                            style.copy(
                                                height =
                                                    (if (value.endsWith("x")) number
                                                        else
                                                            number /
                                                                baseHeight.coerceAtLeast(.0001f))
                                                        .coerceIn(.01f, 100f)
                                            )
                                        else style
                                    'T' ->
                                        if (number != null && number.isFinite() && number > 0)
                                            style.copy(tracking = number.coerceIn(.1f, 10f))
                                        else style
                                    'C' ->
                                        value
                                            .toIntOrNull()
                                            ?.takeIf { it in 1..255 }
                                            ?.let { style.copy(color = it) } ?: style
                                    'c' ->
                                        value
                                            .toIntOrNull()
                                            ?.takeIf { it in 0..0xffffff }
                                            ?.let { bgr ->
                                                // Inline MTEXT stores red in the least significant byte.
                                                val rgb = Integer.reverseBytes(bgr) ushr 8
                                                style.copy(color = -rgb - 1)
                                            } ?: style
                                    else ->
                                        style.copy(
                                            font = cadFontName(value.substringBefore('|')).ifEmpty { null },
                                            bold =
                                                value.contains("|b1") ||
                                                    value
                                                        .substringBefore('|')
                                                        .contains("Black", true),
                                            italic = value.contains("|i1"),
                                        )
                                }
                        }
                        'S' -> text.append(value.replace('^', '/').replace('#', '/'))
                        'p',
                        'A',
                        'Q' -> Unit
                        else -> text.append('\\').append(command).append(value).append(';')
                    }
                }
            }
        }
        flush()
        return runs
    }
}
