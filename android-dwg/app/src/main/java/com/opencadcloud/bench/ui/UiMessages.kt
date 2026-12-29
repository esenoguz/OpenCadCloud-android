package com.opencadcloud.bench

/** Immutable authored templates; substitutions are literal, never recursively translated. */
internal class UiMessages(private val entries: Map<String, String>) {
    // The isolated decoder sends a phase name inside this one error. Never
    // translate arbitrary template arguments such as file or layer names.
    private val memoryStop = Regex("""Cihazı korumak için (DWG okuma|geometri hazırlama|görüntü hazırlama|DWG işlemi) durduruldu \((\d+) MB adaptif bütçe\)\. Diğer uygulamaları kapatıp tekrar deneyin\.""")
    private val token = Regex("\\{\\{(\\w+)\\}\\}")
    private val templates = entries.entries.filter { "{{" in it.key }
        .sortedByDescending { it.key.length }.map { (source, target) ->
            val keys = mutableListOf<String>()
            var start = 0
            val pattern = buildString {
                append("^")
                token.findAll(source).forEach { m ->
                    append(Regex.escape(source.substring(start, m.range.first)))
                    append("(.*?)"); keys.add(m.groupValues[1]); start = m.range.last + 1
                }
                append(Regex.escape(source.substring(start))); append("$")
            }
            Triple(Regex(pattern, RegexOption.DOT_MATCHES_ALL), target, keys)
        }

    fun text(source: String, vararg values: Any?): String = token.replace(entries[source] ?: source) { match ->
        val index = match.groupValues[1].removePrefix("p").toIntOrNull()
        if (index != null && index in values.indices) values[index].toString() else match.value
    }

    fun message(source: String): String {
        entries[source]?.let { return it }
        memoryStop.matchEntire(source)?.let { match ->
            val phase = match.groupValues[1]
            return text(
                "Cihazı korumak için {{p0}} durduruldu ({{p1}} MB adaptif bütçe). Diğer uygulamaları kapatıp tekrar deneyin.",
                entries[phase] ?: phase, match.groupValues[2],
            )
        }
        for ((pattern, target, keys) in templates) {
            val match = pattern.matchEntire(source) ?: continue
            return token.replace(target) { slot ->
                val index = keys.indexOf(slot.groupValues[1])
                if (index < 0) slot.value else match.groupValues[index + 1]
            }
        }
        return source
    }
}
