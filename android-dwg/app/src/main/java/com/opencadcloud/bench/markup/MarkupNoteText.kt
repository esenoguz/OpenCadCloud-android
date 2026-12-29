package com.opencadcloud.bench

private const val MARKUP_FORMAT = "{\\fArial|b0|i0;\\W1;\\Q0;"

/**
 * The native and managed writers mark display wraps with an empty group after \P.
 * Older notes used plain \P for both kinds of break. Keep those paragraphs because
 * their authors may have pressed Enter exactly at the 24-column boundary.
 */
internal fun markupPlainText(value: String): String {
    if (!value.startsWith(MARKUP_FORMAT) || !value.endsWith('}')) return value
    val text = value.removePrefix(MARKUP_FORMAT).removePrefix("\\pxqc;").dropLast(1)
    return buildString {
        var i = 0
        while (i < text.length) {
            val c = text[i++]
            if (c != '\\' || i == text.length) {
                append(c)
                continue
            }
            when (val next = text[i++]) {
                '\\', '{', '}' -> append(next)
                'P' -> if (text.startsWith("{}", i)) i += 2 else append('\n')
                'U' -> {
                    val hex =
                        if (i + 5 <= text.length && text[i] == '+') text.substring(i + 1, i + 5)
                        else null
                    if (hex != null && hex.all { it.digitToIntOrNull(16) != null }) {
                        append(hex.toInt(16).toChar())
                        i += 5
                    } else append("\\U")
                }
                else -> append('\\').append(next)
            }
        }
    }
}
