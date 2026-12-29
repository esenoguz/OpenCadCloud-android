package com.opencadcloud.bench

import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CatalogCoverageTest {
    @Test fun drawingToolsAndSettingsAreAvailableInEveryBundledLanguage() {
        val folder = File("src/main/assets/locales")
        val languages = JSONArray(File(folder, "languages.json").readText())
        val keys = listOf(
            "Taslaklar", "Teğet", "Çeyrek nokta", "Ondalık basamak", "Depolama yönetimi", "Çizim doğruluğu",
            "Kurtarma yedekleri", "İçe aktar", "Taslağa ekle", "Markupları aktar", "Eşitlendi", "Dosya Aç",
            "Varsayılan DWG görüntüleyici", "Birlikte aç ayarları", "DWG kaydedildi.", "Yeni kopya oluşturulamadı.",
            "Depolama alanı yetersiz. Çizim bellekte açıldı. Kalıcı kopya oluşturulmadı.",
        )
        val templates = listOf(
            "Ek sınırı: {{p0}}", "İlgili doküman: {{p0}}",
            "Dosyalar uygulamasında bir DWG açın. Birlikte aç ekranında {{p0}} seçeneğine, ardından varsa Her zaman düğmesine dokunun.",
        )
        val source = JSONObject(File(folder, "tr.json").readText())
        val tokens = Regex("""\{\{\w+\}\}""")
        fun slots(text: String) = tokens.findAll(text).map { it.value }.sorted().toList()
        val required = source.keys().asSequence().associateWith(::slots)
        val codes = mutableSetOf<String>()
        assertTrue(languages.length() >= 36)
        for (i in 0 until languages.length()) {
            val code = languages.getJSONObject(i).getString("code")
            assertTrue("Duplicate locale $code", codes.add(code))
            val json = JSONObject(File(folder, "$code.json").readText())
            assertEquals(code, required.keys, json.keys().asSequence().toSet())
            for ((key, expected) in required) {
                val text = json.getString(key)
                assertTrue("$code / $key", text.isNotBlank())
                assertEquals("$code / $key", expected, slots(text))
            }
            for (key in keys + templates) assertTrue("$code / $key", json.optString(key).isNotBlank())
            val messages = UiMessages(templates.associateWith { json.getString(it) })
            for (template in templates) {
                val value = messages.text(template, "B-17.dwg")
                assertTrue("$code / $template", "B-17.dwg" in value && "{{" !in value)
            }
        }
    }
}
