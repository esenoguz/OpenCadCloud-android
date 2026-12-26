package com.opencadcloud.bench

import android.content.Context
import java.io.File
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
                    val session = sessions.load() ?: return@collect
                    val client = GatewayClient(CLOUD_ORIGIN)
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

internal fun syncDrawingPhotos(
    store: DrawingPhotoStore,
    transport: PhotoTransport,
    project: String,
    file: String,
    cacheDir: File,
    allowed: () -> Boolean,
): Boolean {
    if (!allowed()) return false
    val key = "$project/$file"
    val remote = transport.manifest(project, file).associateBy { it.id }
    val local = store.all().associateBy { it.id }
    var complete = true
    for (item in local.values) {
        if (!item.dirty || (item.remoteFile.isNotEmpty() && item.remoteFile != key)) continue
        if (!allowed()) return false
        val head = remote[item.id]
        if (item.deleted && (head == null || head.deleted)) {
            // No remote object can be resurrected by acknowledging an absent photo.
            store.markSynced(item, head?.revision.orEmpty(), key)
            continue
        }
        try {
            val revision = transport.publish(project, file, item, allowed)
            if (!allowed()) return false
            if (!store.markSynced(item, revision, key)) complete = false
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
        var nextCheck = 0L
        val allowed = fun(): Boolean {
            if (!current() || client.accountId != owner) return false
            val now = android.os.SystemClock.elapsedRealtime()
            if (now < nextCheck) return true
            if (!SyncNetworkPolicy.allows(context) || links.markupLink(uri, owner) != link) return false
            nextCheck = now + 250
            return true
        }
        return syncDrawingPhotos(store, client.photoTransport(), link.first, link.second,
            context.cacheDir, allowed)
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
