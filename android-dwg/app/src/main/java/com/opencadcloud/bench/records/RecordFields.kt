package com.opencadcloud.bench

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.json.JSONArray
import org.json.JSONObject

@Composable
internal fun PriorityField(draft: MutableMap<String, String>) {
    var expanded by remember { mutableStateOf(false) }
    val value = draft["Öncelik"] ?: "Belirtilmedi"
    fun tint(v: String) =
        when (v) {
            "Acil" -> Color(0xffff7d84)
            "Yüksek" -> Color(0xffffbb75)
            "Orta" -> Color(0xffffd77a)
            "Düşük" -> Color(0xff9bc7ff)
            else -> Color(0xffaab8c9)
        }
    Box(Modifier.padding(top = 12.dp)) {
        FilledTonalButton(
            onClick = { expanded = true },
            colors =
                ButtonDefaults.filledTonalButtonColors(
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                ),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
        ) {
            Glyph("flag", tint(value))
            Spacer(Modifier.width(10.dp))
            Text(if (value == "Belirtilmedi") ui("Öncelik") else ui(value))
            Spacer(Modifier.width(16.dp))
            Glyph("down")
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            listOf("Belirtilmedi", "Düşük", "Orta", "Yüksek", "Acil").forEach { v ->
                DropdownMenuItem(
                    text = { Text(ui(v)) },
                    leadingIcon = { Glyph("flag", tint(v)) },
                    trailingIcon = { if (value == v) Glyph("check") },
                    onClick = {
                        draft["Öncelik"] = v
                        expanded = false
                    },
                )
            }
        }
    }
}

@Composable
private fun ChoiceField(
    label: String,
    value: String,
    choices: List<String>,
    enabled: Boolean,
    onChange: (String) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Box(Modifier.fillMaxWidth().padding(top = 10.dp)) {
        OutlinedButton(
            onClick = { expanded = true },
            enabled = enabled,
            shape = androidx.compose.foundation.shape.RoundedCornerShape(17.dp),
            modifier = Modifier.fillMaxWidth(),
            contentPadding = PaddingValues(16.dp),
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    ui(label),
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    value.ifEmpty {
                        if (!enabled) ui("Önce bağlan ve proje seç")
                        else if (choices.isEmpty()) ui("Tanımlı seçenek yok") else ui("Seç")
                    },
                    modifier = Modifier.padding(top = 3.dp),
                )
            }
            Glyph("down")
        }
        DropdownMenu(
            expanded = expanded && enabled,
            onDismissRequest = { expanded = false },
            modifier = Modifier.heightIn(max = 320.dp),
        ) {
            DropdownMenuItem(
                text = { Text(ui("Temizle")) },
                onClick = {
                    onChange("")
                    expanded = false
                },
            )
            choices.forEach { v ->
                DropdownMenuItem(
                    text = { Text(v) },
                    onClick = {
                        onChange(v)
                        expanded = false
                    },
                )
            }
        }
    }
}

