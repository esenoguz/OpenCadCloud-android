package com.opencadcloud.bench

import android.app.Instrumentation
import androidx.activity.OnBackPressedDispatcherOwner
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.setViewTreeOnBackPressedDispatcherOwner
import android.app.Presentation
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.media.ImageReader
import android.os.Bundle
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.lifecycle.*
import androidx.savedstate.*
import com.opencadcloud.bench.session.DocumentTab
import com.opencadcloud.bench.session.DocumentTabs

internal class PanelOwner : SavedStateRegistryOwner, OnBackPressedDispatcherOwner {
    override val onBackPressedDispatcher = OnBackPressedDispatcher()
    override val lifecycle = LifecycleRegistry(this)
    private val state = SavedStateRegistryController.create(this)
    override val savedStateRegistry get() = state.savedStateRegistry
    init {
        state.performRestore(null)
        lifecycle.currentState = Lifecycle.State.RESUMED
    }
}

internal fun View.panelRoot(): RootForTest? {
    if (this is RootForTest) return this
    if (this is ViewGroup) for (i in 0 until childCount) getChildAt(i).panelRoot()?.let { return it }
    return null
}

private fun SemanticsNode.buttons(): List<SemanticsNode> =
    if (config.contains(SemanticsActions.OnClick)) listOf(this) else children.flatMap { it.buttons() }

