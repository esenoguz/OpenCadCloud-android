package com.opencadcloud.bench

import android.content.Context
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.locks.ReentrantLock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

// Only one process-local sync at a time. A user can still edit while an upload is running.
private val photoTransfer = ReentrantLock()
internal val photoChanges = MutableStateFlow(0L)

// Some devices defer JobScheduler while the app is in the background. Observe reconnects
// once per process. The persisted job still handles process death and longer outages.
internal object PhotoReconnect {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var listener: kotlinx.coroutines.Job? = null

    @Synchronized
    fun start(app: Context) {
        if (listener?.isActive == true) return
        listener = scope.launch {
            try {
                SyncNetworkPolicy.observe(app).collect { (_, connected) ->
                    val sessions = CloudSessionStore(app)
                    val generation = sessions.sessionRevision()
                    val client = GatewayClient(CLOUD_ORIGIN)
                    val session = sessions.loadFor(client) ?: return@collect
                    // The first Wi-Fi capabilities update often precedes DNS availability.
                    // Load the local account first and let the authenticated manifest validate it.
                    try {
                        client.restoreSession(session, offline = true)
                    } catch (_: GatewayFailure) {
                        return@collect
                    }
                    fun current() = isActive && sessions.sessionRevision() == generation
                    if (!connected) {
                        val pending = DrawingSync(app).photoLinks(client.accountId).keys.any { uri ->
                            DrawingPhotoStore(app, client.base + "/" + client.accountId, uri).hasPending()
                        }
                        if (pending && current()) DrawingSync.schedule(app, photos = true)
                        return@collect
                    }
                    for (pause in listOf(1500L, 4000L, 15000L)) {
                        delay(pause)
                        if (!current()) break
                        if (!SyncNetworkPolicy.allows(app)) continue
                        if (!uploadPendingPhotos(app, client, ::current)) break
                    }
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // JobScheduler remains registered even if network callbacks are unavailable.
            }
        }
    }
}

private val photoDigest = Regex("[a-fA-F0-9]{64}")

// A POST may have committed before the reply was lost. Compare the complete
// published state, never just the UUID, byte count or the newer generation.
private fun matchesPhotoReceipt(
    photo: DrawingPhoto, head: RemotePhoto, allowed: () -> Boolean,
): Boolean {
    if (photo.id != head.id || photo.deleted != head.deleted ||
        photo.x != head.x || photo.y != head.y || photo.angle != head.angle
    ) return false
    if (photo.deleted) return head.size == 0L && head.sha256.isEmpty()
    if (head.size !in 1L..(32L * 1024 * 1024) || !photoDigest.matches(head.sha256)) return false
    val source = File(photo.path)
    if (!source.isFile || source.length() != head.size) return false
    val digest = MessageDigest.getInstance("SHA-256")
    try {
        source.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            var remaining = head.size
            while (remaining > 0L) {
                if (Thread.currentThread().isInterrupted || !allowed()) return false
                val n = input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
                if (n <= 0) return false
                digest.update(buffer, 0, n)
                remaining -= n
            }
            if (input.read() != -1) return false
        }
    } catch (_: IOException) {
        // A concurrent replace/delete may already have retired this file.
        return false
    }
    return digest.digest().digestHex().equals(head.sha256, ignoreCase = true)
}

internal fun syncDrawingPhotos(
    store: DrawingPhotoStore,
    transport: PhotoTransport,
    project: String,
    file: String,
    cacheDir: File,
    allowed: () -> Boolean,
): Boolean = syncDrawingPhotos(store, transport, project, file, cacheDir, allowed, store::markSynced)

