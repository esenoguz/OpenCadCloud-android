package com.opencadcloud.bench

internal object LocaleSelection {
    @Volatile var currentCode: String = "en"
    fun resolve(tags: List<String>, supported: Set<String>): String {
        for (tag in tags) {
            val normalized = tag.lowercase().replace('_', '-')
            val parts = normalized.split("-")
            val candidate = when {
                parts.first() == "zh" -> when {
                    "hant" in parts -> "zh-TW"
                    "hans" in parts -> "zh-CN"
                    parts.last() in setOf("tw", "hk", "mo") -> "zh-TW"
                    else -> "zh-CN"
                }
                parts.first() == "pt" && parts.last() == "br" -> "pt-BR"
                else -> supported.firstOrNull { it.equals(normalized, true) } ?: normalized.substringBefore('-')
            }
            if (candidate in supported) return candidate
        }
        return "en"
    }
}
