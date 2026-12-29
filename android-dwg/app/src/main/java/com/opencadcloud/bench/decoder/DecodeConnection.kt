package com.opencadcloud.bench

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ResultReceiver
import android.os.Message
import android.os.Messenger

/** One main-thread binding per open. A late service callback belongs only to this job. */
internal class DecodeConnection(
    private val context: Context,
    private val cleanup: (Boolean) -> Unit,
    private val lost: (String) -> Unit,
) : ServiceConnection {
    private var pending: Bundle? = null
    private var endpoint: Messenger? = null
    private var submitted = false
    private var bound = false
    private var finished = false

    fun bind(args: Bundle, receive: (Int, Bundle?) -> Unit) {
        check(!finished && !submitted)
        submitted = true
        args.putParcelable("receiver", object : ResultReceiver(Handler(Looper.getMainLooper())) {
            override fun onReceiveResult(code: Int, data: Bundle?) {
                if (!finished) receive(code, data)
            }
        })
        pending = args
        prepare()
        if (!bound) fail("Çizim motoru başlatılamadı.") else deliver()
    }

    // Binding alone grants no descriptor or broker access. The verified
    // request and the isolated service can become ready in either order.
    fun prepare() {
        if (bound || finished) return
        bound = try {
            context.bindService(Intent(context, DecodeService::class.java), this, Context.BIND_AUTO_CREATE)
        } catch (_: RuntimeException) {
            false
        }
        // Android may register the connection even if binding returns false.
        if (!bound) runCatching { context.unbindService(this) }
    }

    override fun onServiceConnected(name: ComponentName, binder: IBinder) {
        if (finished || !bound) return
        endpoint = Messenger(binder)
        deliver()
    }

    private fun deliver() {
        val service = endpoint ?: return
        val args = pending ?: return
        pending = null
        try {
            service.send(Message.obtain().apply { data = args })
        } catch (_: Exception) {
            fail("Çizim motoruna bağlanılamadı.")
        }
    }

    override fun onServiceDisconnected(name: ComponentName) =
        fail("Çizim motoru sistem tarafından kapatıldı. Dosya değiştirilmedi.")

    override fun onBindingDied(name: ComponentName) = onServiceDisconnected(name)
    override fun onNullBinding(name: ComponentName) = fail("Çizim motoru başlatılamadı.")

    private fun fail(message: String) {
        if (finished) return
        if (!submitted) {
            // A speculative binding failed. Retry normally once the job exists.
            unbind()
            return
        }
        finish()
        lost(message)
    }

    fun finish(success: Boolean = false) {
        if (finished) return
        finished = true
        pending = null
        unbind()
        cleanup(success)
    }

    private fun unbind() {
        endpoint = null
        if (bound) runCatching { context.unbindService(this) }
        bound = false
    }
}
