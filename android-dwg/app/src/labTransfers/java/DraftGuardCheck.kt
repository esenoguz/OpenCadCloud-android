package com.opencadcloud.bench

import android.content.Context
import android.content.ContextWrapper
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

private fun checkFrameRecovery(app: Context, uri: String) {
    val before = DraftBinding(uri, "a".repeat(64), "100:200:2")
    val after = before.copy(frame = "80:220:4")
    val points = listOf(MeasurePoint(3.0, 4.0, 7.0), MeasurePoint(8.0, 9.0, -3.0))
    val definition = MeasurePoint(5.0, 12.0)
    val original = DraftCommand(DraftTool.ALIGNED, points, color = 3, handle = 42,
        textHeight = 2.0, dimensionPoint = definition,
        sourcePoints = (points + definition).map { it.worldPoint(100.0, 200.0, 2.0, null) },
        sourceHeight = 4.0)
    val moved = original.copy(points = points.dropLast(1) + MeasurePoint(10.0, 11.0, -3.0), color = 5)
    val state = DraftSession.editState(moved, DraftEntry(42, original, "21"))
    DraftJournal(app, before, "edit").write(state)
    val journal = DraftJournal(app, after, "edit")
    val restored = checkNotNull(journal.restore())
    val preview = checkNotNull(DraftSession.command(restored.getJSONObject("command")))
    val source = checkNotNull(DraftSession.editSource(restored, preview))
    check(source.layerId == "21" && source.command.payload(80.0, 220.0, 4.0) == original.payload(100.0, 200.0, 2.0))
    check(preview.payload(80.0, 220.0, 4.0) == moved.payload(100.0, 200.0, 2.0))
    check(preview.points.map { it.z } == points.map { it.z })
    val raw = DraftSession.wrap(before, state)
    check(DraftSession.recover(after, null, null) { raw } == null)
    for (wrong in listOf(after.copy(frame = "0:0:0"), after.copy(frame = "NaN:0:2"),
        after.copy(uri = "$uri.other"), after.copy(revision = "b".repeat(64)))) {
        check(DraftSession.recover(wrong, raw, null) { null } == null)
    }
    journal.write(restored)
    val back = checkNotNull(DraftJournal(app, before, "edit").restore())
    check(DraftSession.command(back.getJSONObject("command")) == moved)
    val stroke = PenStroke(1, points, 30, listOf(0.25, 0.5))
    DraftJournal(app, before, "pen").write(PenEdits(listOf(stroke), emptySet()).state())
    val ink = PenEdits.restore(DraftJournal(app, after, "pen").restore()).strokes.single()
    check(ink.width == 30 && ink.widths == listOf(0.125, 0.25))
    check(ink.points == listOf(MeasurePoint(6.5, -3.0, 7.0), MeasurePoint(9.0, -0.5, -3.0)))
}

