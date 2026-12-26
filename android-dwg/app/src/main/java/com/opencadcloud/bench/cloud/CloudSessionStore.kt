package com.opencadcloud.bench

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.BadPaddingException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** All store instances share one publication lock. Keystore work and network
 * requests happen outside this section. Never publish a stale restore result. */
internal class SessionRevisions(
    private val current: () -> String?,
    private val persist: (String?) -> Unit,
) {
    private companion object { val lock = Any() }

    fun replace(value: String?) = synchronized(lock) { persist(value) }

    fun replaceIfCurrent(expected: String?, value: String?) =
        publishIfCurrent(expected) { persist(value) }

    fun publishIfCurrent(expected: String?, publish: () -> Unit): Boolean = synchronized(lock) {
        if (expected == null || expected != current()) return@synchronized false
        publish()
        true
    }
}

/** Device-bound session storage. Passwords are never persisted. */
class CloudSessionStore(context: Context) {
    companion object {
        private val generation = MutableStateFlow(0L)
        val changes = generation.asStateFlow()
    }

    private val prefs = context.getSharedPreferences("cloud-session", Context.MODE_PRIVATE)
    private val revisions = SessionRevisions(::sessionRevision) { value ->
        if (value == null) prefs.edit().clear().commit()
        else check(prefs.edit().putString("sealed", value).commit())
    }
    private val alias = "opencadcloud-cloud-session-v1"

    private fun key(create: Boolean = false): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let {
            return it
        }
        // Never replace the key when a locked device temporarily cannot provide it.
        check(create)
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            .apply {
                init(
                    KeyGenParameterSpec.Builder(
                            alias,
                            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                        )
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .build()
                )
            }
            .generateKey()
    }

    private fun seal(value: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(create = true))
        val data = cipher.iv + cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(data, Base64.NO_WRAP)
    }

    fun save(value: String) {
        revisions.replace(seal(value))
        generation.update { it + 1L }
    }

    internal fun refreshIfCurrent(expected: String, value: String): String? {
        val next = seal(value)
        if (!revisions.replaceIfCurrent(expected, next)) return null
        generation.update { it + 1L }
        return next
    }

    internal fun applyRestoredSession(expected: String, publish: () -> Unit) =
        revisions.publishIfCurrent(expected, publish)

    // Opaque change token only. Never log or persist outside the existing preferences.
    internal fun sessionRevision(): String? = prefs.getString("sealed", null)

    /** Serialize the final directory entry with logout. Never do bulk I/O here. */
    internal fun publishIfCurrent(expected: String?, publish: () -> Unit) {
        check(revisions.publishIfCurrent(expected, publish)) { "Oturum değişti." }
    }

    fun load(): String? = load { raw ->
        val data = Base64.decode(raw, Base64.NO_WRAP)
        require(data.size >= 12 + 16) // 12-byte IV and 128-bit authentication tag.
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, data, 0, 12))
        String(cipher.doFinal(data, 12, data.size - 12), Charsets.UTF_8)
    }

    internal fun load(decrypt: (String) -> String): String? {
        val raw = sessionRevision() ?: return null
        return try {
            decrypt(raw).takeIf { sessionRevision() == raw }
        } catch (failure: Exception) {
            // Malformed input and rejected authentication tags cannot recover. Keep the
            // sealed value for transient keystore failures and retry on the next read.
            when (failure) {
                is IllegalArgumentException, is BadPaddingException,
                is KeyPermanentlyInvalidatedException -> clearIfCurrent(raw)
            }
            null
        }
    }

    internal fun clearIfCurrent(expected: String?) {
        if (revisions.replaceIfCurrent(expected, null)) generation.update { it + 1L }
    }

    fun clear() {
        revisions.replace(null)
        generation.update { it + 1L }
    }
}