private fun syncDrawingPhotos(
    store: DrawingPhotoStore,
    transport: PhotoTransport,
    project: String,
    file: String,
    cacheDir: File,
    allowed: () -> Boolean,
    acknowledge: (DrawingPhoto, String, String) -> Boolean,
): Boolean {
    if (!allowed()) return false
    val key = "$project/$file"
    val remote = transport.manifest(project, file).associateBy { it.id }
    if (!allowed()) return false
    val local = store.all().associateBy { it.id }
    var complete = true
    for (item in local.values) {
        if (!item.dirty || (item.remoteFile.isNotEmpty() && item.remoteFile != key)) continue
        if (!allowed()) return false
        val head = remote[item.id]
        // A previously acknowledged photo must remain bound to its file.
        // Missing manifest data is not a receipt for an earlier upload.
        if ((item.revision.isNotEmpty() && (item.remoteFile != key || head == null)) ||
            (head != null && !photoDigest.matches(head.revision))
        ) {
            complete = false
            continue
        }
        try {
            val revision = when {
                head != null && (head.deleted || head.revision != item.revision) -> {
                    if (!matchesPhotoReceipt(item, head, allowed)) {
                        complete = false
                        continue
                    }
                    head.revision
                }
                // Cancel a local-only pin removed before its first publication.
                item.deleted && head == null && item.remoteFile.isEmpty() -> ""
                else -> transport.publish(project, file, item, allowed)
            }
            if (Thread.currentThread().isInterrupted || !allowed()) return false
            if (!acknowledge(item, revision, key)) complete = false
        } catch (e: GatewayFailure) {
            // A concurrent writer must never be overwritten by an offline edit.
            if (e.status !in setOf(400, 403, 409, 413)) throw e
            complete = false
        }
    }
    for (item in remote.values) {
        if (!allowed()) return false
        val existing = local[item.id]
        if (existing?.dirty == true || (existing != null && existing.remoteFile != key)) continue
        if (item.deleted && existing == null) continue
        if (!item.deleted && existing?.revision == item.revision &&
            File(existing.path).let { it.isFile && it.length() == item.size }) continue
        val temp = if (item.deleted) null else File.createTempFile("pin-", ".img", cacheDir)
        try {
            if (temp != null) transport.download(project, file, item, temp, allowed)
            if (!allowed()) return false
            if (!store.applyRemote(existing, item.id, item.x, item.y, item.angle,
                    item.revision, key, temp)) complete = false
        } finally {
            temp?.delete()
        }
    }
    return complete && !store.hasPending()
}

internal fun syncPhotoLink(
    context: Context, client: GatewayClient, uri: String, store: DrawingPhotoStore,
    link: Pair<String, String>, current: () -> Boolean,
): Boolean {
    if (!photoTransfer.tryLock()) return false
    try {
        val links = DrawingSync(context)
        val owner = client.accountId
        val sessions = CloudSessionStore(context)
        val generation = sessions.sessionRevision() ?: return false
        fun active() = current() && client.accountId == owner && sessions.sessionRevision() == generation
        var nextCheck = 0L
        val allowed = fun(): Boolean {
            if (!active()) return false
            val now = android.os.SystemClock.elapsedRealtime()
            if (now < nextCheck) return true
            if (!SyncNetworkPolicy.allows(context) || links.markupLink(uri, owner) != link) return false
            nextCheck = now + 250
            return active()
        }
        return syncDrawingPhotos(store, client.photoTransport(), link.first, link.second,
            context.cacheDir, allowed) { item, revision, key ->
            // Never reuse the transfer throttle for a durable acknowledgement.
            // Do all network, link and image work outside the session lock.
            nextCheck = 0L
            if (!allowed()) false else {
                var accepted = false
                sessions.publishIfCurrent(generation) {
                    if (active()) accepted = store.markSynced(item, revision, key)
                }
                accepted
            }
        }
    } finally {
        photoTransfer.unlock()
    }
}

internal fun uploadPendingPhotos(context: Context, client: GatewayClient, current: () -> Boolean): Boolean {
    val owner = client.accountId
    val account = client.base + "/" + owner
    var retry = false
    for ((uri, link) in DrawingSync(context).photoLinks(owner)) {
        if (!current()) return true
        val store = DrawingPhotoStore(context, account, uri)
        try {
            if (!store.hasPending()) continue
            if (!syncPhotoLink(context, client, uri, store, link, current)) retry = true
            photoChanges.update { it + 1L }
        } catch (_: Exception) {
            retry = true
        }
    }
    return retry
}