internal fun checkDraftGuard(context: Context, frameOnly: Boolean = false) {
    val prefix = "draft-guard-" + UUID.randomUUID()
    val stores = mutableSetOf<String>()
    val app = object : ContextWrapper(context) {
        override fun getApplicationContext() = this
        override fun getSharedPreferences(name: String, mode: Int) =
            super.getSharedPreferences("$prefix-$name".also { stores.add(it) }, mode)
    }
    try {
        val source = DraftBinding("file:///$prefix.dwg", "v1", "0:0:1")
        if (frameOnly) return checkFrameRecovery(app, source.uri)
        fun open() = DraftJournal(app, source, "pen")
        fun rejected(state: JSONObject) {
            open().write(state)
            check(runCatching { PenEdits.restore(open().restore()) }.isFailure)
            check(open().restore().toString() == state.toString())
        }
        val line = PenStroke(1, listOf(MeasurePoint(0.0, 0.0), MeasurePoint(8.0, 0.0)), 30)
        val full = List(DraftSession.MAX_MARKUPS) { line }
        check(PenEdits(full).fitsBatch(source, emptyMap()))
        val long = line.copy(points = List(DraftTool.POLYLINE.limit + 1) { MeasurePoint(it.toDouble(), 0.0) })
        check(!PenEdits(full.dropLast(1) + long).fitsBatch(source, emptyMap()))
        check(!PenEdits(full, setOf(23L)).fitsBatch(source, emptyMap()))
        val before = PenHistory.restore(null).change(PenEdits(listOf(line)))
        val split = before.change(before.current.erase(emptyList(), listOf(MeasurePoint(4.0, 0.0)), 1.0))
        check(split.current.strokes.map { it.points.map { p -> p.x } } == listOf(listOf(0.0, 3.0), listOf(5.0, 8.0)))
        open().write(split.state())
        check(!open().write(JSONObject().put("oversize", "x".repeat(DraftSession.MAX_BYTES))))
        val resumed = PenHistory.restore(open().restore())
        check(resumed.current == split.current && resumed.undo().current == before.current)
        val legacy = PenHistory.restore(split.current.state())
        check(!legacy.canUndo && legacy.undo() === legacy)
        val forged = split.state().put("penUndo", PenEdits(erased = setOf(99L)).state())
        check(!PenHistory.restore(forged).canUndo)
        val engine = com.opencadcloud.acadrust.CadEngine
        val payload = checkNotNull(planPenBatch(resumed.undo().current.writes(source, emptyList())))
        val data = engine.penBatch(CadFixtures.blank(), payload)
        val row = JSONArray(engine.catalog(data, 8).decodeToString())
        check(row.length() == 1 && restorePenStroke(row.getJSONObject(0)) == line)
        // One full draft fits, but duplicating its stroke geometry would exceed the journal.
        val longStroke = line.copy(points = List(7000) { MeasurePoint(it / 8192.0, 0.25) })
        val longEdits = PenEdits(listOf(longStroke))
        val large = PenHistory.restore(longEdits.state()).change(longEdits.copy(strokes = listOf(longStroke, line)))
        open().write(large.state())
        val bounded = PenHistory.restore(open().restore())
        check(!bounded.canUndo && bounded.current == large.current)
        val cut = PenEdits(erased = setOf(23L))
        check(PenEdits.restore(cut.state()) == cut)
        rejected(JSONObject().put("erasedPenHandles", JSONArray("[23]")))
        rejected(cut.state().put("strokes", "broken"))
        rejected(cut.state().put("erasedPenHandles", JSONArray("[23.5]")))
        val stroke = PenStroke(1, List(4097) { MeasurePoint(it.toDouble(), 2.0) })
        val edits = PenEdits(listOf(stroke), cut.erased)
        open().write(edits.state())
        check(PenEdits.restore(open().restore()) == edits)
        open().prepareCommit("v2", emptyList())
        val next = source.copy(revision = "v2", frame = "100:0:2")
        val moved = PenEdits.restore(DraftJournal(app, next, "pen").restore())
        check(moved.erased == cut.erased)
        check(moved.strokes.single().points == stroke.points.map { MeasurePoint((it.x-100)/2, 1.0) })
        // A filtered scene has no pen handles until its two source layers
        // are shown. Never reveal the unrelated third layer.
        val rows = JSONArray()
        for (id in 23..25) rows.put(JSONObject()
            .put("handle", id).put("layerHandle", (100 + id).toString()).put("marked", 1)
            .put("color", 1).put("width", 30).put("points", JSONArray("[[0,0],[1,1]]")))
        val layers = (123..125).map { DwgLayer(it.toString(), "Layer $it", false) }
        val pending = PenEdits(listOf(stroke.copy(points = stroke.points.take(2))), setOf(23L, 24L))
        val journal = DraftJournal(app, next, "pen")
        journal.write(pending.state())
        val recovered = PenEdits.restore(DraftJournal(app, next, "pen").restore())
        fun catalog(visible: Set<Long>, hidden: Set<String>) =
            penCatalog(rows.toString(), visible, 0.0, 0.0, 1.0, hidden, recovered.erased)
        val blocked = catalog(emptySet(), layers.map { it.id }.toSet())
        check(blocked.strokes.isEmpty() && blocked.hiddenTargets == setOf("123", "124"))
        check(PenEdits.restore(DraftJournal(app, next, "pen").restore()) == pending)
        val shown = LayerVisibility().change(layers.filter { it.id in blocked.hiddenTargets }, true)
        val hidden = layers.filterNot(shown::visible).map { it.id }.toSet()
        check(hidden == setOf("125"))
        check(runCatching { catalog(setOf(23L), hidden) }.isFailure)
        val ready = catalog(setOf(23L, 24L), hidden)
        check(ready.hiddenTargets.isEmpty())
        val writes = recovered.writes(next, ready.strokes)
        check(writes.map { it.erasePenHandle } == listOf(23L, 24L, 0L))
        val command = DraftSession.command(DraftCommand(DraftTool.LINE, stroke.points.take(2)))
        check(DraftSession.command(command.put("handle", 23.5)) == null)
        check(runCatching { DraftSession.pendingMarkups(JSONObject().put("pending", "broken")) }.isFailure)
    } finally {
        stores.forEach { context.deleteSharedPreferences(it) }
    }
}
