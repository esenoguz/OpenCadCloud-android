package com.opencadcloud.bench

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Locale
import org.json.JSONObject

/** The same version-local SHX/BIGFONT stroke data consumed by the web renderer. */
object CadTextGlyphs {
    data class Glyph(val segments: FloatArray, val advance: Float)

    const val MAX_BYTES = 32 * 1024 * 1024

    fun sidecar(source: File) = File(source.path + ".cad.json")

    fun sha256(source: File): String {
        val hash = MessageDigest.getInstance("SHA-256")
        source.inputStream().use { input ->
            val buf = ByteArray(65536)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                hash.update(buf, 0, n)
            }
        }
        return hash.digest().digestHex()
    }

    fun read(file: File): JSONObject {
        require(file.length() <= MAX_BYTES) { "CAD font metadata too large" }
        return JSONObject(file.readText())
    }

    internal fun matchingMetadata(file: File, hash: String): JSONObject? =
        if (!file.isFile) null else runCatching {
            read(file).takeIf { it.getString("sourceSha256") == hash }
        }.getOrNull()

    fun matches(file: File, hash: String): Boolean = matchingMetadata(file, hash) != null

    // Only the build-generated, bundled substitute uses CGS1. External
    // metadata still goes through the original JSON and source-hash checks.
    internal fun bundled(input: java.io.InputStream): Map<String, Map<String, Glyph>> {
        val data = java.io.DataInputStream(input.buffered(65536))
        require(data.readInt() == 0x43475331)
        val result = mutableMapOf<String, Map<String, Glyph>>()
        var remaining = 4000000
        val scratch = java.nio.ByteBuffer.allocate(32768 * 4)
        repeat(data.readInt().also { require(it in 1..256) }) {
            val name = data.readUTF().uppercase(Locale.ROOT)
            val glyphs = mutableMapOf<String, Glyph>()
            repeat(data.readInt().also { require(it in 0..65536) }) {
                val key = String(Character.toChars(data.readInt()))
                val advance = data.readFloat()
                require(kotlin.math.abs(advance) <= 1e6f)
                val count = data.readInt()
                require(count in 0..minOf(remaining, 32768) && count % 4 == 0)
                remaining -= count
                val points = FloatArray(count)
                data.readFully(scratch.array(), 0, count * 4)
                scratch.asFloatBuffer().get(points)
                require(points.all { kotlin.math.abs(it) <= 1e9f })
                require(glyphs.put(key, Glyph(points, advance)) == null)
            }
            require(result.put(name, glyphs) == null)
        }
        require(data.read() == -1)
        return result
    }

    fun parse(display: JSONObject): Map<String, Map<String, Glyph>> {
        val styles = display.optJSONObject("textGlyphs") ?: return emptyMap()
        val result = mutableMapOf<String, Map<String, Glyph>>()
        var total = 0
        for (name in styles.keys()) {
            val values = styles.getJSONObject(name).getJSONObject("glyphs")
            val glyphs = mutableMapOf<String, Glyph>()
            for (char in values.keys()) {
                require(char.codePointCount(0, char.length) == 1) { "Invalid CAD character" }
                val glyph = values.getJSONObject(char)
                val advance = glyph.getDouble("advance")
                require(advance.isFinite() && kotlin.math.abs(advance) <= 1000000) {
                    "Invalid CAD advance"
                }
                val array = glyph.getJSONArray("segments")
                require(array.length() % 4 == 0 && array.length() <= 32768)
                total += array.length()
                require(total <= 4000000) { "CAD glyph budget exceeded" }
                val points =
                    FloatArray(array.length()) {
                        val x = array.getDouble(it)
                        require(x.isFinite() && kotlin.math.abs(x) <= 1e9)
                        x.toFloat()
                    }
                glyphs[char] = Glyph(points, advance.toFloat())
            }
            result[name.uppercase(Locale.ROOT)] = glyphs
        }
        return result
    }

    private inline fun publish(dest: File, write: (File) -> Unit) {
        val temp = File.createTempFile(".glyphs-", ".part", dest.parentFile)
        try {
            write(temp)
            require(temp.length() <= MAX_BYTES)
            Files.move(temp.toPath(), dest.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            temp.delete()
        }
    }

    fun copySidecar(source: File, target: File) {
        if (source.canonicalFile == target.canonicalFile) return
        val metadata = sidecar(source)
        val dest = sidecar(target)
        if (metadata.isFile && metadata.length() <= MAX_BYTES) {
            publish(dest) { temp ->
                metadata.inputStream().use { input ->
                    temp.outputStream().use { output ->
                        AttachmentCopy.copy(input, output, MAX_BYTES.toLong())
                    }
                }
            }
        } else Files.deleteIfExists(dest.toPath())
    }

    fun save(source: File, display: JSONObject) {
        parse(display)
        val value = JSONObject().put("sourceSha256", sha256(source)).put("display", display)
        publish(sidecar(source)) { it.writeText(value.toString()) }
    }
}
