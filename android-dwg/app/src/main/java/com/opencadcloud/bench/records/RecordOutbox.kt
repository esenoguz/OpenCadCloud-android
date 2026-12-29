package com.opencadcloud.bench

import android.content.Context
import android.net.Uri
import android.util.AtomicFile
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal data class LocalRecord(
    val id: String,
    val kind: String,
    val fields: Map<String, String>,
    val owner: String = "",
    val remote: String = "",
    val number: String = "",
    val phase: String = "pending",
    val error: String = "",
    val uploaded: Map<String, String> = emptyMap(),
) {
    val project: String
        get() = fields["_project"].orEmpty()

    val status: String
        get() =
            when {
                phase == "synced" -> "Senkronize"
                phase == "sending" -> "Gönderiliyor…"
                phase == "uncertain" -> "Sunucuda kontrol gerekli · $error"
                error.isNotEmpty() -> error
                kind == "Not" && remote.isBlank() -> "Not kaydedildi"
                project.isBlank() || project.startsWith("demo:") ->
                    "Senkronizasyon için proje seçin"
                owner.isBlank() -> "Senkronizasyon için giriş yapın"
                else -> "Senkronizasyon bekleniyor"
            }

    fun json() =
        JSONObject()
            .put("id", id)
            .put("kind", kind)
            .put("fields", JSONObject(fields))
            .put("owner", owner)
            .put("remote", remote)
            .put("number", number)
            .put("phase", phase)
            .put("error", error)
            .put("uploaded", JSONObject(uploaded))

    companion object {
        fun parse(j: JSONObject): LocalRecord {
            fun map(key: String): Map<String, String> {
                val o = j.optJSONObject(key) ?: JSONObject()
                return o.keys().asSequence().associateWith { o.getString(it) }
            }
            val phase = j.optString("phase", "pending")
            return LocalRecord(
                j.getString("id"),
                j.getString("kind"),
                map("fields"),
                j.optString("owner"),
                j.optString("remote"),
                j.optString("number"),
                if (phase == "sending") "uncertain" else phase,
                j.optString("error"),
                map("uploaded"),
            )
        }
    }
}

// Match GatewayClient.createRecord: a drawing issue PUT uses the issue ID;
// standalone issues and all tasks POST a server-validated request ID.
private val createRequestId = Regex("[a-f0-9]{32}")
private val drawingIssueId = Regex("[a-zA-Z0-9-]+")

private fun LocalRecord.drawingIssue() =
    kind == "Issue" && !fields["_version"].isNullOrBlank() && fields.containsKey("_pinX")

// Offer only versions that reconcile can accept, including during the final preflight.
internal fun LocalRecord.recoveryCandidates(client: GatewayClient): List<LocalRecord> {
    require(owner.isNotBlank() && client.accountId == owner)
    return client.listRecords(kind, project, fields["_version"]?.takeIf { it.isNotBlank() })
}

private fun LocalRecord.canRetryCreate() =
    if (drawingIssue()) drawingIssueId.matches(fields["_remoteId"].orEmpty())
    else createRequestId.matches(fields["_requestId"].orEmpty())

/**
 * Durable outbox: persist before every mutation request; ambiguous creates retry only with a
 * persisted server identity.
 */
internal interface RecordStorage {
    fun read(): String?

    fun write(value: String)

    fun copyAttachments(id: String, fields: Map<String, String>): Map<String, String>

    fun attachment(uri: String): File = File(Uri.parse(uri).path ?: error("Ek bulunamadı."))
}

private class AndroidRecordStorage(private val context: Context) : RecordStorage {
    private val file = AtomicFile(File(context.filesDir, "records-v1.json"))

    override fun read(): String? =
        try {
            file.openRead().use { it.reader().readText() }
        } catch (e: java.io.FileNotFoundException) {
            null
        }

    override fun write(value: String) {
        file.commitContents { it.write(value.toByteArray()) }
    }

    override fun copyAttachments(id: String, fields: Map<String, String>): Map<String, String> {
        val data = fields.toMutableMap()
        val uris = fields["_attachmentUris"].orEmpty().lines().filter { it.isNotBlank() }
        val folder = File(context.filesDir, "record-attachments/$id").apply { mkdirs() }
        val created = mutableListOf<File>()
        val copies =
            try {
                uris.mapIndexed { index, value ->
                    val uri = Uri.parse(value)
                    if (uri.scheme == "file" && File(uri.path.orEmpty()).parentFile == folder) {
                        require(File(uri.path.orEmpty()).length() <= AttachmentCopy.MAX_BYTES) {
                            AttachmentCopy.LIMIT_MESSAGE
                        }
                        value
                    } else {
                        val target = File(folder, "$index-${UUID.randomUUID()}")
                        created.add(target)
                        context.contentResolver.openInputStream(uri)?.use { source ->
                            target.outputStream().use { AttachmentCopy.copy(source, it) }
                        } ?: error("Ek dosya okunamadı. Yeniden seçin.")
                        Uri.fromFile(target).toString()
                    }
                }
            } catch (error: Exception) {
                created.forEach { it.delete() }
                throw error
            }
        data["_attachmentUris"] = copies.joinToString("\n")
        return data
    }
}

