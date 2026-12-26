package com.opencadcloud.bench

import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface

internal fun typefaceStyle(bold: Boolean, italic: Boolean): Int = when {
    bold && italic -> Typeface.BOLD_ITALIC
    bold -> Typeface.BOLD
    italic -> Typeface.ITALIC
    else -> Typeface.NORMAL
}

/**
 * Outlines are prepared once in the isolated decoder, never during pan/zoom. Uses Android's Unicode
 * fallback font when the source CAD font is unavailable.
 */
object NativeText {
    val fallbackStyles = mutableMapOf<String, Int>()
    var strokeGlyphsUsed = 0
        private set

    var fallbackGlyphsUsed = 0
        private set

    /** Unique unresolved outline samples, not occurrence counts. Advances remain unchanged. */
    data class MissingGlyphDiagnostic(
        val codePoint: Int,
        val reason: String,
        val androidHasGlyph: Boolean,
        val measuredAdvance: Float,
    )

    private val missingGlyphSamples = linkedMapOf<Pair<Int, String>, MissingGlyphDiagnostic>()
    val missingGlyphDiagnostics: List<MissingGlyphDiagnostic>
        get() = missingGlyphSamples.values.toList()

    var missingGlyphDiagnosticsTruncated = false
        private set

    val strokeStyles: Int
        get() = strokes.size

    // The decoder uses a single application asset set. Load each face on first use.
    private fun bundledFace(name: String) = Typeface.createFromAsset(checkNotNull(fontAssets), "fonts/$name")

    private val baseTypeface by lazy { bundledFace("NotoSans-Regular.ttf") }
    private val cjkTypeface by lazy { bundledFace("OpenCadCloudCJKFallback-Regular.ttf") }
    private val hebrewTypeface by lazy { bundledFace("NotoSansHebrew-Regular.ttf") }
    private val symbolsTypeface by lazy { bundledFace("NotoSansSymbols-Regular.ttf") }
    private val symbols2Typeface by lazy { bundledFace("NotoSansSymbols2-Regular.ttf") }
    private val monochromeEmojiTypeface by lazy { bundledFace("NotoEmoji-Variable.ttf") }
    /** Number of prepared glyph-cache entries using actual monochrome fallback contours. */
    var monochromeOutlineFallbacks = 0
        private set
    private var textOverrides = org.json.JSONObject()

    @JvmStatic
    fun decode(bytes: ByteArray, encoding: String, unicode: Boolean, handle: String): String =
        if (handle.isNotEmpty() && textOverrides.has(handle)) textOverrides.getString(handle)
        else DwgEncoding.decode(bytes, encoding, unicode)

    private var clips: Map<String, DoubleArray> = emptyMap()

    @JvmStatic fun clip(handle: String): DoubleArray? = clips[handle]

    private var strokes: Map<String, Map<String, CadTextGlyphs.Glyph>> = emptyMap()
    private var substituteFonts: Map<String, Map<String, CadTextGlyphs.Glyph>>? = null
    private var substituteAliases = mapOf<String, String>()
    private var fontAssets: android.content.res.AssetManager? = null
    var bundledStrokeLoads = 0
        private set
    var bundledStrokeLoadMs = 0L
        private set
    private val declaredFonts = mutableMapOf<String, String>()

    private fun substituteGlyph(style: String, char: String): CadTextGlyphs.Glyph? {
        val family = substituteAliases[declaredFonts[style]] ?: return null
        var fonts = substituteFonts
        if (fonts == null) {
            val started = android.os.SystemClock.elapsedRealtime()
            fonts = checkNotNull(fontAssets).open("fonts/cad-strokes.bin").use(CadTextGlyphs::bundled)
            substituteFonts = fonts
            bundledStrokeLoads++
            bundledStrokeLoadMs += android.os.SystemClock.elapsedRealtime() - started
        }
        return fonts[family]?.get(char)
    }

    @JvmStatic
    fun registerStyle(name: String, filename: String) {
        declaredFonts[name.uppercase(java.util.Locale.ROOT)] =
            filename
                .replace('\\', '/')
                .substringAfterLast('/')
                .lowercase(java.util.Locale.ROOT)
                .removeSuffix(".shx")
    }

