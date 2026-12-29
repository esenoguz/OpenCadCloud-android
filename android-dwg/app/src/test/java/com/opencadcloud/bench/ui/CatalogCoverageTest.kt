package com.opencadcloud.bench

import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CatalogCoverageTest {
    @Test fun primaryDeviceLanguageAndWebRegionalVariants() {
        val languages = JSONArray(File("src/main/assets/locales/languages.json").readText())
        val supported = (0 until languages.length()).map { languages.getJSONObject(it).getString("code") }.toSet()
        for (i in 0 until languages.length()) {
            val entry = languages.getJSONObject(i)
            assertEquals(entry.getString("code"), LocaleSelection.resolve(entry.getString("locale"), supported))
        }
        val tags = mapOf(
            "de-AT" to "de", "es-MX" to "es", "pt_BR" to "pt-BR", "pt-PT" to "pt",
            "pt-BR-u-nu-latn" to "pt-BR", "zh-HK-u-nu-latn" to "zh-TW", "zh-MO" to "zh-TW",
            "zh-Hans-TW" to "zh-CN", "zh-Hant-CN" to "zh-TW", "zh" to "zh-CN",
            "in-ID" to "id", "fi-FI" to "en", "und" to "en", "" to "en", null to "en",
        )
        tags.forEach { (tag, expected) -> assertEquals(tag, expected, LocaleSelection.resolve(tag, supported)) }
    }

    @Test fun drawingToolsAndSettingsAreAvailableInEveryBundledLanguage() {
        val folder = File("src/main/assets/locales")
        val languages = JSONArray(File(folder, "languages.json").readText())
        val keys = listOf(
            "Destek", "Gizlilik politikası", "Kullanım koşulları", "Açık kaynak lisansları", "Hesabımı sil",
            "Lisans dizini", "DWG okunuyor…", "Kayıtlı kalem çizgileri yüklenemedi.", "DWG kopyalanamadı.",
            "Çizim görüntülenemedi. Yeniden deneyin veya çizimi kapatın.",
            "Çizimleri görüntülemek için cihazın Vulkan 1.1 veya üstünü desteklemesi gerekiyor.",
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
            val messages = UiMessages(json.keys().asSequence().associateWith { json.getString(it) })
            val memoryKey = "Cihazı korumak için {{p0}} durduruldu ({{p1}} MB adaptif bütçe). Diğer uygulamaları kapatıp tekrar deneyin."
            assertEquals(code, messages.text(memoryKey, json.getString("geometri hazırlama"), 512),
                messages.message("Cihazı korumak için geometri hazırlama durduruldu (512 MB adaptif bütçe). Diğer uygulamaları kapatıp tekrar deneyin."))
            assertEquals(code, messages.text("DWG işlemi {{p0}} saniye sınırını aştı", 120),
                messages.message("DWG işlemi 120 saniye sınırını aştı"))
            assertEquals(code, json.getString("Ek sınırı: {{p0}}").replace("{{p0}}", "Dosyalarım"),
                messages.text("Ek sınırı: {{p0}}", "Dosyalarım"))
            for (template in templates) {
                val value = messages.text(template, "B-17.dwg")
                assertTrue("$code / $template", "B-17.dwg" in value && "{{" !in value)
            }
        }
    }
}
