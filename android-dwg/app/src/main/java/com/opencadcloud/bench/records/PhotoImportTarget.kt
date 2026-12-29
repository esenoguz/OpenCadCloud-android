package com.opencadcloud.bench

import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject

/** Saved across the system picker. Never put session contents in Activity state. */
internal data class PhotoImportTarget(
    private val identity: String,
    val x: Double, val y: Double, val angle: Double?,
) : java.io.Serializable {
    fun matches(binding: DraftBinding, account: String, session: String?): Boolean =
        identity == fingerprint(binding, account, session) &&
            x.isFinite() && y.isFinite() && angle?.isFinite() != false

    companion object {
        private fun fingerprint(binding: DraftBinding, account: String, session: String?): String {
            val data = JSONArray().put(binding.uri).put(binding.revision).put(binding.frame)
                .put(account).put(session ?: JSONObject.NULL).toString()
            return MessageDigest.getInstance("SHA-256").digest(data.toByteArray()).digestHex()
        }

        fun capture(binding: DraftBinding, account: String, session: String?, point: MeasurePoint, angle: Double?) =
            PhotoImportTarget(fingerprint(binding, account, session), point.x, point.y, angle)
    }
}

/** Validate on the worker. Only the final index rename holds the session lock. */
internal class PhotoPublication(
    private val sessions: CloudSessionStore, account: String,
    target: PhotoImportTarget, binding: DraftBinding,
) {
    private val generation = CloudSessionStore.changes.value
    private val revision = sessions.sessionRevision()
    init {
        check(target.matches(binding, account, revision))
        if (revision == null) check(account.isEmpty())
        else {
            val snapshot = JSONObject(checkNotNull(sessions.load()))
            check(snapshot.getString("base") + "/" + snapshot.getString("account") == account)
        }
    }

    fun commit(action: () -> Unit) {
        if (revision == null) sessions.publishLocal(generation, action)
        else sessions.publishIfCurrent(revision, action)
    }
}