@Composable
internal fun RecordProjectFields(
    gateway: GatewayState,
    draft: MutableMap<String, String>,
    onLogin: () -> Unit,
) {
    val project =
        draft["_project"]?.takeIf { it.isNotBlank() }?.let { id ->
            gateway.projects.firstOrNull { it.id == id } ?: CloudProject(id, id)
        }
    val context = androidx.compose.ui.platform.LocalContext.current
    LaunchedEffect(draft["_drawing"], gateway.client) {
        while (!RecordWorkflow.standalone(draft) && draft["_version"].isNullOrBlank() && !draft["_drawing"].isNullOrBlank()) {
            val binding =
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    DrawingSync(context.applicationContext)
                        .recordBinding(android.net.Uri.parse(draft.getValue("_drawing")))
                }
            if (
                (draft["_project"].isNullOrBlank() || binding["_project"] == draft["_project"]) &&
                    binding["_owner"] == gateway.client?.accountId &&
                    (draft["_owner"].isNullOrBlank() || binding["_owner"] == draft["_owner"]) &&
                    (draft["_sourceHash"].isNullOrBlank() ||
                        binding["_syncedHash"] == draft["_sourceHash"])
            ) {
                binding
                    .filterKeys { it in setOf("_project", "_owner", "_version", "_fileVersion") }
                    .forEach { (k, v) -> draft[k] = v }
            }
            kotlinx.coroutines.delay(1500)
        }
    }
    var assignees by remember { mutableStateOf(false) }
    var search by remember { mutableStateOf("") }
    LaunchedEffect(project?.id, gateway.user) {
        val p = project
        if (p != null && gateway.user.isNotEmpty()) {
            if (draft["_project"] != p.id) {
                listOf("Şirket", "Tür", "Konum", "Atananlar", "_assignments").forEach {
                    draft.remove(it)
                }
                draft["_project"] = p.id
            }
            gateway.loadRecordChoices(p)
        }
    }
    if (gateway.user.isEmpty()) {
        TextButton(onClick = onLogin) { Text(ui("Hazır seçenekler için OpenCadCloud’e bağlan")) }
    }
    val data =
        gateway.recordChoices?.takeIf { it.project == project?.id && gateway.user.isNotEmpty() }
    if (gateway.choicesBusy) LinearProgressIndicator(Modifier.fillMaxWidth())
    if (gateway.choicesError.isNotEmpty()) {
        Text(
            uiMessage(gateway.choicesError),
            color = MaterialTheme.colorScheme.error,
            fontSize = 12.sp,
        )
        TextButton(onClick = { project?.let(gateway::loadRecordChoices) }) {
            Text(ui("Yeniden dene"))
        }
    }
    listOf("Şirket" to "company", "Tür" to "type", "Konum" to "location").forEach { (label, key) ->
        ChoiceField(
            label,
            draft[label].orEmpty(),
            data?.fields?.get(key).orEmpty(),
            data != null && !gateway.choicesBusy,
        ) {
            draft[label] = it
        }
    }
    if (project?.id == "personal") {
        Text(ui("Atananlar") + " · " + gateway.user, modifier = Modifier.padding(top = 12.dp))
        return
    }
    OutlinedButton(
        onClick = { assignees = true },
        enabled = data != null && !gateway.choicesBusy,
        modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
        contentPadding = PaddingValues(16.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(ui("Atananlar"), fontSize = 11.sp)
            Text(
                draft["Atananlar"].orEmpty().ifEmpty { ui("Kişi, rol veya şirket seçin") },
                modifier = Modifier.padding(top = 3.dp),
            )
        }
        Glyph("down")
    }
    if (assignees && data != null) {
        val selected =
            runCatching { JSONArray(draft["_assignments"] ?: "[]") }.getOrDefault(JSONArray())
        val keys =
            (0 until selected.length())
                .map {
                    selected.getJSONObject(it).let { p -> p.getString("type") to p.getString("id") }
                }
                .toSet()
        AlertDialog(
            onDismissRequest = { assignees = false },
            title = { Text(ui("Atananlar")) },
            text = {
                Column(Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState())) {
                    OutlinedTextField(
                        value = search,
                        onValueChange = { search = it },
                        label = { Text(ui("Ara")) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(8.dp))
                    data.principals
                        .filter { it.label.contains(search, ignoreCase = true) }
                        .forEach { p ->
                            val checked = (p.type to p.id) in keys
                            fun toggle() {
                                val next =
                                    if (checked) keys - (p.type to p.id) else setOf(p.type to p.id)
                                val values = data.principals.filter { (it.type to it.id) in next }
                                draft["_assignments"] =
                                    JSONArray()
                                        .apply {
                                            values.forEach {
                                                put(
                                                    JSONObject()
                                                        .put("type", it.type)
                                                        .put("id", it.id)
                                                )
                                            }
                                        }
                                        .toString()
                                draft["Atananlar"] = values.joinToString(", ") { it.label }
                            }
                            Row(
                                Modifier.fillMaxWidth()
                                    .clickable { toggle() }
                                    .padding(vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                RadioButton(selected = checked, onClick = { toggle() })
                                Column(Modifier.weight(1f)) {
                                    Text(p.label)
                                    Text(
                                        when (p.type) {
                                            "user" -> ui("Kişi")
                                            "role" -> ui("Rol")
                                            else -> ui("Şirket")
                                        },
                                        fontSize = 11.sp,
                                    )
                                }
                            }
                        }
                    if (data.principals.isEmpty())
                        Text(ui("Tanımlı kişi, şirket veya rol bulunamadı."))
                }
            },
            confirmButton = { TextButton(onClick = { assignees = false }) { Text(ui("Tamam")) } },
        )
    }
}