    fun initialize(
        assets: android.content.res.AssetManager,
        source: java.io.File,
        preparedDisplay: org.json.JSONObject? = null,
    ) {
        val display =
            preparedDisplay
                ?: runCatching {
                        val file = CadTextGlyphs.sidecar(source)
                        if (file.isFile) CadTextGlyphs.read(file).getJSONObject("display")
                        else org.json.JSONObject()
                    }
                    .getOrDefault(org.json.JSONObject())
        textOverrides = display.optJSONObject("texts") ?: org.json.JSONObject()
        strokes = runCatching { CadTextGlyphs.parse(display) }.getOrDefault(emptyMap())
        // Tiny generated index avoids parsing every SHX substitute for Unicode-only drawings.
        // Exact source glyphs are checked before the first lazy substitute lookup.
        fontAssets = assets
        substituteFonts = null
        bundledStrokeLoads = 0
        bundledStrokeLoadMs = 0
        val aliases = org.json.JSONObject(
            assets.open("fonts/cad-strokes-aliases.json").bufferedReader().use { it.readText() }
        )
        substituteAliases =
            aliases.keys().asSequence().associateWith {
                aliases.getString(it).uppercase(java.util.Locale.ROOT)
            }
        declaredFonts.clear()
        clips =
            runCatching {
                    val data = display.optJSONObject("clips")
                    val result = mutableMapOf<String, DoubleArray>()
                    if (data != null)
                        for (handle in data.keys()) {
                            require(handle.matches(Regex("[0-9a-fA-F]{1,16}")))
                            val item = data.getJSONObject(handle)
                            val polygon = item.getJSONArray("polygon")
                            require(polygon.length() in 3..512)
                            val values = DoubleArray(1 + polygon.length() * 2)
                            values[0] = if (item.optBoolean("inverted")) 1.0 else 0.0
                            for (i in 0 until polygon.length()) for (j in 0..1) {
                                val v = polygon.getJSONArray(i).getDouble(j)
                                require(v.isFinite() && kotlin.math.abs(v) <= 1e15)
                                values[1 + i * 2 + j] = v
                            }
                            result[handle.uppercase(java.util.Locale.ROOT)] = values
                        }
                    result.toMap()
                }
                .getOrDefault(emptyMap())
        cache.clear()
        cacheBytes = 0
        glyphCache.clear()
        glyphCacheBytes = 0
        strokeGlyphsUsed = 0
        fallbackGlyphsUsed = 0
        fallbackStyles.clear()
        missingGlyphSamples.clear()
        missingGlyphDiagnosticsTruncated = false
        monochromeOutlineFallbacks = 0
    }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 100f }
    private val cache = LinkedHashMap<String, FloatArray>(32, .75f, true)
    private var cacheBytes = 0

    private data class GlyphKey(
        val char: String,
        val face: Typeface,
        val size: Float,
        val width: Float,
        val spacing: Float,
    )

    private data class OutlineGlyph(val advance: Float, val edges: FloatArray)

    private val glyphCache = LinkedHashMap<GlyphKey, OutlineGlyph>(128, .75f, true)
    private var glyphCacheBytes = 0

    private fun forEachEdge(path: Path, emit: (Float, Float, Float, Float) -> Unit) {
        val iterator = androidx.graphics.path.PathIterator(path)
        val q = FloatArray(8)
        var startX = 0f
        var startY = 0f
        var lastX = 0f
        var lastY = 0f
        fun edge(u: Float, v: Float) {
            if (u != lastX || v != lastY) {
                emit(lastX, lastY, u, v)
            }
            lastX = u
            lastY = v
        }
        while (iterator.hasNext()) when (iterator.next(q)) {
            androidx.graphics.path.PathSegment.Type.Move -> {
                startX = q[0]
                startY = q[1]
                lastX = startX
                lastY = startY
            }
            androidx.graphics.path.PathSegment.Type.Line -> edge(q[2], q[3])
            androidx.graphics.path.PathSegment.Type.Quadratic -> {
                edge(
                    GlyphCurves.quadratic(q[0], q[2], q[4], .5f),
                    GlyphCurves.quadratic(q[1], q[3], q[5], .5f),
                )
                edge(q[4], q[5])
            }
            androidx.graphics.path.PathSegment.Type.Cubic -> {
                edge(
                    GlyphCurves.cubic(q[0], q[2], q[4], q[6], .5f),
                    GlyphCurves.cubic(q[1], q[3], q[5], q[7], .5f),
                )
                edge(q[6], q[7])
            }
            androidx.graphics.path.PathSegment.Type.Close -> edge(startX, startY)
            else -> Unit
        }
    }

    private fun glyph(char: String): OutlineGlyph {
        val key =
            GlyphKey(char, paint.typeface, paint.textSize, paint.textScaleX, paint.letterSpacing)
        glyphCache[key]?.let {
            return it
        }
        val path = Path()
        paint.getTextPath(char, 0, char.length, 0f, 0f, path)
        val originalAdvance = paint.measureText(char)
        val code = char.codePointAt(0)
        // Spaces, controls and Unicode presentation selectors legitimately have no outline.
        val intentionalBlank = Character.isWhitespace(code) || Character.isSpaceChar(code) ||
            Character.isISOControl(code) || Character.getType(code) == Character.FORMAT.toInt() ||
            code in 0xfe00..0xfe0f || code in 0xe0100..0xe01ef
        // Android color fonts can recognize a character but expose no vector outline.
        // Use genuine same-character monochrome contours without changing layout metrics.
        // A separate Paint retains scoped size/width/tracking without mutating the caller.
        if (!intentionalBlank && path.isEmpty && paint.hasGlyph(char)) {
            val monochromePaint = Paint(paint).apply {
                typeface = Typeface.create(monochromeEmojiTypeface, paint.typeface.style)
            }
            val fallbackPath = Path()
            if (monochromePaint.hasGlyph(char)) {
                monochromePaint.getTextPath(char, 0, char.length, 0f, 0f, fallbackPath)
                if (!fallbackPath.isEmpty) {
                    path.set(fallbackPath)
                    monochromeOutlineFallbacks++
                }
            }
        }
        val edges = ArrayList<Float>()
        forEachEdge(path) { x, y, u, v ->
            edges.add(x / 72f)
            edges.add(-y / 72f)
            edges.add(u / 72f)
            edges.add(-v / 72f)
        }
        val result = OutlineGlyph(originalAdvance, edges.toFloatArray())
        if (!intentionalBlank) {
            val supported = paint.hasGlyph(char)
            val reason = when {
                !supported -> "missing_font_glyph"
                result.edges.isEmpty() -> "no_vector_outline"
                else -> null
            }
            if (reason != null) {
                val diagnosticKey = code to reason
                if (diagnosticKey !in missingGlyphSamples) {
                    if (missingGlyphSamples.size < 256) {
                        missingGlyphSamples[diagnosticKey] =
                            MissingGlyphDiagnostic(code, reason, supported, result.advance)
                    } else missingGlyphDiagnosticsTruncated = true
                }
            }
        }
        val bytes = result.edges.size * 4 + 128
        if (bytes <= 2 * 1024 * 1024) {
            while (glyphCacheBytes + bytes > 2 * 1024 * 1024 && glyphCache.isNotEmpty()) {
                val it = glyphCache.entries.iterator()
                glyphCacheBytes -= it.next().value.edges.size * 4 + 128
                it.remove()
            }
            glyphCache[key] = result
            glyphCacheBytes += bytes
        }
        return result
    }

    private fun boxOutline(raw: String, wrap: Double): FloatArray? {
        if (!DwgEncoding.isNativeBox(raw)) return null
        val text = markupPlainText(raw)
        // Keep complete lines together so Android shapes joined letters and bidi runs.
        if (text.length > 2048 || '\t' in text) return null
        val lines = MarkupLines(text)
        val layout = markupParagraph(lines.display) { monochromeEmojiTypeface }
        val scale = lines.paragraphScale(layout.width, layout.height, wrap).toFloat()
        // cadTextPlacement centers this rectangle on the MTEXT insertion point.
        // Use the entire paragraph, including blank rows, rather than the ink bounds.
        val edges = ArrayList<Float>()
        edges.add(0f)
        edges.add(-layout.height * scale)
        edges.add(layout.width * scale)
        edges.add(0f)
        val path = Path()
        for (line in 0 until layout.lineCount) {
            val start = layout.getLineStart(line)
            val end = layout.getLineEnd(line)
            val row = lines.display.substring(start, end).removeSuffix("\n")
            if (row.isBlank()) continue
            path.rewind()
            layout.boxLinePath(line, row, path)
            if (path.isEmpty) return null
            forEachEdge(path) { x, y, u, v ->
                edges.add(x * scale)
                edges.add(-y * scale)
                edges.add(u * scale)
                edges.add(-v * scale)
                edges.add(0f)
                edges.add(1f)
            }
        }
        return edges.toFloatArray()
    }

    private val textTokens = Regex("\\n|\\t|[^\\S\\n\\t]+|[^\\s]+")

    @JvmStatic
    fun outline(raw: String, wrap: Double, font: String, baseHeight: Double): FloatArray {
        require(raw.length <= 8192) { "CAD text is too large" }
        boxOutline(raw, wrap)?.let { return it }
        val key = "$font:$wrap:$baseHeight:$raw"
        cache[key]?.let {
            return it
        }
        // The web viewer uses a shared sans fallback, not guessed serif/mono families.
        // Preserve scoped MTEXT width/color rather than discarding presentation codes.
        paint.typeface = Typeface.create(baseTypeface, Typeface.NORMAL)
        paint.textSize = 100f
        paint.textScaleX = 1f
        paint.letterSpacing = 0f
        val cap = 72f // Same 100 / 72 em scaling as the web TextRenderer.
        val limit =
            (wrap * cap).toFloat().takeIf { it > 0 && it.isFinite() } ?: Float.POSITIVE_INFINITY
        val styleName = font.uppercase(java.util.Locale.ROOT)
        val exactGlyphs = strokes[styleName].orEmpty()
        // Box MTEXT explicitly requests a sans face, overriding the drawing's SHX style.
        val useBoxFace = DwgEncoding.usesBoxTypeface(raw)
        fun stroke(char: String) =
            if (useBoxFace) null else exactGlyphs[char] ?: substituteGlyph(styleName, char)
        val vertices = OutlineBuffer()
        var x = 0f
        var y = 0f
        var lineHeight = cap * (5f / 3f)
        var minX = 0f
        var minY = 0f
        var maxX = 0f
        var maxY = 1f
        fun newline() {
            x = 0f
            y += lineHeight
            lineHeight = cap * (5f / 3f)
        }
        for (run in MtextRuns.parse(raw, baseHeight.toFloat())) {
            val style = run.style
            paint.typeface =
                Typeface.create(
                    baseTypeface,
                    typefaceStyle(style.bold, style.italic),
                )
            paint.textSize = 100f * style.height
            paint.textScaleX = style.width
            paint.letterSpacing = (style.tracking - 1f) * .5f
            for (match in textTokens.findAll(run.text)) {
                val token = match.value
                if (token == "\n") {
                    newline()
                    continue
                }
                if (token == "\t") {
                    var stop = MtextRuns.nextTab(x, cap)
                    if (stop > limit && x > 0) {
                        newline()
                        stop = MtextRuns.nextTab(0f, cap)
                    }
                    x = stop
                    continue
                }
                // Work by Unicode code point: supplementary CJK must not split surrogate pairs.
                fun typeface(char: String): Typeface {
                    val code = char.codePointAt(0)
                    val cjk =
                        code in 0x2e80..0x9fff || code in 0xf900..0xfaff || code in 0x20000..0x3134f
                    val hebrew = code in 0x0590..0x05ff || code in 0xfb1d..0xfb4f
                    var face =
                        when {
                            cjk -> cjkTypeface
                            hebrew -> hebrewTypeface
                            else -> baseTypeface
                        }
                    if (code in 0x2190..0x2bff) {
                        paint.typeface = symbolsTypeface
                        face = if (paint.hasGlyph(char)) symbolsTypeface else symbols2Typeface
                    }
                    return Typeface.create(
                        face,
                        typefaceStyle(style.bold, style.italic),
                    )
                }
                // Measure whole words only for bounded paragraphs. Keep the original
                // double sum for wrap decisions and float accumulation for placement.
                if (x > 0 && limit.isFinite()) {
                    var width = 0.0
                    forEachSymbol(token) { char ->
                        val shape = stroke(char)
                        width += if (shape != null) shape.advance * cap * style.height * style.width
                        else {
                            paint.typeface = typeface(char)
                            glyph(char).advance
                        }
                    }
                    if (x + width > limit) newline()
                }
                forEachSymbol(token) { char ->
                    val glyph = stroke(char)
                    val fallback = if (glyph == null) {
                        paint.typeface = typeface(char)
                        glyph(char)
                    } else null
                    val step = fallback?.advance ?: checkNotNull(glyph).advance * cap * style.height * style.width
                    if (x > 0 && x + step > limit) newline()
                    fun segment(a: Float, b: Float, u: Float, v: Float, filled: Boolean) {
                        vertices.edge(a, b, u, v, style.color, filled)
                        minX = minOf(minX, a, u)
                        maxX = maxOf(maxX, a, u)
                        minY = minOf(minY, b, v)
                        maxY = maxOf(maxY, b, v)
                    }
                    if (glyph != null) {
                        strokeGlyphsUsed++
                        for (i in glyph.segments.indices step 4) {
                            val q = glyph.segments
                            segment(
                                x / cap + q[i] * style.height * style.width,
                                -y / cap + q[i + 1] * style.height,
                                x / cap + q[i + 2] * style.height * style.width,
                                -y / cap + q[i + 3] * style.height,
                                false,
                            )
                        }
                    } else {
                        fallbackGlyphsUsed++
                        fallbackStyles[font] = (fallbackStyles[font] ?: 0) + 1
                        val outline = checkNotNull(fallback).edges
                        for (i in outline.indices step 4) segment(
                            x / cap + outline[i],
                            -y / cap + outline[i + 1],
                            x / cap + outline[i + 2],
                            -y / cap + outline[i + 3],
                            true,
                        )
                    }
                    x += step
                    lineHeight = maxOf(lineHeight, cap * (5f / 3f) * style.height)
                }
            }
        }
        val result = vertices.finish(minX, minY, maxX, maxY)
        val bytes = result.size * 4
        if (bytes <= 2 * 1024 * 1024) {
            while (cacheBytes + bytes > 2 * 1024 * 1024 && cache.isNotEmpty()) {
                val entry = cache.entries.iterator()
                cacheBytes -= entry.next().value.size * 4
                entry.remove()
            }
            cache[key] = result
            cacheBytes += bytes
        }
        return result
    }

    /** Development comparison path. Host explicitly loads cg_independent_jni.
     * Retains Android font selection/measurement while native code owns scoped
     * MTEXT parsing, placement and geometry assembly. Does not publish counters
     * or populate the completed-outline cache until the caller accepts a result.
     */
    fun prepareNativeOutline(
        raw: String,
        wrap: Double,
        font: String,
        baseHeight: Double,
        cancellation: java.util.concurrent.atomic.AtomicBoolean? = null,
    ): com.opencadcloud.independent.NativeMtextGeometry.Result {
        fun checkpoint() {
            if (cancellation?.get() == true) throw java.util.concurrent.CancellationException()
        }
        checkpoint()
        val styleName = font.uppercase(java.util.Locale.ROOT)
        val exact = strokes[styleName].orEmpty()
        val useBoxFace = DwgEncoding.usesBoxTypeface(raw)
        var edgeCount = 0
        val runs = com.opencadcloud.independent.NativeMtextBridge.parse(raw, baseHeight.toFloat(), cancellation).map { run ->
            paint.textSize = 100f * run.height
            paint.textScaleX = run.width
            paint.letterSpacing = (run.tracking - 1f) * .5f
            val flags = typefaceStyle(run.bold, run.italic)
            val glyphs = run.text.codePoints().toArray().map { code ->
                checkpoint()
                if (code == 9 || code == 10) {
                    com.opencadcloud.independent.NativeMtextGeometry.Glyph(false, floatArrayOf(), code, 0f)
                } else {
                    val char = String(Character.toChars(code))
                    val stroke = if (useBoxFace) null else exact[char] ?: substituteGlyph(styleName, char)
                    val prepared = if (stroke != null) {
                        com.opencadcloud.independent.NativeMtextGeometry.Glyph(
                            true, stroke.segments, code, stroke.advance * 72f * run.height * run.width,
                        )
                    } else {
                        var face = when {
                            code in 0x2e80..0x9fff || code in 0xf900..0xfaff || code in 0x20000..0x3134f -> cjkTypeface
                            code in 0x0590..0x05ff || code in 0xfb1d..0xfb4f -> hebrewTypeface
                            else -> baseTypeface
                        }
                        if (code in 0x2190..0x2bff) {
                            paint.typeface = symbolsTypeface
                            face = if (paint.hasGlyph(char)) symbolsTypeface else symbols2Typeface
                        }
                        paint.typeface = Typeface.create(face, flags)
                        val shape = glyph(char)
                        com.opencadcloud.independent.NativeMtextGeometry.Glyph(false, shape.edges, code, shape.advance)
                    }
                    require(prepared.edges.size / 4 <= 1000000 - edgeCount) { "CAD text edge budget exceeded" }
                    edgeCount += prepared.edges.size / 4
                    prepared
                }
            }
            com.opencadcloud.independent.NativeMtextGeometry.Run(run.height, run.width, run.color, glyphs)
        }
        checkpoint()
        return com.opencadcloud.independent.NativeMtextGeometry.compose(runs, wrap, cancellation = cancellation)
    }
}
