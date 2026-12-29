package com.opencadcloud.bench

import android.content.Context
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import org.json.JSONObject
import org.json.JSONArray

internal data class AppLocale(val code: String, val name: String, val rtl: Boolean)

/** Bundled authored UI catalogs only. Drawing text and customer content stay literal. */
internal object AppLanguage {
    var selected by mutableStateOf("")
        private set
    var code by mutableStateOf("en")
        private set
    var choices: List<AppLocale> = emptyList()
        private set
    private var loadedCode: String? = null
    @Volatile private var messages = UiMessages(emptyMap())

    @Synchronized
    fun initialize(context: Context) {
        if (choices.isNotEmpty()) {
            // Re-resolve the device language on activity recreation.
            applySelection(context, selected)
            return
        }
        val data = JSONArray(context.assets.open("locales/languages.json").bufferedReader().use { it.readText() })
        val nameOrder = java.text.Collator.getInstance(java.util.Locale.ENGLISH)
        choices = List(data.length()) { i -> data.getJSONObject(i).let {
            AppLocale(it.getString("code"), it.getString("name"), it.getString("dir") == "rtl")
        } }.sortedWith { left, right ->
            when {
                left.code == right.code -> 0
                left.code == "en" -> -1
                right.code == "en" -> 1
                else -> nameOrder.compare(left.name, right.name)
            }
        }
        val saved = context.getSharedPreferences("appearance", 0).getString("language", "").orEmpty()
        applySelection(context, saved)
    }

    fun select(context: Context, requested: String) {
        applySelection(context, requested)
        context.getSharedPreferences("appearance", 0).edit().putString("language", selected).apply()
    }

    @Synchronized
    private fun applySelection(context: Context, requested: String) {
        val supported = choices.mapTo(mutableSetOf()) { it.code }
        selected = requested.takeIf { it in supported }.orEmpty()
        val resolved = selected.ifEmpty {
            val device = android.content.res.Resources.getSystem().configuration.locales
            LocaleSelection.resolve(device[0]?.toLanguageTag(), supported)
        }
        if (loadedCode == resolved) return
        val json = JSONObject(context.assets.open("locales/$resolved.json").bufferedReader().use { it.readText() })
        messages = UiMessages(json.keys().asSequence().associateWith { json.getString(it) })
        LocaleSelection.currentCode = resolved
        code = resolved
        loadedCode = resolved
    }

    // Android may start the document provider before opening the activity.
    @Synchronized
    fun libraryTitle(context: Context): String {
        if (choices.isEmpty()) initialize(context)
        return text("Dosyalarım")
    }

    fun text(source: String, vararg values: Any?): String {
        code // Compose observes language changes without recreating the drawing/activity.
        return messages.text(source, *values)
    }

    fun message(source: String): String {
        code
        return messages.message(source)
    }

}

internal fun ui(source: String, vararg values: Any?) = AppLanguage.text(source, *values)
internal fun uiMessage(source: String) = AppLanguage.message(source)

@Composable
internal fun LanguagePreference() {
    val context = androidx.compose.ui.platform.LocalContext.current
    var open by remember { mutableStateOf(false) }
    val label = AppLanguage.choices.find { it.code == AppLanguage.selected }?.name ?: ui("Telefon dili")
    Entry(ui("Dil"), label, "settings") { open = true }
    if (!open) return
    val height = LocalWindowInfo.current.containerSize.height
    val availableHeight = with(LocalDensity.current) {
        if (height > 0) height.toDp() else 480.dp
    }
    AlertDialog(
        onDismissRequest = { open = false }, title = { Text(ui("Dil")) },
        text = {
            Column(Modifier.fillMaxWidth()) {
                LanguageChoice(ui("Telefon dili"), AppLanguage.selected.isEmpty()) {
                    AppLanguage.select(context, ""); open = false
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = availableHeight * .55f)) {
                    items(AppLanguage.choices, key = { it.code }) { locale ->
                        LanguageChoice(locale.name, AppLanguage.selected == locale.code) {
                            AppLanguage.select(context, locale.code); open = false
                        }
                        if (locale.code != AppLanguage.choices.lastOrNull()?.code)
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .45f))
                    }
                }
            }
        }, confirmButton = { TextButton(onClick = { open = false }) { Text(ui("Kapat")) } },
    )
}

@Composable
private fun LanguageChoice(label: String, selected: Boolean, onSelect: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onSelect)
            .padding(horizontal = 4.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium,
            color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
        Spacer(Modifier.width(12.dp))
        Box(Modifier.size(24.dp), contentAlignment = Alignment.Center) {
            if (selected) Glyph("check", MaterialTheme.colorScheme.primary)
        }
    }
}

internal fun CloudProject.uiName(): String = if (id == "personal") ui("Kişisel Alan") else name

/** Localize platform/material labels without changing process-wide CAD number parsing. */
@Composable
internal fun LocalizedUi(content: @Composable () -> Unit) {
    val base = androidx.compose.ui.platform.LocalContext.current
    val current = androidx.compose.ui.platform.LocalConfiguration.current
    val code = AppLanguage.code
    val configuration = remember(current, code) {
        android.content.res.Configuration(current).apply {
            val locale = java.util.Locale.forLanguageTag(code)
            setLocale(locale)
            setLayoutDirection(locale)
        }
    }
    val localized = remember(base, configuration) {
        android.view.ContextThemeWrapper(base, base.theme).apply {
            applyOverrideConfiguration(configuration)
        }
    }
    val direction = if (AppLanguage.choices.any { it.code == code && it.rtl })
        androidx.compose.ui.unit.LayoutDirection.Rtl else androidx.compose.ui.unit.LayoutDirection.Ltr
    CompositionLocalProvider(
        androidx.compose.ui.platform.LocalContext provides localized,
        androidx.compose.ui.platform.LocalConfiguration provides configuration,
        androidx.compose.ui.platform.LocalLayoutDirection provides direction,
        content = content,
    )
}
