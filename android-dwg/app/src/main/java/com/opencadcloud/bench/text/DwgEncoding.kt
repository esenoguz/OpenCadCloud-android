package com.opencadcloud.bench

import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

object DwgEncoding {
    fun decode(bytes: ByteArray, encoding: String, unicode: Boolean): String {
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
        if (!unicode) return String(bytes, legacy)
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
