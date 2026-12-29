package com.opencadcloud.bench

private val asciiSymbols = Array(128) { it.toChar().toString() }

/** Iterate Unicode code points without allocating a stream and list for every DWG label. */
internal inline fun forEachSymbol(text: String, visit: (String) -> Unit) {
    var start = 0
    while (start < text.length) {
        val code = text[start].code
        if (code < asciiSymbols.size) {
            visit(asciiSymbols[code])
            start++
            continue
        }
        val end = start + Character.charCount(text.codePointAt(start))
        visit(text.substring(start, end))
        start = end
    }
}

/** JNI label layout. Four bounds followed by six floats per edge, in paint order. */
internal class OutlineBuffer {
    private var data = FloatArray(256)
    private var size = 4

    fun edge(x: Float, y: Float, u: Float, v: Float, color: Int, filled: Boolean) {
        if (size + 6 > data.size) data = data.copyOf(data.size * 2)
        data[size++] = x
        data[size++] = y
        data[size++] = u
        data[size++] = v
        data[size++] = color.toFloat()
        data[size++] = if (filled) 1f else 0f
    }

    fun filledGlyph(edges: FloatArray, x: Float, y: Float, color: Int) =
        appendGlyph(edges, x, y, color, filled = true)

    // Both stroke and filled glyphs are already scaled. Reserve once per glyph.
    fun appendGlyph(edges: FloatArray, x: Float, y: Float, color: Int, filled: Boolean) {
        val end = size + edges.size / 4 * 6
        if (end > data.size) data = data.copyOf(maxOf(data.size * 2, end))
        val target = data
        var pos = size
        val ink = color.toFloat()
        val fill = if (filled) 1f else 0f
        for (i in edges.indices step 4) {
            target[pos++] = x + edges[i]
            target[pos++] = y + edges[i + 1]
            target[pos++] = x + edges[i + 2]
            target[pos++] = y + edges[i + 3]
            target[pos++] = ink
            target[pos++] = fill
        }
        size = end
    }

    fun finish(left: Float, bottom: Float, right: Float, top: Float): FloatArray {
        data[0] = left
        data[1] = bottom
        data[2] = right
        data[3] = top
        return data.copyOf(size)
    }
}
