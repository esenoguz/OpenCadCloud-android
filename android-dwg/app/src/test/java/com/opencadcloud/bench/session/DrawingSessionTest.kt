package com.opencadcloud.bench.session

import com.opencadcloud.bench.DraftBinding
import com.opencadcloud.bench.DrawingSaveResult
import com.opencadcloud.bench.DrawingSaveResume
import java.util.concurrent.CompletableFuture
import kotlinx.coroutines.runBlocking
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class DrawingSessionTest {
    private val a = DocumentTab("folder-a/plan.dwg", "cache/a", "plan.dwg")
    private val b = DocumentTab("folder-b/plan.dwg", "cache/b", "plan.dwg")

    @Test fun recreationOnlyFollowsTheSameTabAndSave() = runBlocking {
        val tabs = DocumentTabs().opened(a).opened(b)
        val transaction = CompletableFuture<DrawingSaveResult>()
        val pending = DrawingSaveResume.Pending(tabs.current!!, transaction)
        val resume = DrawingSaveResume().apply { this.pending = pending }
        val snapshot = DocumentTabs.restore(tabs.encode())
        assertSame(pending, resume.find(pending.token, snapshot))
        assertNull(resume.find(null, snapshot))
        assertNull(resume.find(pending.token, snapshot.opened(a)))
        assertNull(resume.find(pending.token, snapshot.opened(b.copy(source = "changed"))))
        val failure = IOException("storage full")
        transaction.completeExceptionally(failure)
        assertSame(failure, resume.find(pending.token, snapshot)!!.outcome.await().exceptionOrNull())
        resume.pending = DrawingSaveResume.Pending(snapshot.current!!, CompletableFuture())
        assertNull(resume.find(pending.token, snapshot))
    }

    @Test fun delayedFrameCannotChangeNewTabOrReopenedDocument() {
        val requests = DrawingRequests()
        val first = requests.begin(a.source)
        val second = requests.begin(b.source)
        var viewport = "initial"
        fun publish(request: DrawingRequests.Request) {
            if (requests.accepts(request)) viewport = request.uri
        }
        publish(second)
        publish(first)
        assertEquals(b.source, viewport)

        val reopened = requests.begin(a.source)
        assertFalse(requests.accepts(first))
        assertTrue(requests.accepts(reopened))
        requests.cancel()
        assertFalse(requests.accepts(reopened))
    }

    @Test fun switchingKeepsVerifiedTabUntilFrameAndClosingRestoresNeighbor() {
        val initial = DrawingSession().presented(a, false).presented(b, false)
        val pending = initial.opening(a.key, null)
        assertEquals(b.key, pending.tabs.active)
        assertEquals(a.key, pending.displayedTabs.active)
        assertEquals(b.key, pending.finishOpening().displayedTabs.active)
        val active = pending.presented(a, false)
        assertEquals(2, active.tabs.items.size)
        assertEquals(a, active.existing("alias", a.source))
        assertEquals(a, active.existing(a.key, "different-copy"))
        val closed = active.close(a.key)
        assertEquals(b.key, closed.tabs.active)
        assertFalse(closed.tabs.shown)
        assertNull(closed.close(b.key).tabs.current)
    }

    @Test fun offlineOrInterruptedRefreshKeepsLocalRevision() {
        val revision = DraftBinding(a.source, "local-edit", "frame")
        var state = DrawingSession(binding = revision)
        OpenDrawing.refreshIfOnline(false) { state = state.copy(binding = null) }
        assertEquals(revision, state.binding)
        OpenDrawing.refreshIfOnline(true) { throw IOException("lost connection") }
        assertEquals(revision, state.binding)
        assertFalse(OpenDrawing.shouldRefresh(a.source, a.source, "queued", "file-id"))
        assertTrue(OpenDrawing.shouldRefresh(a.source, a.source, "synced", "file-id"))
    }

    @Test fun refreshRequiresCurrentRequestAndActiveUri() {
        fun action(uri: String, current: Boolean, version: String, error: Boolean = false) =
            OpenDrawing.afterHead(a.source, uri, current, "v1", version, error)
        assertEquals(OpenDrawing.Action.KEEP_LOCAL, action(b.source, true, "v2"))
        assertEquals(OpenDrawing.Action.KEEP_LOCAL, action(a.source, false, "v2"))
        assertEquals(OpenDrawing.Action.KEEP_LOCAL, action(a.source, true, "v1"))
        assertEquals(OpenDrawing.Action.CLEAR_ERROR, action(a.source, true, "v1", true))
        assertEquals(OpenDrawing.Action.DOWNLOAD, action(a.source, true, "v2"))
    }
}
