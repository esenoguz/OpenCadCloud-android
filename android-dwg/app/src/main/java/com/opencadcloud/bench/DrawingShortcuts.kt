package com.opencadcloud.bench

import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import android.net.Uri
import java.security.MessageDigest
import org.json.JSONObject

internal class DrawingShortcuts(private val context: Context) {
    private val prefs = context.getSharedPreferences("drawing-shortcuts", Context.MODE_PRIVATE)

    fun supported() =
        context.getSystemService(ShortcutManager::class.java)?.isRequestPinShortcutSupported == true

    fun request(uri: Uri, name: String): Boolean {
        val id =
            MessageDigest.getInstance("SHA-256").digest(uri.toString().toByteArray()).joinToString(
                ""
            ) {
                "%02x".format(it)
            }
        check(
            prefs
                .edit()
                .putString(id, JSONObject().put("uri", uri.toString()).put("name", name).toString())
                .commit()
        )
        val intent =
            Intent(context, MainActivity::class.java)
                .setAction(Intent.ACTION_VIEW)
                .setData(Uri.parse("opencadcloud://drawing/$id"))
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val shortcut =
            ShortcutInfo.Builder(context, id)
                .setShortLabel(name.take(40).ifBlank { "DWG" })
                .setLongLabel(name)
                .setIcon(Icon.createWithResource(context, R.mipmap.ic_launcher))
                .setIntent(intent)
                .build()
        return context
            .getSystemService(ShortcutManager::class.java)
            .requestPinShortcut(shortcut, null)
    }

    fun resolve(uri: Uri): Pair<Uri, String>? {
        val id = uri.lastPathSegment ?: return null
        return runCatching {
                val item = JSONObject(prefs.getString(id, null) ?: return null)
                Uri.parse(item.getString("uri")) to item.getString("name")
            }
            .getOrNull()
    }
}