/** Use a private presentation surface on the tablet. Never inject global input or launch an activity. */
internal fun Instrumentation.checkTabUi(report: Bundle, layerUi: Boolean, draftUi: Boolean, pathUi: Boolean, rtl: Boolean, toolPanels: Boolean = false) {
    val app = targetContext
    val languageStore = "panel-language-" + java.util.UUID.randomUUID()
    val sink = ImageReader.newInstance(900, 720, PixelFormat.RGBA_8888, 3)
    sink.setOnImageAvailableListener({ it.acquireLatestImage()?.close() }, android.os.Handler(app.mainLooper))
    val display = app.getSystemService(DisplayManager::class.java).createVirtualDisplay(
        "Synthetic panels", 900, 720, 160, sink.surface,
        DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION)
    lateinit var page: Presentation
    lateinit var owner: PanelOwner
    lateinit var view: ComposeView
    var captured: DraftCommand? = null
    var compact by mutableStateOf(true)
    var light by mutableStateOf(false)
    var loaded by mutableStateOf(false)
    val fileBounds = mutableMapOf<Pair<Boolean, Boolean>, List<androidx.compose.ui.geometry.Rect>>()
    var showTabs by mutableStateOf(false)
    var selected = ""
    var shortcut = false
    var showDrawingTools by mutableStateOf(false)
    var drawingMode = ""
    var measuring by mutableStateOf(false)
    var renderedMode = -1
    var showEditor by mutableStateOf(false)
    var deleteRequested = false
    var uploadRequested: Boolean? = null
    var choices by mutableStateOf(emptyList<DraftEntry>())
    var pickedHandle = 0L
    var draftChoice: Boolean? = null
    val layers = listOf(DwgLayer("3", "A", false), DwgLayer("4", "B", false), DwgLayer("5", "C", false))
    val source = DraftBinding("file:///synthetic.dwg", "test", "0:0:1")
    var visibility by mutableStateOf(LayerVisibility())
    var busy by mutableStateOf(true)
    var cancellations = 0
    var loads = 0
    var ready = false
    var rendered by mutableStateOf(false)
    var observedHidden = emptySet<String>()
    var callback: ((Result<PenCatalog>) -> Unit)? = null
    val rowsJson = """[{"handle":1,"layerHandle":"3","marked":1,"color":1,"width":30,"points":[[0,0],[1,1]]},
        {"handle":2,"layerHandle":"4","marked":1,"color":1,"width":30,"points":[[0,2],[1,2]]}]"""
    val a = DocumentTab("one", "one", "Kat.dwg")
    val b = DocumentTab("two", "two", "Kat (1).dwg", 1)
    fun main(block: () -> Unit) {
        var error: Throwable? = null
        runOnMainSync { try { block() } catch (t: Throwable) { error = t } }
        error?.let { throw it }
    }
    fun until(condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 5000
        while (true) {
            var ok = false
            main { ok = condition() }
            if (ok) return
            check(SystemClock.uptimeMillis() < deadline) { "Layer panel stalled after $loads loads" }
            SystemClock.sleep(30)
        }
    }
    fun row(count: Int, rows: Int, label: String, files: Boolean = false) {
        val end = SystemClock.uptimeMillis() + 5000
        do {
            SystemClock.sleep(60)
            var sent = false
            main {
                val buttons = view.panelRoot()?.semanticsOwner?.rootSemanticsNode?.buttons().orEmpty()
                if (buttons.size != count || buttons.map { it.boundsInWindow.top }.distinct().size != rows) return@main
                val button = buttons.firstOrNull { node ->
                    node.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true ||
                        node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true
                } ?: return@main
                val decor = page.window!!.decorView
                check(decor.display.displayId == display.display.displayId &&
                    decor.context.packageName == "com.opencadcloud.acadrust.lab")
                if (count == 6) {
                    check(buttons.all { it.boundsInWindow.width >= 47f && it.boundsInWindow.height >= 47f }) {
                        buttons.map { it.boundsInWindow }.toString()
                    }
                }
                if (files) {
                    val expected = listOf("Aç", "Katmanlar", "Kaydet", "Buluta yükle",
                        "Paylaş", "Link paylaş", "Kısayol").filter { loaded || it != "Katmanlar" }
                    check(buttons.size == expected.size)
                    val bounds = buttons.map { it.boundsInWindow }
                    check(bounds.all { it.width >= 47f && it.height >= 47f } &&
                        bounds.zipWithNext().all { (a, b) -> if (rtl) b.right <= a.left else a.right <= b.left }) { bounds.toString() }
                    val key = compact to loaded
                    if (!light) fileBounds[key] = bounds
                    else check(fileBounds[key] == bounds) { "Theme changed action bounds: $key" }
                    buttons.zip(expected).forEach { (node, command) ->
                        check(node.config.getOrNull(SemanticsProperties.ContentDescription)
                            ?.contains(ui(command)) == true) { "Unexpected position for $command" }
                        check(node.config.contains(SemanticsProperties.Disabled) == (!loaded && command != "Aç")) {
                            "Unexpected enabled state for $command"
                        }
                    }
                }
                val p = button.boundsInWindow.center
                val now = SystemClock.uptimeMillis()
                for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                    val event = MotionEvent.obtain(now, now, action, p.x, p.y, 0)
                    try { check(decor.dispatchTouchEvent(event)) } finally { event.recycle() }
                }
                sent = true
            }
            if (sent) return
        } while (SystemClock.uptimeMillis() < end)
        error("Missing panel action $label in $rows rows")
    }
    try {
        main {
            if (rtl) {
                val isolated = object : android.content.ContextWrapper(app) {
                    override fun getSharedPreferences(name: String, mode: Int) =
                        app.getSharedPreferences(languageStore, mode)
                }
                AppLanguage.initialize(isolated)
                AppLanguage.select(isolated, "ar")
                check(AppLanguage.code == "ar" && ui("Aç") != "Aç")
            }
            page = Presentation(app, display.display)
            owner = PanelOwner()
            view = ComposeView(page.context)
            page.window!!.decorView.apply {
                setViewTreeLifecycleOwner(owner)
                setViewTreeOnBackPressedDispatcherOwner(owner)
                setViewTreeSavedStateRegistryOwner(owner)
            }
            val panel: @Composable () -> Unit = {
                MaterialTheme(colorScheme = appColors(light = light)) {
                    Box(Modifier.fillMaxSize()) {
                    Box(Modifier.width(if (compact) 360.dp else 840.dp).height(640.dp)) {
                        AdaptiveAppLayout {
                            Box(Modifier.fillMaxSize()) {
                                if (toolPanels) {
                                    val bottom = Modifier.align(Alignment.BottomCenter)
                                    if (measuring) ReferenceMeasurePanel(bottom, false, false, true, "10", "0",
                                        { drawingMode = it }, { drawingMode = "" }, {}, false, {}, {}, {}, {}, false, loaded)
                                    else DrawingToolPanel(bottom, loaded) { drawingMode = it }
                                    val mode = (if (measuring) 8 else 0) + (if (compact) 4 else 0) +
                                        (if (light) 2 else 0) + (if (loaded) 1 else 0)
                                    SideEffect { renderedMode = mode }
                                } else if (pathUi) {
                                    val drawing = remember { DrawingView(page.context, { throw it }, {}) }
                                    androidx.compose.ui.viewinterop.AndroidView(
                                        factory = { drawing }, modifier = Modifier.size(0.dp))
                                    DraftOverlay(drawing, null, 1.0, false, {},
                                        { command, _, _ -> captured = command }, {}, {}, {}, {},
                                        emptyList(), emptySet(), {}, DraftTool.POLYLINE)
                                } else if (showEditor) {
                                    Box(Modifier.width(292.dp)) {
                                        DraftActions(7, false, true, true, {}, {},
                                            { deleteRequested = true }, {}) { uploadRequested = it }
                                    }
                                } else if (choices.isNotEmpty()) {
                                    DraftHitList(choices, layers.associate { it.id to it.name }, true) { pickedHandle = it }
                                } else if (showDrawingTools) {
                                    DrawingToolPanel(Modifier, true) { drawingMode = it }
                                } else if (draftUi) {
                                    DraftChoiceActions({ draftChoice = true }, { draftChoice = false }, DraftTool.LINE)
                                } else if (layerUi) {
                                    val hidden = layers.filterNot(visibility::visible).map { it.id }.toSet()
                                    val catalog = rememberPenCatalog(source, hidden, busy, setOf(1L, 2L),
                                        { _, _, done -> loads++; callback = done }, { error("Invalid catalog") })
                                    SideEffect {
                                        rendered = true
                                        observedHidden = hidden
                                        ready = catalog?.getOrNull()?.strokes?.size == 2
                                    }
                                    val ids = catalog?.getOrNull()?.hiddenTargets.orEmpty()
                                    if (ids.isNotEmpty()) {
                                        val actions = HiddenDraftActions(layers.filter { it.id in ids },
                                            visibility, { cancellations++ }, { busy = true; visibility = it })
                                        Row {
                                            actions.Cancel()
                                            actions.Show()
                                        }
                                    }
                                } else if (showTabs) DocumentStrip(DocumentTabs(listOf(a,b), b.key), true,
                                    {}, { selected = it }, {})
                                else DrawingFileActions(Modifier.align(Alignment.BottomCenter), loaded, loaded,
                                    true, { loaded = true }, {}, {}, {}, {}, {}, { shortcut = true; showTabs = true })
                            }
                        }
                    }
                }
                }
            }
            view.setContent {
                if (rtl) LocalizedUi { panel() } else panel()
            }
            page.setContentView(view)
            page.show()
        }
        if (toolPanels) {
            val bounds = mutableMapOf<Int, List<androidx.compose.ui.geometry.Rect>>()
            for (mode in 0..15) {
                val measure = mode >= 8
                val writable = mode and 1 != 0
                val narrow = mode and 4 != 0
                val labels = if (measure) listOf("Ölçümü kapat", "Ayarlar", "Linear", "Aligned", "Ölçümü onayla")
                    else listOf("Kapat", "Çiz", "Markup", "Fotoğraf ekle", "MText Kutusu")
                main {
                    measuring = measure
                    compact = narrow
                    light = mode and 2 != 0
                    loaded = writable
                    drawingMode = "-"
                }
                until { renderedMode == mode }
                waitForIdleSync()
                main {
                    val all = checkNotNull(view.panelRoot()).semanticsOwner.rootSemanticsNode.buttons()
                    val actions = labels.map { name ->
                        all.single { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(ui(name)) == true }
                    }
                    val boxes = actions.map { it.boundsInWindow }
                    check(boxes.all { it.width >= 47 && it.height >= 47 && it.left >= 0 &&
                        it.right <= (if (narrow) 360 else 840) && it.bottom <= 640 }) { "mode=$mode $boxes" }
                    check(boxes.zipWithNext().all { (a,b) -> a.right <= b.left }) { "mode=$mode $boxes" }
                    val key = mode and 12
                    check(bounds.getOrPut(key) { boxes } == boxes) { "Changed tool layout $mode" }
                    actions.forEachIndexed { index, button ->
                        val gated = if (measure) index == 2 || index == 3 else index > 0
                        check(button.config.contains(SemanticsProperties.Disabled) == (gated && !writable)) {
                            "Unexpected state $mode ${labels[index]}"
                        }
                    }
                    val target = if (!writable) 0 else if (measure) 3 else 2
                    check(actions[target].config[SemanticsActions.OnClick].action?.invoke() == true)
                    check(drawingMode == if (!writable) "" else if (measure) "aligned" else "cloudMarkup")
                }
            }
            report.putString("tools", "16 combinations, 360/840 dp, both themes, source gates, geometry, close and mode callbacks")
            return
        }
        if (pathUi) {
            until { view.panelRoot()?.semanticsOwner?.rootSemanticsNode?.buttons()?.size == 6 }
            val decor = page.window!!.decorView
            var down = 0L
            fun event(action: Int, x: Float, pinch: Boolean = false) {
                main {
                    check(decor.display.displayId == display.display.displayId &&
                        decor.context.packageName == "com.opencadcloud.acadrust.lab")
                    val now = SystemClock.uptimeMillis()
                    if (action == MotionEvent.ACTION_DOWN) down = now
                    val count = if (pinch) 2 else 1
                    val props = Array(count) { i -> MotionEvent.PointerProperties().apply {
                        id = i
                        toolType = MotionEvent.TOOL_TYPE_FINGER
                    } }
                    val coords = Array(count) { i -> MotionEvent.PointerCoords().apply {
                        this.x = if (i == 0) x else 300f
                        y = 135f
                        pressure = 1f
                        size = 1f
                    } }
                    val e = MotionEvent.obtain(down, now, action, count, props, coords,
                        0, 0, 1f, 1f, 0, 0, android.view.InputDevice.SOURCE_TOUCHSCREEN, 0)
                    try { check(decor.dispatchTouchEvent(e)) } finally { e.recycle() }
                }
                SystemClock.sleep(65)
            }
            fun tap(x: Float) {
                event(MotionEvent.ACTION_DOWN, x)
                event(MotionEvent.ACTION_UP, x)
            }
            tap(75f)
            tap(92f)
            tap(92f)
            tap(175f)
            row(6, 2, ui("Kaydet"))
            val path = checkNotNull(captured)
            check(path.points.size == 3 && path.valid())
            main { captured = null }
            event(MotionEvent.ACTION_DOWN, 175f)
            event(MotionEvent.ACTION_MOVE, 195f)
            val second = 1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT
            event(MotionEvent.ACTION_POINTER_DOWN or second, 195f, true)
            event(MotionEvent.ACTION_MOVE, 215f, true)
            event(MotionEvent.ACTION_POINTER_UP or second, 215f, true)
            event(MotionEvent.ACTION_UP, 215f)
            row(6, 2, ui("Kaydet"))
            check(captured == path)
            fun savePath(): DraftCommand {
                main { captured = null }
                row(6, 2, ui("Kaydet"))
                return checkNotNull(captured)
            }
            event(MotionEvent.ACTION_DOWN, 92f)
            event(MotionEvent.ACTION_MOVE, 125f)
            event(MotionEvent.ACTION_UP, 125f)
            val moved = savePath()
            check(moved.points.size == 3 && moved.points[1] != path.points[1])
            tap(240f)
            check(savePath().points.size == 4)
            row(6, 2, ui("Geri al"))
            check(savePath() == moved)
            row(6, 2, ui("Geri al"))
            val restoredPath = savePath()
            check(restoredPath == path)
            checkPathSave(app, restoredPath)
            row(6, 2, ui("Geri al"))
            check(savePath().points == path.points.take(2))
            report.putString("path", "Path gestures, undo, DWG reopen, exact vertices and short closing edge passed")
            return
        }
        if (draftUi) {
            val transform = DrawingTransform(200, 200, 1f)
            fun stroke(id: Long, y: Double) = DraftEntry(id, DraftCommand(DraftTool.LINE,
                listOf(MeasurePoint(-.5, y), MeasurePoint(.5, y)), handle = id))
            val strokes = listOf(stroke(1, .01), stroke(2, .0), stroke(3, .10), stroke(4, .0))
            fun hits(y: Float) = draftHits(strokes, transform,
                androidx.compose.ui.geometry.Offset(100f, y), 24f, 2f).map { it.handle }
            check(hits(100f) == listOf(2L, 4L, 1L))
            check(hits(90f) == listOf(3L) && hits(125f).isEmpty())
            report.putString("selection", "Overlapping, nearest and out-of-range LINE picks passed")
            val saved = DraftCommand(DraftTool.MTEXT, listOf(MeasurePoint(1.0, 2.0)), text = "A")
            val restored = checkNotNull(DraftSession.command(DraftSession.command(saved)))
            check(restored == saved && !restored.conflictsWith(null))
            check(restored.conflictsWith(DraftTool.LINE) && restored.conflictsWith(DraftTool.ALIGNED))
            val line = saved.copy(tool = DraftTool.LINE, text = "")
            check(!line.conflictsWith(DraftTool.LINE) && line.copy(handle = 42).conflictsWith(DraftTool.LINE))
            row(2, 2, ui("Devam et"))
            main { check(draftChoice == true) }
            row(2, 2, ui("Değişiklikleri bırak") + " → " + DraftTool.LINE.displayName)
            main { check(draftChoice == false); showDrawingTools = true }
            row(5, 1, ui("Çiz"))
            main { check(drawingMode == "pen") }
            check(editorParent(DraftTool.LINEAR) == "measure" && editorParent(DraftTool.ALIGNED) == "measure")
            check(editorParent(null).isEmpty())
            val lower = strokes[1].copy(layerId = "3")
            val upper = strokes[3].copy(layerId = "4")
            main { choices = listOf(lower, upper) }
            row(2, 2, upper.label + " · B · ACI 7")
            main { check(pickedHandle == upper.handle) }
            checkCoincidentLineSave(app) { hits ->
                main { pickedHandle = 0L; choices = hits }
                val chosen = hits.single { it.command.color == 5 }
                row(2, 2, chosen.objectLabel(layers.associate { it.id to it.name }) + " · ACI 5")
                main { check(pickedHandle == chosen.handle) }
                pickedHandle
            }
            report.putString("overlap", "Coincident LINE chosen by color, edited and deleted on disk. Other handle preserved")
            main { showEditor = true }
            row(6, 1, ui("Kaydet"))
            main { check(uploadRequested == false) }
            row(6, 1, ui("Buluta kaydet"))
            main { check(uploadRequested == true) }
            row(6, 1, ui("Sil"))
            main { check(deleteRequested) }
            report.putString("editor", "292 dp editor dock, six targets, distinct save and delete callbacks")
            report.putString("tools", "Pen tap, LINE accessibility action and editor parents passed")
            report.putString("draft", "Restored text, shortcut conflict, resume and discard passed")
            return
        }
        if (layerUi) {
            until { rendered }
            main { check(loads == 0); busy = false }
            until { loads == 1 }
            main {
                val initial = penCatalog(rowsJson, emptySet(), 0.0, 0.0, 1.0, observedHidden, setOf(1L, 2L))
                checkNotNull(callback).invoke(Result.success(initial))
            }
            row(2, 1, ui("Vazgeç"))
            main { check(cancellations == 1 && visibility.overrides.isEmpty()) }
            row(2, 1, ui("Göster"))
            until { observedHidden == setOf("5") }
            main { check(loads == 1); busy = false }
            until { loads == 2 }
            main {
                val shown = penCatalog(rowsJson, setOf(1L, 2L), 0.0, 0.0, 1.0, observedHidden, setOf(1L, 2L))
                checkNotNull(callback).invoke(Result.success(shown))
            }
            until { ready }
            report.putString("layers", "Cancel kept visibility, show restored two targets after readiness")
            return
        }
        for (small in listOf(true, false)) for (day in listOf(false, true)) {
            main {
                compact = small
                light = day
                loaded = false
                showTabs = false
                shortcut = false
                selected = ""
            }
            row(6, 1, ui("Aç"), files = true)
            until { loaded }
            row(7, 1, ui("Kısayol"), files = true)
            main { check(shortcut) }
            row(4, 2, a.name)
            main { check(selected == a.key) }
        }
        report.putString("panels", (if (rtl) "Arabic RTL, " else "") + "360 and 840 dp, light and dark, empty and loaded order, states, bounds, open, shortcut and tabs")
    } finally {
        main {
            runCatching { view.disposeComposition() }
            runCatching { page.dismiss() }
            runCatching { owner.lifecycle.currentState = Lifecycle.State.DESTROYED }
        }
        display.release()
        sink.close()
        if (rtl) app.deleteSharedPreferences(languageStore)
    }
}