// A recreated screen must see in-flight writes. Only the sender is serialized across HTTP calls.
private class RecordState {
    val sender = Mutex()
    val rows = MutableStateFlow<List<LocalRecord>>(emptyList())
    val ready = MutableStateFlow(false)
}

private object RecordStates {
    private val stores = java.util.WeakHashMap<RecordStorage, RecordState>()
    private val application = RecordState()

    @Synchronized
    fun forStorage(storage: RecordStorage): RecordState =
        if (storage is AndroidRecordStorage) application
        else stores.getOrPut(storage) { RecordState() }
}

internal class ReviewChanged : IllegalStateException()

/** Compare the reviewed row and the visible remote attachment identities before retrying. */
internal data class AttachmentReview(val row: LocalRecord, val attachments: List<Attachment>) {
    data class Attachment(val id: String, val name: String, val size: Long)

    companion object {
        fun capture(row: LocalRecord, item: JSONObject): AttachmentReview {
            require(item.getString("id") == row.remote)
            val files = if (item.has("attachments")) item.getJSONArray("attachments") else null
            return AttachmentReview(row, List(files?.length() ?: 0) { index ->
                val file = files!!.getJSONObject(index)
                Attachment(file.getString("id").also { require(it.isNotBlank()) }, file.optString("name"), file.optLong("size", -1))
            })
        }
    }
}

