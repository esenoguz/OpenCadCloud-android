package com.opencadcloud.bench

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Device-bound session storage. Passwords are never persisted. */
class CloudSessionStore(context: Context) {
    private val prefs = context.getSharedPreferences("cloud-session", Context.MODE_PRIVATE)
    private val alias = "opencadcloud-cloud-session-v1"

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let {
            return it
        }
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

    fun save(value: String) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val data = cipher.iv + cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        check(
            prefs.edit().putString("sealed", Base64.encodeToString(data, Base64.NO_WRAP)).commit()
        )
    }

    // Opaque change token only. Never log or persist outside the existing preferences.
    internal fun sessionRevision(): String? = prefs.getString("sealed", null)

    fun load(): String? {
        val raw = sessionRevision() ?: return null
        return runCatching {
                val data = Base64.decode(raw, Base64.NO_WRAP)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(
                    Cipher.DECRYPT_MODE,
                    key(),
                    GCMParameterSpec(128, data.copyOfRange(0, 12)),
                )
                String(cipher.doFinal(data.copyOfRange(12, data.size)), Charsets.UTF_8)
            }
            .getOrElse {
                clear()
                null
            }
    }

    fun clear() {
        prefs.edit().clear().commit()
    }
}
