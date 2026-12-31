package com.opencadcloud.bench

import android.content.Context
import android.content.ContextWrapper
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import java.util.UUID
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import org.json.JSONObject

/** Use a disposable alias and private preferences, independent of the signed-in account. */
internal fun checkSessionStorage(context: Context): String {
    val name = "session-check-" + UUID.randomUUID()
    val sandbox = object : ContextWrapper(context) {
        override fun getSharedPreferences(key: String, mode: Int) =
            super.getSharedPreferences(name, mode)
    }
    val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    check(!keys.containsAlias(name))
    try {
        val store = CloudSessionStore(sandbox, name)
        val snapshot = JSONObject().put("account", "synthetic")
            .put("expires", System.currentTimeMillis() + 60000).toString()
        store.save(snapshot)
        val first = Base64.decode(checkNotNull(store.sessionRevision()), Base64.NO_WRAP)
        check(first.size == 12 + snapshot.toByteArray().size + 16)
        val key = keys.getKey(name, null) as SecretKey
        val factory = SecretKeyFactory.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        val info = factory.getKeySpec(key, KeyInfo::class.java) as KeyInfo
        check(info.keySize == 256)
        check(key.encoded == null)
        check(info.origin == KeyProperties.ORIGIN_GENERATED)
        check(info.purposes == (KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT))
        val level = if (android.os.Build.VERSION.SDK_INT >= 31) info.securityLevel else -1
        check(info.blockModes.single() == KeyProperties.BLOCK_MODE_GCM)
        check(info.encryptionPaddings.single() == KeyProperties.ENCRYPTION_PADDING_NONE)
        val reopened = CloudSessionStore(sandbox, name)
        check(reopened.load() == snapshot)
        reopened.save(snapshot)
        val second = Base64.decode(checkNotNull(store.sessionRevision()), Base64.NO_WRAP)
        check(!first.copyOf(12).contentEquals(second.copyOf(12)))
        check(store.load() == snapshot)
        val reader = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        reader.init(javax.crypto.Cipher.DECRYPT_MODE, key, javax.crypto.spec.GCMParameterSpec(128, second.copyOf(12)))
        check(reader.doFinal(second, 12, second.size - 12).contentEquals(snapshot.toByteArray()))
        return "store=${keys.provider.name} cipher=${reader.provider.name} level=$level"
    } finally {
        try {
            check(context.deleteSharedPreferences(name))
        } finally {
            keys.deleteEntry(name)
            check(!keys.containsAlias(name))
        }
    }
}