internal class RecordOutbox(
    private val storage: RecordStorage,
    private val networkAllowed: () -> Boolean = { true },
    private val resolveBinding: (LocalRecord) -> Map<String, String> = { emptyMap() },
) {
    constructor(
        context: Context
    ) : this(
        AndroidRecordStorage(context),
        { SyncNetworkPolicy.allows(context) },
        { row ->
            row.fields["_drawing"]
                ?.takeIf { it.isNotBlank() }
                ?.let { DrawingSync(context).recordBinding(Uri.parse(it)) }
                .orEmpty()
        },
    )

    private val state = RecordStates.forStorage(storage)
    val rows = state.rows
    val ready = state.ready

    suspend fun load() =
        withContext(Dispatchers.IO) {
            synchronized(state) {
                if (ready.value) return@synchronized
                val data = JSONArray(storage.read() ?: "[]")
                rows.value =
                    (0 until data.length()).map { LocalRecord.parse(data.getJSONObject(it)) }
                ready.value = true
            }
        }

    private fun persist(values: List<LocalRecord>) {
        storage.write(JSONArray().apply { values.forEach { put(it.json()) } }.toString())
        rows.value = values
    }

    private fun put(row: LocalRecord) {
        persist(rows.value.filterNot { it.id == row.id } + row)
    }

    private fun replace(expected: LocalRecord, next: LocalRecord): Boolean = synchronized(state) {
        if (expected !in rows.value) return@synchronized false
        put(next)
        true
    }

    suspend fun save(
        kind: String,
        fields: Map<String, String>,
        owner: String,
        existing: String? = null,
    ) =
        withContext(Dispatchers.IO) {
            synchronized(state) {
                check(ready.value) { "Kayıtlar henüz hazır değil." }
                if (fields.containsKey("_drawing"))
                    require(RecordWorkflow.canSave(kind, fields, owner)) {
                        "Başlık, proje ve atamaları kontrol edin."
                    }
                val old = rows.value.find { it.id == existing }
                require(
                    old == null ||
                        (old.remote.isEmpty() &&
                            old.phase !in listOf("sending", "uncertain") &&
                            (old.owner.isEmpty() || old.owner == owner))
                )
                require(fields["_owner"].isNullOrBlank() || fields["_owner"] == owner) {
                    "Oturum değişti."
                }
                require(
                    old == null ||
                        old.project.isBlank() ||
                        old.project == fields["_project"].orEmpty()
                ) {
                    "Taslağın projesi değiştirilemez."
                }
                val id = old?.id ?: UUID.randomUUID().toString()
                val data =
                    storage.copyAttachments(id, fields).toMutableMap().apply {
                        putIfAbsent("_requestId", UUID.randomUUID().toString().replace("-", ""))
                    }
                put(LocalRecord(id, kind, data, old?.owner?.ifEmpty { owner } ?: owner))
                id
            }
        }

    suspend fun reconcile(
        client: GatewayClient,
        id: String,
        remote: LocalRecord?,
        review: AttachmentReview? = null,
    ) =
        withContext(Dispatchers.IO) {
            val owner = client.accountId
            val generation = CloudSessionStore.changes.value
            fun checkSession() = check(
                owner.isNotBlank() && client.accountId == owner && CloudSessionStore.changes.value == generation
            ) { "Oturum değişti." }
            state.sender.withLock {
                checkSession()
                val row = rows.value.first { it.id == id }
                fun put(next: LocalRecord) {
                    checkSession()
                    check(replace(row, next))
                }
                require(row.owner == owner && row.phase == "uncertain")
                require((review != null) == row.remote.isNotBlank())
                val version = row.fields["_version"].orEmpty()
                if (remote != null) {
                    require(remote.owner == owner && remote.project == row.project && remote.kind == row.kind)
                    require(remote.remote.isNotBlank())
                    require(version.isBlank() || version == remote.fields["_version"])
                    // An ambiguous attachment must not move to another record or version.
                    if (row.remote.isNotBlank()) {
                        require(remote.remote == row.remote && version == remote.fields["_version"].orEmpty())
                    }
                }
                if (remote != null || row.remote.isNotBlank()) {
                    val target = remote?.remote ?: row.remote
                    val targetVersion = remote?.fields?.get("_version") ?: version
                    val item = client.readRecord(row.kind, row.project, target, targetVersion)
                    if (review != null && review != AttachmentReview.capture(row, item)) {
                        throw ReviewChanged()
                    }
                    put(
                        row.copy(
                            remote = target,
                            number = item.optString("number", row.number),
                            phase = "pending",
                            error = "",
                            fields = if (targetVersion == version) row.fields else row.fields + ("_version" to targetVersion),
                        )
                    )
                } else {
                    // Only explicit recovery may supply a missing identity. Keep any
                    // existing identity so a delayed receipt cannot create a duplicate.
                    row.recoveryCandidates(client)
                    val key = if (row.drawingIssue()) "_remoteId" else "_requestId"
                    val fields = if (row.canRetryCreate()) row.fields
                        else row.fields + (key to UUID.randomUUID().toString().replace("-", ""))
                    put(row.copy(phase = "pending", error = "", fields = fields))
                }
            }
        }

    suspend fun sync(client: GatewayClient, current: () -> Boolean = { true }) =
        withContext(Dispatchers.IO) {
            val owner = client.accountId
            val generation = CloudSessionStore.changes.value
            fun allowed() = isActive && owner.isNotBlank() && owner == client.accountId &&
                generation == CloudSessionStore.changes.value && current() && networkAllowed()
            state.sender.withLock {
                if (!ready.value || !allowed()) return@withLock
                for (row in
                    rows.value.filter { it.owner == owner && it.remote.isBlank() }) {
                    fun put(next: LocalRecord) = replace(row, next)
                    // Do not change the project, endpoint or drawing version of an in-flight create.
                    if (row.kind == "Not" || row.phase == "uncertain" || RecordWorkflow.standalone(row.fields)) continue
                    val binding = resolveBinding(row)
                    // Recover device pins saved before personal tracking had a space ID.
                    if (row.phase == "pending" && row.project.isBlank() &&
                        row.fields.containsKey("_drawing") && row.fields["_version"].isNullOrBlank() &&
                        binding.isEmpty() && row.fields["_owner"] == row.owner) {
                        val fields = row.fields.toMutableMap()
                        RecordWorkflow.bindPin(fields, emptyMap(), row.owner, row.owner)
                        put(row.copy(fields = fields, error = ""))
                        continue
                    }
                    if (
                        binding["_owner"] == row.owner &&
                            (row.project.isBlank() || binding["_project"] == row.project) &&
                            (row.fields["_sourceHash"].isNullOrBlank() ||
                                binding["_syncedHash"] == row.fields["_sourceHash"])
                    ) {
                        put(
                            row.copy(
                                fields =
                                    row.fields +
                                        binding.filterKeys {
                                            it in setOf("_project", "_version", "_fileVersion")
                                        }
                            )
                        )
                    }
                }
                rows.value
                    .filter {
                        it.kind != "Not" &&
                            it.owner == owner &&
                            it.phase !in listOf("synced", "sending") &&
                            (it.phase != "uncertain" || (it.remote.isBlank() && it.canRetryCreate())) &&
                            it.project.isNotBlank() &&
                            !it.project.startsWith("demo:")
                    }
                    .forEach { initial ->
                        if (!allowed()) return@withLock
                        var row = initial
                        var expected = initial
                        fun put(next: LocalRecord) {
                            check(replace(expected, next))
                            expected = next
                        }
                        try {
                            if (row.remote.isEmpty()) {
                                if (
                                    row.fields.containsKey("_drawing") &&
                                        !RecordWorkflow.canSend(row.kind, row.fields, row.owner)
                                ) {
                                    put(
                                        row.copy(
                                            error =
                                                "Gönderim için bulut bağlantısı ve atanan kişi bekleniyor."
                                        )
                                    )
                                    return@forEach
                                }
                                recordPayload(
                                    row.fields
                                ) // Validate before marking the network mutation as uncertain.
                                // Read-only preflight keeps offline records retryable without
                                // risking duplicate creates.
                                val choices = client.recordChoices(row.project)
                                val count = row.fields["_attachmentUris"].orEmpty().lineSequence().count { it.isNotBlank() }
                                require(choices.acceptsAttachments(count)) {
                                    ui("Ekler") + " · " + ui("En fazla") + " " + choices.attachmentCount
                                }
                                if (!allowed()) return@withLock
                                row = row.copy(phase = "sending", error = "")
                                put(row)
                                val response =
                                    client.createRecord(row.kind, row.project, row.fields, ::allowed)
                                row =
                                    row.copy(
                                        remote = response.getString("id"),
                                        number = response.optString("number"),
                                        phase = "pending",
                                    )
                                put(row)
                            }
                            if (!allowed()) return@withLock
                            var remote =
                                client.readRecord(
                                    row.kind,
                                    row.project,
                                    row.remote,
                                    row.fields["_version"].orEmpty(),
                                )
                            row = row.copy(number = remote.optString("number", row.number))
                            put(row)
                            val names = row.fields["Ekler"].orEmpty().lines()
                            val uris =
                                row.fields["_attachmentUris"].orEmpty().lines().filter {
                                    it.isNotBlank()
                                }
                            val byteLimit by lazy { client.attachmentLimit(row.project) }
                            uris.forEachIndexed { index, uri ->
                                if (!allowed()) return@withLock
                                var metadata = row.uploaded[uri]?.let { JSONObject(it) }
                                if (metadata == null) {
                                    val attachment = storage.attachment(uri)
                                    require(
                                        attachment.length() <= byteLimit
                                    ) {
                                        "Ek dosya projenin boyut sınırını aşıyor."
                                    }
                                    if (!allowed()) return@withLock
                                    metadata =
                                        client.uploadRecordAttachment(
                                            row.kind,
                                            row.project,
                                            row.remote,
                                            names.getOrElse(index) { "Ek" },
                                            attachment,
                                            row.fields["_version"].orEmpty(),
                                            beforeCommit = {
                                                // No stable attachment request ID. Persist the risk before
                                                // the last bytes can reach the server, even across process death.
                                                val sending = row.copy(phase = "sending", error = "")
                                                put(sending)
                                                row = sending
                                            },
                                            allowed = ::allowed,
                                        )
                                    require(metadata.getString("id").isNotBlank())
                                    val received = row.copy(
                                        phase = "pending",
                                        uploaded = row.uploaded + (uri to metadata.toString()),
                                    )
                                    put(received)
                                    row = received
                                }
                                val attachments = remote.optJSONArray("attachments") ?: JSONArray()
                                if (
                                    (0 until attachments.length()).none {
                                        attachments.getJSONObject(it).optString("id") ==
                                            metadata!!.getString("id")
                                    }
                                ) {
                                    if (!allowed()) return@withLock
                                    client.appendRecordAttachment(
                                        row.kind,
                                        row.project,
                                        row.remote,
                                        metadata!!,
                                        row.fields["_version"].orEmpty(),
                                    )
                                    if (!allowed()) return@withLock
                                    remote =
                                        client.readRecord(
                                            row.kind,
                                            row.project,
                                            row.remote,
                                            row.fields["_version"].orEmpty(),
                                        )
                                }
                            }
                            if (uris.isNotEmpty()) {
                                val linked = remote.optJSONArray("attachments") ?: JSONArray()
                                val ids = (0 until linked.length()).map { linked.getJSONObject(it).getString("id") }.toSet()
                                check(uris.all { uri -> row.uploaded[uri]?.let { JSONObject(it).getString("id") in ids } == true }) {
                                    ui("Ekler") + " · " + ui("Senkronizasyon bekleniyor")
                                }
                            }
                            put(row.copy(phase = "synced", error = ""))
                        } catch (e: Exception) {
                            if (expected !in rows.value) return@forEach
                            val ambiguous =
                                (initial.phase == "uncertain" && row.remote.isBlank()) ||
                                    (row.phase == "sending" && !(e is GatewayFailure && e.status in 400..499))
                            replace(expected,
                                row.copy(
                                    phase = if (ambiguous) "uncertain" else "pending",
                                    error =
                                        if (ambiguous) "Yanıt alınamadı; tekrar gönderilmedi."
                                        else e.message ?: "Bağlantı bekleniyor",
                                )
                            )
                        }
                    }
            }
        }
}
