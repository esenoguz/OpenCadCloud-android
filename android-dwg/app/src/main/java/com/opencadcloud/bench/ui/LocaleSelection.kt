package com.opencadcloud.bench

import java.util.Locale

internal object LocaleSelection {
    @Volatile var currentCode: String = "en"

    // Only the primary device language controls automatic selection.
    fun resolve(primaryTag: String?, supported: Set<String>): String {
        val locale = Locale.forLanguageTag(primaryTag.orEmpty().replace('_', '-'))
        val candidate = when (locale.language) {
            "zh" -> when {
                locale.script == "Hant" -> "zh-TW"
                locale.script == "Hans" -> "zh-CN"
                locale.country in setOf("TW", "HK", "MO") -> "zh-TW"
                else -> "zh-CN"
            }
            "pt" -> if (locale.country == "BR") "pt-BR" else "pt"
            "in" -> "id"
            else -> locale.language
        }
        return candidate.takeIf { it in supported } ?: "en"
    }
}
