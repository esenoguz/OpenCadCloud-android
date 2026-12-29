package com.opencadcloud.bench

import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import java.security.MessageDigest
import org.json.JSONObject

/** Full-screen tablet fixture. Dispatch only to the synthetic document's own foreground activity. */
internal fun Instrumentation.checkLineGesture() {
    val lab = "com.opencadcloud.acadrust.lab"
    check(targetContext.packageName == lab)
    val uri = Uri.parse("content://$lab.documents/document/Versions61%2FAC1032-recoverdim.dwg")
    fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).digestHex()
    fun verifySource() {
        val bytes = targetContext.contentResolver.openInputStream(uri)!!.use { it.readBytes() }
        check(hash(bytes).equals("7175eb31bdcfbbfcffcacd26ea30688590d36f1149887a9f80c729ebbe334d94", true))
    }
    verifySource()
    val store = targetContext.getSharedPreferences(
        "drawing-drafts-" + hash(uri.toString().toByteArray()), Context.MODE_PRIVATE)
    val key = hash("$uri\nedit".toByteArray())
    fun command(): DraftCommand? {
        val raw = store.getString(key, null) ?: return null
        val state = JSONObject(raw).getJSONObject("state")
        return DraftSession.command(state.optJSONObject("command"))
    }
    check(command() == null) { "Expected an empty edit journal" }
    val page = startActivitySync(Intent(targetContext, MainActivity::class.java)
        .setAction(Intent.ACTION_VIEW).setData(uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    fun pause(ms: Long) { SystemClock.sleep(ms); waitForIdleSync() }
    var down = 0L
    fun event(action: Int, x: Float, y: Float, secondX: Float? = null) {
        runOnMainSync {
            check(page.hasWindowFocus() && page.window.decorView.width == 2800 &&
                page.window.decorView.height == 1840 && page.intent.data == uri)
            val now = SystemClock.uptimeMillis()
            if (action == MotionEvent.ACTION_DOWN) down = now
            val count = if (secondX == null) 1 else 2
            val pointers = Array(count) { MotionEvent.PointerProperties().apply {
                id = it
                toolType = MotionEvent.TOOL_TYPE_FINGER
            } }
            val coords = Array(count) { MotionEvent.PointerCoords().apply {
                this.x = if (it == 0) x else requireNotNull(secondX)
                this.y = y
                pressure = 1f
                size = 1f
            } }
            val touch = MotionEvent.obtain(down, now, action, count, pointers, coords,
                0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
            try { page.dispatchTouchEvent(touch) } finally { touch.recycle() }
        }
    }
    fun tap(x: Float, y: Float, duration: Long = 65) {
        event(MotionEvent.ACTION_DOWN, x, y)
        pause(duration)
        event(MotionEvent.ACTION_UP, x, y)
        pause(400)
    }
    pause(1800)
    tap(1070f, 1744f, 810)
    tap(1560f, 1740f)
    tap(671f, 1270f)
    tap(2128f, 1270f)
    val line = requireNotNull(command())
    check(line.tool == DraftTool.LINE && line.handle == 0L && line.valid())
    event(MotionEvent.ACTION_DOWN, 2128f, 1270f)
    pause(70)
    event(MotionEvent.ACTION_MOVE, 1910f, 1270f)
    pause(250)
    check(command()?.points?.last() != line.points.last() && command()?.valid() == true)
    val second = 1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT
    event(MotionEvent.ACTION_POINTER_DOWN or second, 1910f, 1270f, 915f)
    pause(75)
    event(MotionEvent.ACTION_MOVE, 2040f, 1270f, 785f)
    pause(75)
    event(MotionEvent.ACTION_POINTER_UP or second, 2040f, 1270f, 785f)
    event(MotionEvent.ACTION_UP, 2040f, 1270f)
    pause(350)
    check(command() == line) { "Pinch moved a line endpoint" }
    verifySource()
    tap(845f, 1740f)
    check(command() == null)
    runOnMainSync { page.finish() }
}
