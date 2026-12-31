package com.opencadcloud.bench

import android.graphics.Bitmap
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import java.io.File
import kotlinx.coroutines.*
import org.json.JSONObject

internal data class PhotoRecipient(val id: String, val name: String, val company: String,
    val role: String, val group: String)

internal fun photoRecipients(directory: JSONObject, self: String): List<PhotoRecipient> {
    val users = directory.getJSONArray("users")
    val labels = directory.optJSONObject("roleLabels")
    return (0 until users.length()).mapNotNull {
        val row = users.getJSONObject(it)
        if (row.optBoolean("chatBlocked")) return@mapNotNull null
        val role = row.optString("role")
        PhotoRecipient(row.getString("id"), row.getString("name"), row.optString("company"),
            role, labels?.optString(role, role) ?: role)
    }.filter { it.id.isNotBlank() && it.id != self }.distinctBy { it.id }
}

internal data class PhotoAudience(val type: String, val id: String, val label: String)

internal fun photoAudience(people: List<PhotoRecipient>, selected: Collection<PhotoAudience>) =
    people.filter { person ->
        selected.any {
            when (it.type) {
                "user" -> person.id == it.id
                "role" -> person.role == it.id
                "company" -> person.company == it.id
                else -> false
            }
        }
    }.distinctBy { it.id }

private fun audiences(people: List<PhotoRecipient>): List<PhotoAudience> {
    val users = people.map {
        PhotoAudience("user", it.id, listOf(it.name, it.company).filter(String::isNotBlank).joinToString(" · "))
    }
    val groups = people.filter { it.role.isNotBlank() }.distinctBy { it.role }
        .map { PhotoAudience("role", it.role, it.group) }
    val companies = people.map { it.company }.filter(String::isNotBlank).distinct()
        .map { PhotoAudience("company", it, it) }
    return users + groups + companies
}

@Composable
internal fun DrawingPhotoShare(
    client: GatewayClient?, projects: List<CloudProject>, linked: String?,
    photos: List<DrawingPhoto>, close: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var spaces by remember(client) { mutableStateOf(projects) }
    val available = spaces.filterNot { it.id.substringAfter(':') == "personal" }
    var project by remember { mutableStateOf(available.firstOrNull { it.id == linked }) }
    var people by remember(project) { mutableStateOf(emptyList<PhotoRecipient>()) }
    var loading by remember(project) { mutableStateOf(false) }
    var error by remember(project) { mutableStateOf<String?>(null) }
    var query by remember(project) { mutableStateOf("") }
    val selected = remember(project) { mutableStateListOf<PhotoAudience>() }
    val choices = remember(people) { audiences(people) }
    var review by remember(project) { mutableStateOf(false) }
    var sending by remember { mutableStateOf(false) }
    val sent = remember { mutableStateListOf<String>() }
    val targets = photoAudience(people, selected)
    val current = project
    LaunchedEffect(current, client) {
        if (client == null) return@LaunchedEffect
        loading = true
        try {
            if (current == null) spaces = withContext(Dispatchers.IO) { client.projects() }
            else people = withContext(Dispatchers.IO) { client.photoDirectory(current.id) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            error = ui("Kişiler alınamadı.")
        } finally {
            loading = false
        }
    }
    fun send() {
        if (sending || current == null || client == null || targets.isEmpty()) return
        sending = true
        error = null
        val owner = client.accountId
        scope.launch {
            val job = currentCoroutineContext().job
            val temp = mutableListOf<File>()
            try {
                withContext(Dispatchers.IO) {
                    val limit = client.attachmentLimit(current.id)
                    // Export only the selected pixels. Never send original EXIF or the drawing.
                    for (photo in photos) {
                        ensureActive()
                        val file = File.createTempFile("share-", ".jpg", context.cacheDir)
                        temp.add(file)
                        val image = readPhoto(context, photo.path, 2560)
                        try {
                            file.outputStream().use { check(image.compress(Bitmap.CompressFormat.JPEG, 94, it)) }
                        } finally { image.recycle() }
                        require(file.length() in 1..limit)
                    }
                }
                for (person in targets) {
                    withContext(Dispatchers.IO) {
                        client.sendPhotos(current.id, person.id, temp) { job.isActive && owner == client.accountId }
                    }
                    sent.add(person.id)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                error = ui("Gönderim tamamlanamadı. Tekrar göndermeden önce mesajları kontrol edin.")
            } finally {
                temp.forEach { it.delete() }
                sending = false
            }
        }
    }
    AlertDialog(
        onDismissRequest = { if (!sending) close() },
        title = { Text(ui("Paylaş") + " · " + photos.size) },
        text = {
            Column {
                if (client == null) Text(ui("Oturum aç"))
                else if (current == null) {
                    Text(ui("Proje seç"))
                    LazyColumn(Modifier.heightIn(max = 310.dp)) {
                        items(available) { p -> TextButton({ project = p }) { Text(p.name) } }
                    }
                    if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                    else if (available.isEmpty() && error == null) Text(ui("Paylaşım için bir projeye katılın."))
                } else {
                    TextButton({ project = null }, enabled = !review) { Text(current.name) }
                    if (loading || sending) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (review) {
                        Text(ui("Seçilen fotoğraflar her alıcıya özel mesaj olarak gönderilecek."))
                        LazyColumn(Modifier.heightIn(max = 230.dp)) {
                            items(targets) { person ->
                                Text(listOf(person.name, person.company).filter(String::isNotBlank).joinToString(" · ") +
                                    if (person.id in sent) " ✓" else "")
                            }
                        }
                        if (sending || sent.isNotEmpty()) Text("${sent.size} / ${targets.size}")
                    } else if (!loading) {
                        OutlinedTextField(query, { query = it }, singleLine = true,
                            label = { Text(ui("Ara")) })
                        LazyColumn(Modifier.heightIn(max = 270.dp)) {
                            val labels = mapOf("user" to ui("Kişiler"), "role" to ui("Gruplar"), "company" to ui("Şirketler"))
                            for ((type, label) in labels) {
                                val rows = choices.filter { it.type == type && it.label.contains(query, true) }
                                if (rows.isNotEmpty()) item { Text(label, style = MaterialTheme.typography.titleSmall) }
                                items(rows) { option ->
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Checkbox(option in selected, { if (it) selected.add(option) else selected.remove(option) })
                                        Text(option.label, Modifier.weight(1f))
                                        if (option.type == "user" && client != null) {
                                            PersonActions(client, current.id, option.id, option.label) {
                                                selected.remove(option)
                                                people = people.filterNot { it.id == option.id }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        if (choices.isEmpty() && error == null) Text(ui("Tanımlı kişi, şirket veya rol bulunamadı."))
                    }
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        dismissButton = {
            TextButton({ if (review && sent.isEmpty() && error == null) review = false else close() },
                enabled = !sending) { Text(if (review && sent.isEmpty() && error == null) ui("Geri") else ui("Kapat")) }
        },
        confirmButton = {
            if (targets.isNotEmpty() && error == null && sent.size < targets.size)
                Button({ if (review) send() else review = true }, enabled = !sending) {
                    Text((if (review) ui("Gönder") else ui("Devam")) + " (${targets.size})")
                }
        },
    )
}
