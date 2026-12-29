package com.opencadcloud.bench

import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

object DwgEncoding {
    private const val nativeBox = "{\\fArial|b0|i0;\\W1;\\Q0;\\pxqc;"
    private const val managedBox = "{\\fArial|b0|i0;\\pxqc;"

    internal fun isNativeBox(raw: String) = raw.startsWith(nativeBox) && raw.endsWith('}')

    internal fun usesBoxTypeface(raw: String): Boolean =
        raw.endsWith('}') && (raw.startsWith(nativeBox) || raw.startsWith(managedBox))

    fun decode(bytes: ByteArray, encoding: String, unicode: Boolean): String {
        // UTF-8 and ASCII agree for these bytes. Legacy DWGs still need their code page.
        if (unicode && bytes.all { it >= 0 }) return String(bytes, Charsets.UTF_8)
        val charsetName =
            when (encoding.uppercase(java.util.Locale.ROOT)) {
                "ANSI_936" -> "GBK"
                "ANSI_932" -> "windows-31j"
                "ANSI_949" -> "x-windows-949"
                "ANSI_950" -> "Big5"
                "ANSI_1361" -> "Johab"
                "US_ASCII" -> "US-ASCII"
                else -> encoding.replace("ANSI_", "windows-", ignoreCase = true)
            }
        val legacy = runCatching { Charset.forName(charsetName) }.getOrDefault(Charsets.ISO_8859_1)
        if (!unicode) {
            val decoded = String(bytes, legacy)
            // Earlier native writers stored UTF-8 directly in legacy MTEXT boxes.
            // Never guess UTF-8 for ordinary text in a code-page drawing.
            if (!decoded.startsWith(nativeBox) || !decoded.endsWith('}') || bytes.none { it < 0 }) {
                return decoded
            }
        }
        return runCatching {
                Charsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString()
            }
            .getOrElse { String(bytes, legacy) }
    }
}
