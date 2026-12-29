package com.opencadcloud.bench

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.*
import kotlinx.coroutines.CancellationException
import org.json.JSONArray

@Composable
internal fun NoteFields(
    gateway: GatewayState,
    draft: MutableMap<String, String>,
    onLogin: () -> Unit,
) {
    var sharing by remember { mutableStateOf(false) }
    var people by remember { mutableStateOf(emptyList<RecordPrincipal>()) }
    var error by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(false) }
    LaunchedEffect(sharing, gateway.user) {
        if (sharing && gateway.user.isNotEmpty()) {
            loading = true
            error = ""
            try {
                people = gateway.notePeople()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: ui("Kişiler alınamadı.")
            } finally {
                loading = false
            }
        }
    }
    Text(
        ui("Bu oturumdaki taslak"),
        fontSize = 12.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    listOf("Başlık", "Not metni").forEach { label ->
        OutlinedTextField(
            value = draft[label].orEmpty(),
            onValueChange = { draft[label] = it },
            label = { Text(ui(label)) },
            minLines = if (label == "Not metni") 5 else 1,
            modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
        )
    }
    Text(ui("Not rengi"), fontSize = 12.sp, modifier = Modifier.padding(top = 16.dp, bottom = 6.dp))
    val colors =
        listOf(
            Triple("yellow", ui("Sarı"), 0xffe6c765),
            Triple("blue", ui("Mavi"), 0xff89b6ed),
            Triple("green", ui("Yeşil"), 0xff92caa3),
            Triple("pink", ui("Pembe"), 0xffe8a3b8),
            Triple("purple", ui("Mor"), 0xffb5a0de),
            Triple("red", ui("Kırmızı"), 0xffdf9393),
            Triple("turquoise", ui("Turkuaz"), 0xff83c7cb),
        )
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        colors.forEach { (id, label, color) ->
            Box(
                Modifier.size(40.dp)
                    .clickable { draft["Renk"] = id }
                    .semantics {
                        contentDescription = label
                        selected = (draft["Renk"] ?: "yellow") == id
                    },
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier.size(28.dp).background(Color(color), CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    if ((draft["Renk"] ?: "yellow") == id) Glyph("check", Color(0xff243040))
                }
            }
        }
    }
    OutlinedButton(
        onClick = { if (gateway.user.isEmpty()) onLogin() else sharing = true },
        modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
    ) {
        Text(ui("Paylaşım: ") + draft["Paylaşılan kişiler"].orEmpty().ifEmpty { ui("Kişisel") })
    }
    Text(
        ui("Alarm eklemek için önce notu sunucuya kaydetmek gerekir."),
        fontSize = 11.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(vertical = 12.dp),
    )
    if (sharing) {
        var chosen by remember {
            mutableStateOf(
                runCatching {
                        val a = JSONArray(draft["_sharedWith"] ?: "[]")
                        (0 until a.length()).map { a.getString(it) }.toSet()
                    }
                    .getOrDefault(emptySet())
            )
        }
        AlertDialog(
            onDismissRequest = { sharing = false },
            title = { Text(ui("Not paylaşımı")) },
            text = {
                Column(Modifier.heightIn(max = 350.dp).verticalScroll(rememberScrollState())) {
                    if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (error.isNotEmpty()) Text(uiMessage(error), color = MaterialTheme.colorScheme.error)
                    people.forEach { p ->
                        Row(
                            Modifier.fillMaxWidth().clickable {
                                chosen = if (p.id in chosen) chosen - p.id else chosen + p.id
                            },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(
                                checked = p.id in chosen,
                                onCheckedChange = {
                                    chosen = if (it) chosen + p.id else chosen - p.id
                                },
                            )
                            Text(p.label)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !loading && error.isEmpty(),
                    onClick = {
                        draft["_sharedWith"] = JSONArray(chosen.toList()).toString()
                        draft["Paylaşılan kişiler"] =
                            people.filter { it.id in chosen }.joinToString(", ") { it.label }
                        sharing = false
                    },
                ) {
                    Text(ui("Uygula"))
                }
            },
            dismissButton = { TextButton(onClick = { sharing = false }) { Text(ui("Vazgeç")) } },
        )
    }
}
