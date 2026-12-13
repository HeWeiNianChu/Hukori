package com.hewei.hukori.validation

import android.app.Activity
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Application
import android.app.Instrumentation
import android.content.Intent
import android.content.Context
import android.content.res.Configuration
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.Bundle
import android.os.SystemClock
import android.view.*
import android.view.inspector.WindowInspector
import android.view.accessibility.AccessibilityEvent
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import com.hewei.hukori.*
import com.hewei.hukori.data.*
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.*
import com.hewei.hukori.ui.design.*
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/** Real product forms and draft transactions in this task's isolated UI package. */
object ControlWaitUiChecks {
    @JvmStatic fun run(runner: Instrumentation, part: String) {
        check(runner.targetContext.packageName == ControlWaitDeviceChecks.PACKAGE)
        Fixture(runner, part).run()
    }
    private data class Located(val root: View, val node: SemanticsNode)
    private class Fixture(val runner: Instrumentation, val part: String) {
        val app = runner.targetContext.applicationContext as HukoriApplication
        val repo = app.repository
        val vm = HukoriViewModel(app)
        val dir = File(app.getExternalFilesDir(null), "control-wait-ui-$part-${System.currentTimeMillis()}").apply { mkdirs() }
        val results = JSONArray()
        val rule = RuleDefinition(id = "control-ui-${UUID.randomUUID()}", name = "控制能力验收", hook = null,
            automatic = true, enabled = false, actions = emptyList())
        lateinit var parent: CommandEditSession
        var activity: MainActivity? = null
        var edit by mutableStateOf<NodeEditSession?>(null)
        val collections = mutableStateListOf<Route.NodeCollection>()
        var appearance by mutableStateOf(AppearancePreferences())
        var rendering = false
        var lastCase = "startup"
        var font = 1f
        var automationFlags: Int? = null
        val lifecycle = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(value: Activity) { if (value is MainActivity && value !== activity) { activity = value; if (rendering) render() } }
            override fun onActivityCreated(value: Activity, state: Bundle?) {}
            override fun onActivityStarted(value: Activity) {}
            override fun onActivityPaused(value: Activity) {}
            override fun onActivityStopped(value: Activity) {}
            override fun onActivitySaveInstanceState(value: Activity, state: Bundle) {}
            override fun onActivityDestroyed(value: Activity) {}
        }
        fun ui(block: () -> Unit) {
            var failure: Throwable? = null
            runner.runOnMainSync { try { block() } catch (t: Throwable) { failure = t } }
            failure?.let { throw it }
        }
        fun frames(count: Int = 24, sample: (() -> Unit)? = null) {
            val done = CountDownLatch(1); var failure: Throwable? = null
            lateinit var callback: Choreographer.FrameCallback
            ui {
                var remaining = count
                callback = object : Choreographer.FrameCallback {
                    override fun doFrame(time: Long) {
                        try { sample?.invoke() } catch (t: Throwable) { failure = t; done.countDown(); return }
                        if (--remaining == 0) done.countDown() else Choreographer.getInstance().postFrameCallback(this)
                    }
                }
                Choreographer.getInstance().postFrameCallback(callback)
            }
            try { check(done.await(15, TimeUnit.SECONDS)) { "Frame deadline / $lastCase" } }
            finally { ui { Choreographer.getInstance().removeFrameCallback(callback) } }
            failure?.let { throw it }; runner.waitForIdleSync()
        }
        /** Read geometry after this window's traversal, never between measure and placement. */
        fun renderedFrame(find: () -> Located, inspect: () -> Unit) {
            val done = CountDownLatch(1)
            var failure: Throwable? = null
            lateinit var observer: ViewTreeObserver
            val listener = ViewTreeObserver.OnDrawListener {
                if (done.count > 0) {
                    try { inspect() } catch (t: Throwable) { failure = t }
                    finally { done.countDown() }
                }
            }
            ui {
                val root = find().root
                observer = root.viewTreeObserver
                observer.addOnDrawListener(listener)
                root.invalidate()
            }
            try { check(done.await(15, TimeUnit.SECONDS)) { "Rendered-frame deadline / $lastCase" } }
            finally { ui { if (observer.isAlive) observer.removeOnDrawListener(listener) } }
            failure?.let { throw it }
        }
        fun await(label: String, predicate: () -> Boolean) {
            repeat(30) { var ready = false; ui { ready = predicate() }; if (ready) return; frames(6) }
            error("$label / $lastCase")
        }
        fun nodes(): List<Located> {
            fun owner(view: View): SemanticsOwner? {
                if (view.javaClass.name == "androidx.compose.ui.platform.AndroidComposeView")
                    return view.javaClass.getMethod("getSemanticsOwner").invoke(view) as SemanticsOwner
                if (view is ViewGroup) repeat(view.childCount) { owner(view.getChildAt(it))?.let { return it } }
                return null
            }
            return WindowInspector.getGlobalWindowViews().filter { it.isShown }.flatMap { root ->
                owner(root)?.getAllSemanticsNodes(false).orEmpty().filter { n ->
                    generateSequence(n.parent) { it.parent }.none { it.config.isClearingSemantics }
                }.map { Located(root, it) }
            }
        }
        fun tag(value: String) = nodes().last { it.node.config.getOrElse(SemanticsProperties.TestTag) { "" } == value }
        fun text(value: String) = nodes().last { it.node.config.getOrElse(SemanticsProperties.Text) { emptyList() }.any { it.text == value } }
        fun clickable(value: Located): Located {
            generateSequence(value.node) { it.parent }.firstOrNull { it.config.contains(SemanticsActions.OnClick) }
                ?.let { return value.copy(node = it) }
            // Miuix Card places its tag on the outer surface and its click action on
            // an inner Column. Accept only the unique descendant covering that surface;
            // a nested management/delete icon must never become a substitute target.
            val bounds = value.node.boundsInWindow
            val candidates = nodes().filter { child ->
                child.root === value.root && child.node.config.contains(SemanticsActions.OnClick) &&
                    generateSequence(child.node.parent) { it.parent }.any { it.id == value.node.id } &&
                    child.node.boundsInWindow.let { rect ->
                        abs(rect.left - bounds.left) <= 1 && abs(rect.top - bounds.top) <= 1 &&
                            abs(rect.right - bounds.right) <= 1 && abs(rect.bottom - bounds.bottom) <= 1
                    }
            }
            check(candidates.size == 1) {
                "No unique full-surface click target / ${value.node.config} / matches=${candidates.size}"
            }
            return candidates.single()
        }
        fun icon(value: String) = clickable(nodes().last { it.node.config.getOrElse(SemanticsProperties.ContentDescription) { emptyList() }.contains(value) })
        fun reveal(find: () -> Located) {
            repeat(3) {
                ui {
                    val n = find().node
                    val scroll = generateSequence(n.parent) { it.parent }.firstOrNull { it.config.contains(SemanticsActions.ScrollBy) }
                    if (scroll != null) {
                        val bottom = n.positionInWindow.y + n.size.height
                        val delta = if (bottom > scroll.boundsInWindow.bottom) bottom - scroll.boundsInWindow.bottom
                            else if (n.positionInWindow.y < scroll.boundsInWindow.top) n.positionInWindow.y - scroll.boundsInWindow.top else 0f
                        if (abs(delta) > 1) check(scroll.config[SemanticsActions.ScrollBy].action!!.invoke(0f, delta))
                    }
                }; frames(8)
            }
        }
        /** Wait for window events without touching or dismissing another application's surface. */
        fun awaitUnobscured(windowId: Int, x: Float, y: Float) {
            val automation = runner.uiAutomation
            val signal = java.lang.Object()
            var revision = 0L
            val deadline = SystemClock.uptimeMillis() + 15_000
            automation.setOnAccessibilityEventListener { event ->
                if (event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED ||
                    event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                    synchronized(signal) { revision++; signal.notifyAll() }
                }
            }
            try {
                while (true) {
                    val observed = synchronized(signal) { revision }
                    val windows = automation.windows
                    val top = try {
                        windows.firstOrNull { window ->
                            val bounds = android.graphics.Rect()
                            window.getBoundsInScreen(bounds)
                            bounds.contains(x.toInt(), y.toInt())
                        }?.id
                    } finally { windows.forEach { it.recycle() } }
                    if (top == windowId) return
                    File(dir, "touch-obscured.json").writeText(JSONObject().put("targetWindow", windowId)
                        .put("topWindow", top).put("x", x).put("y", y).put("case", lastCase).toString(2))
                    synchronized(signal) {
                        val remaining = deadline - SystemClock.uptimeMillis()
                        check(remaining > 0) { "Touch target remains obscured / $lastCase" }
                        if (revision == observed) signal.wait(remaining)
                    }
                }
            } finally { automation.setOnAccessibilityEventListener(null) }
        }
        fun touch(find: () -> Located, cancel: Boolean = false, capture: String? = null) {
            reveal(find)
            var previous: Rect? = null; var stable = 0
            await("Focused and stable touch target") {
                val item = find(); val bounds = screenBounds(item)
                stable = if (item.root.hasWindowFocus() && bounds == previous && bounds.height > 8) stable + 1 else 0
                previous = bounds
                stable >= 2
            }
            var x = 0f; var y = 0f; var pressedBounds = Rect.Zero; var windowId = -1
            ui {
                val item = find(); val bounds = item.node.boundsInWindow
                check(item.root.hasWindowFocus()) { "Touch target lost window focus" }
                pressedBounds = screenBounds(item)
                val rootInfo = checkNotNull(item.root.createAccessibilityNodeInfo())
                try { windowId = rootInfo.windowId } finally { rootInfo.recycle() }
                check(bounds.height > 8)
                val screen = IntArray(2).also { item.root.getLocationOnScreen(it) }
                val window = IntArray(2).also { item.root.getLocationInWindow(it) }
                x = bounds.center.x + screen[0] - window[0]; y = bounds.center.y + screen[1] - window[1]
                File(dir, "touch-last.json").writeText(JSONObject().put("x", x).put("y", y)
                    .put("boundsInWindow", bounds.toString()).put("boundsOnScreen", pressedBounds.toString())
                    .put("rootOnScreen", JSONArray(screen.toList())).put("rootInWindow", JSONArray(window.toList()))
                    .put("rootSize", "${item.root.width}x${item.root.height}").put("displayId", item.root.display?.displayId)
                    .put("windowFocused", item.root.hasWindowFocus()).toString(2))
            }
            awaitUnobscured(windowId, x, y)
            capture?.let { screenshot("$it-before") }
            val down = SystemClock.uptimeMillis()
            fun send(action: Int) {
                val at = SystemClock.uptimeMillis()
                val event = MotionEvent.obtain(down, at, action, x, y, 0)
                event.source = InputDevice.SOURCE_TOUCHSCREEN
                try {
                    runner.sendPointerSync(event)
                    File(dir, "touch-events.jsonl").appendText(JSONObject().put("case", lastCase)
                        .put("action", action).put("downTime", down).put("eventTime", at)
                        .put("x", x).put("y", y).put("capture", capture).toString() + "\n")
                } finally { event.recycle() }
            }
            // A normal click stays a short tap; held presses are reserved for feedback captures.
            send(MotionEvent.ACTION_DOWN); frames(if (capture == null) 2 else 24); capture?.let { screenshot("$it-down") }
            send(if (cancel) MotionEvent.ACTION_CANCEL else MotionEvent.ACTION_UP); frames()
            capture?.let {
                screenshot("$it-after")
                if (cancel) verifyRoundedFeedback(it, pressedBounds)
            }
        }
        fun clickTag(value: String) = touch({ clickable(tag(value)) })
        fun clickText(value: String) = touch({ clickable(text(value)) })
        fun input(label: String): Located {
            val container = tag("reference_input_$label")
            return nodes().last { item -> item.root === container.root && item.node.config.contains(SemanticsActions.SetText) &&
                generateSequence(item.node) { it.parent }.any { it.id == container.node.id } }
        }
        fun set(label: String, value: String) {
            ui { check(input(label).node.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(value))) }; frames()
        }
        fun screenBounds(value: Located): Rect {
            val screen = IntArray(2).also { value.root.getLocationOnScreen(it) }
            val window = IntArray(2).also { value.root.getLocationInWindow(it) }
            return value.node.boundsInWindow.translate((screen[0] - window[0]).toFloat(), (screen[1] - window[1]).toFloat())
        }
        fun imeInset(): Int = WindowInspector.getGlobalWindowViews().filter { it.isShown }.maxOfOrNull {
            ViewCompat.getRootWindowInsets(it)?.getInsets(WindowInsetsCompat.Type.ime())?.bottom ?: 0
        } ?: 0
        fun hideKeyboard() {
            ui {
                val imm = app.getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
                WindowInspector.getGlobalWindowViews().filter { it.isShown }.forEach { imm.hideSoftInputFromWindow(it.windowToken, 0) }
            }
            await("Keyboard hidden") { imeInset() == 0 }; frames()
        }
        fun rotate(orientation: Int) {
            hideKeyboard()
            val session = requireNotNull(edit); val value = session.value
            ui { activity!!.requestedOrientation = if (orientation == Configuration.ORIENTATION_LANDSCAPE)
                ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE else ActivityInfo.SCREEN_ORIENTATION_PORTRAIT }
            await("Actual orientation $orientation") {
                val view = activity!!.window.decorView
                activity!!.resources.configuration.orientation == orientation &&
                    (if (orientation == Configuration.ORIENTATION_LANDSCAPE) view.width > view.height else view.height > view.width) &&
                    nodes().any { it.node.config.getOrElse(SemanticsProperties.TestTag) { "" } == "node_config_save" }
            }
            frames(); check(edit === session && !session.closed && session.value == value)
        }
        fun imeCheck(label: String, captureName: String = "wallpaper-landscape") {
            val originalEdit = requireNotNull(edit)
            val originalValue = originalEdit.value
            // Capture dispatch in this owned activity, without replacing any product input action.
            // A focused window alone does not prove that the editable field received the tap.
            val dispatched = JSONArray()
            val window = requireNotNull(activity).window
            lateinit var original: android.view.Window.Callback
            lateinit var tracing: android.view.Window.Callback
            ui {
                original = window.callback
                tracing = object : android.view.Window.Callback by original {
                    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
                        val handled = original.dispatchTouchEvent(event)
                        dispatched.put(JSONObject().put("action", event.actionMasked)
                            .put("eventTime", event.eventTime).put("x", event.x).put("y", event.y)
                            .put("rawX", event.rawX).put("rawY", event.rawY).put("handled", handled))
                        return handled
                    }
                }
                window.callback = tracing
            }
            try {
                touch({ input(label) })
                await("Editable field focus / $label") {
                    input(label).node.config.getOrNull(SemanticsProperties.Focused) == true
                }
                await("Docked IME / $label") { imeInset() > 100 * activity!!.resources.displayMetrics.density }
            } finally {
                ui {
                    if (window.callback === tracing) window.callback = original
                    val field = input(label)
                    val imm = app.getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
                    File(dir, if (captureName == "wallpaper-landscape") "input-touch-admission.json" else "$captureName-input-touch-admission.json").writeText(JSONObject().put("field", label)
                        .put("events", dispatched).put("focused", field.node.config.getOrNull(SemanticsProperties.Focused))
                        .put("imeInset", imeInset()).put("inputActive", imm.isActive).put("acceptingText", imm.isAcceptingText)
                        .put("fieldBounds", screenBounds(field).toString()).put("windowFocused", field.root.hasWindowFocus())
                        .put("viewFocus", field.root.findFocus()?.javaClass?.name).toString(2))
                }
            }
            frames()
            var evidence = JSONObject()
            val screen = requireNotNull(runner.uiAutomation.takeScreenshot())
            try { ui {
                val density = activity!!.resources.displayMetrics.density
                val field = tag("reference_input_$label")
                val fieldBounds = screenBounds(field)
                val saveBounds = screenBounds(tag("node_config_save"))
                val bottom = screen.height - imeInset()
                check(field.node.size.height / density >= 48f && fieldBounds.height >= field.node.size.height - 1) { "IME clips readable input $fieldBounds" }
                check(fieldBounds.top >= 0 && fieldBounds.bottom <= bottom + 1) { "Input under IME $fieldBounds / $bottom" }
                check(saveBounds.height / density >= 47f && saveBounds.top >= 0 && saveBounds.bottom <= bottom + 1) { "Save under IME $saveBounds / $bottom" }
                val editable = input(label).node
                val layouts = mutableListOf<TextLayoutResult>()
                nodes().filter { it.root === field.root }.forEach {
                    it.node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(layouts)
                }
                check(layouts.isNotEmpty() && layouts.all { abs(it.layoutInput.density.fontScale - font) < .01f })
                val length = editable.config.getOrNull(SemanticsProperties.EditableText)?.text?.length ?: 0
                check(length > 0 && editable.config[SemanticsActions.SetSelection].action!!.invoke(0, minOf(3, length), false))
                check(edit === originalEdit && originalEdit.value == originalValue && !originalEdit.closed)
                evidence = JSONObject().put("field", label).put("imeInset", imeInset()).put("availableBottom", bottom)
                    .put("inputBounds", fieldBounds.toString()).put("saveBounds", saveBounds.toString())
                    .put("fontScale", font).put("theme", appearance.themeMode).put("appearance", appearance.uiAppearance.name)
                    .put("actualTextFontScales", JSONArray(layouts.map { it.layoutInput.density.fontScale }.distinct()))
                    .put("sideControls", nodes().any { it.node.config.getOrElse(SemanticsProperties.TestTag) { "" } == "page_ime_actions" })
            } } finally { screen.recycle() }
            screenshot("$captureName-ime-selection")
            hideKeyboard()
            await("Normal page controls after IME") {
                nodes().none { it.node.config.getOrElse(SemanticsProperties.TestTag) { "" } == "page_ime_actions" } &&
                    tag("node_config_save").node.boundsInWindow.height > 0
            }
            ui {
                val editable = input(label).node
                check(edit === originalEdit && originalEdit.value == originalValue && !originalEdit.closed)
                check(editable.config.getOrNull(SemanticsProperties.Focused) == true)
                check(editable.config.getOrNull(SemanticsProperties.TextSelectionRange) == androidx.compose.ui.text.TextRange(0, 3))
                evidence.put("draftFocusAndSelectionPreserved", true).put("normalControlsRestored", true)
            }
            screenshot("$captureName-ime-hidden")
            record("$captureName-docked-ime-readable-input-and-save", evidence)
        }
        fun screenshot(name: String) {
            val bitmap = requireNotNull(runner.uiAutomation.takeScreenshot())
            try { File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) } }
            finally { bitmap.recycle() }
            ui { File(dir, "$name.txt").writeText(nodes().joinToString("\n") { "${it.node.boundsInWindow} ${it.node.config}" }) }
        }
        fun verifyRoundedFeedback(name: String, bounds: Rect) {
            val before = requireNotNull(BitmapFactory.decodeFile(File(dir, "$name-before.png").path))
            val down = requireNotNull(BitmapFactory.decodeFile(File(dir, "$name-down.png").path))
            val after = requireNotNull(BitmapFactory.decodeFile(File(dir, "$name-after.png").path))
            try {
                val density = activity!!.resources.displayMetrics.density
                fun difference(first: Int, second: Int) = maxOf(abs(Color.red(first) - Color.red(second)),
                    abs(Color.green(first) - Color.green(second)), abs(Color.blue(first) - Color.blue(second)))
                fun delta(image: Bitmap, x: Float, y: Float): Int = difference(before.getPixel(x.toInt(), y.toInt()), image.getPixel(x.toInt(), y.toInt()))
                val inner = delta(down, bounds.left + 14 * density, bounds.top + 10 * density)
                val corners = listOf(bounds.left + density, bounds.right - density).flatMap { x ->
                    listOf(bounds.top + density, bounds.bottom - density).map { y -> delta(down, x, y) }
                }
                val restored = delta(after, bounds.left + 14 * density, bounds.top + 10 * density)
                check(inner >= 3 && corners.all { it <= 2 } && restored <= 2) {
                    "Rounded press feedback $name / inner=$inner corners=$corners restored=$restored"
                }
                record("$name-feedback", JSONObject().put("inner", inner).put("cornerDeltas", JSONArray(corners)).put("restored", restored))
            } finally { before.recycle(); down.recycle(); after.recycle() }
        }
        fun record(name: String, data: JSONObject = JSONObject()) {
            results.put(data.put("case", name)); File(dir, "progress.json").writeText(results.toString(2))
            runner.sendStatus(0, Bundle().apply { putString("stream", "CONTROL_UI PASS $name\n") })
        }
        fun render() {
            activity!!.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            activity!!.setShowWhenLocked(true); activity!!.setTurnScreenOn(true)
            activity!!.setContent {
                HukoriAppTheme(parseThemeModeOrDefault(appearance.themeMode), appearance = appearance) {
                    Box(Modifier.fillMaxSize()) {
                    val current = edit
                    val route = collections.lastOrNull()
                    if (route != null) key(route.editKey, route.itemId) {
                        NodeCollectionPage(vm, route, back = { check(collections.last() == route); collections.removeAt(collections.lastIndex) }, open = ::openCollection)
                    } else if (current != null && nodePresentation(current.value, null) == NodePresentation.PAGE) key(current.key) {
                        NodeConfigurationPage(vm, current, back = { edit = null }, saved = { edit = null }, open = ::openCollection)
                    } else HukoriPopupScaffold { Box(Modifier.fillMaxSize()) }
                    NodeConfigurationSheet(vm, current?.takeIf { route == null && nodePresentation(it.value, null) == NodePresentation.SHEET }) { edit = null }
                    }
                }
            }
        }
        fun openCollection(route: Route) {
            check(route is Route.NodeCollection) { "Unsupported fixture route $route" }
            val child = requireNotNull(repo.edits.nodeEdit(route.editKey))
            check(child.request.parentKey == (collections.lastOrNull()?.editKey ?: edit?.key)) { "Collection owner mismatch" }
            collections.add(route)
        }
        fun collectionSession() = requireNotNull(repo.edits.nodeEdit(collections.last().editKey))
        fun leaveCollection(discard: Boolean) {
            val depth = collections.size
            touch({ icon("返回") })
            if (discard) clickTag("node_discard_confirm")
            await("Collection closed") { collections.size == depth - 1 }; frames()
        }
        fun configure(theme: String, scale: Float, style: UiAppearance) {
            check(edit == null)
            if (abs(activity!!.resources.configuration.fontScale - scale) > .01f) {
                val previous = activity
                ui { activity!!.intent.putExtra("ownedControlWaitFont", scale); activity!!.recreate() }
                await("Font override") { activity !== previous && abs(activity!!.resources.configuration.fontScale - scale) < .01f }
            }
            font = scale; ui { appearance = AppearancePreferences(themeMode = theme, uiAppearance = style) }; frames()
        }
        fun open(provider: String): NodeEditSession {
            lastCase = provider
            val kind = if (provider == ControlCapabilities.RULE_ENABLED) CapabilityKind.CONDITION else CapabilityKind.ACTION
            val node = when (provider) {
                ControlCapabilities.WAIT -> ControlCapabilities.withWait(ScriptNode(provider = provider), WaitUntilSpec(
                    condition = FlowCondition(children = listOf(FlowCondition(node = ScriptNode(provider = StateConditions.SCREEN_ON))))))
                ControlCapabilities.RULE_ENABLED -> ScriptNode(provider = provider, configuration = mapOf("ruleId" to JsonPrimitive(rule.id), "state" to JsonPrimitive("OFF")))
                WallpaperAction.PROVIDER -> WallpaperAction.withSpec(ScriptNode(provider = provider), WallpaperSpec("/owned/image.png"))
                else -> ScriptNode(provider = provider)
            }
            val session = repo.edits.beginNode(rule.id, NodeFragment(kind, node = node), InsertionTarget(kind))
            ui { edit = session }; frames(36)
            await("Visible form") { nodes().any { it.node.config.getOrElse(SemanticsProperties.TestTag) { "" } == "node_config_save" } }
            return session
        }
        fun cancel(changed: Boolean = false) {
            var sheet = false
            ui { sheet = nodes().any { it.node.config.getOrElse(SemanticsProperties.TestTag) { "" } == "node_config_cancel" } }
            if (sheet) clickTag("node_config_cancel") else {
                touch({ icon("返回") }); if (changed) clickText("放弃修改")
            }
            await("Draft cancelled") { edit == null }; frames()
        }
        fun inspect(name: String) {
            val geometry = JSONArray()
            renderedFrame({ tag("node_config_save") }) {
                val save = tag("node_config_save")
                check(save.node.boundsInWindow.height >= save.node.size.height - 1) { "Save clipped" }
                val layouts = mutableListOf<TextLayoutResult>()
                nodes().filter { it.root === save.root }.forEach { it.node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(layouts) }
                check(layouts.isNotEmpty() && layouts.all { abs(it.layoutInput.density.fontScale - font) < .01f })
                val density = activity!!.resources.displayMetrics.density
                val provider = requireNotNull(edit).value.node!!.provider
                val rowLabels = when (provider) {
                    ControlCapabilities.WAIT -> listOf("等待条件组合", "组合取反")
                    ControlCapabilities.RULE_ENABLED -> listOf("自动指令", "开关状态")
                    else -> emptyList()
                }
                rowLabels.map { clickable(text(it)).node }.zipWithNext().forEach { (first, next) ->
                    // Both bounds are in window coordinates. Mixing transformed positions
                    // with local sizes can report a false gap while a dialog is transformed.
                    val firstBounds = first.boundsInWindow
                    val nextBounds = next.boundsInWindow
                    val gap = (nextBounds.top - firstBounds.bottom) / density
                    val rawGap = (next.positionInWindow.y - first.positionInWindow.y - first.size.height) / density
                    val measured = JSONObject().put("rowGapDp", gap).put("mixedCoordinateGapDp", rawGap)
                        .put("firstBounds", firstBounds.toString()).put("nextBounds", nextBounds.toString())
                        .put("firstLocalHeightPx", first.size.height).put("nextLocalHeightPx", next.size.height)
                        .put("samplePhase", "onDraw").put("nanos", System.nanoTime())
                    geometry.put(measured)
                    File(dir, "$name-row-geometry.json").writeText(geometry.toString(2))
                    check(firstBounds.height > 0 && nextBounds.height > 0 && abs(gap) <= 1f) {
                        "Adjacent preferences gap $provider / $measured"
                    }
                }
                if (nodePresentation(edit!!.value, null) == NodePresentation.PAGE) {
                    val first = nodes().first { it.root === save.root && it.node.config.contains(FormGeometryKey) }.node
                    check(abs(first.positionInWindow.x / density - 12f) <= 1f) { "Page horizontal inset ${first.positionInWindow.x / density}" }
                }
                if (provider == ControlCapabilities.WAIT) {
                    val field = tag("reference_input_超时（毫秒，留空不限时）").node
                    val collection = tag("collection_link_wakeEvents").node
                    val gap = (collection.positionInWindow.y - field.positionInWindow.y - field.size.height) / density
                    check(abs(gap - 12f) <= 1f) { "Wait separate collection spacing $gap" }
                    val preferences = nodes().first { it.root === save.root && it.node.config.getOrElse(FormGeometryKey) { "" } == "preferences" }.node
                    val conditions = tag("collection_link_condition/children").node
                    val groupGap = (conditions.positionInWindow.y - preferences.positionInWindow.y - preferences.size.height) / density
                    check(abs(groupGap - 12f) <= 1f) { "Wait group spacing $groupGap" }
                    geometry.put(JSONObject().put("separateCollectionGapDp", gap).put("groupGapDp", groupGap))
                }
                if (provider == ControlCapabilities.RULE_ENABLED) {
                    val preferences = nodes().first { it.root === save.root && it.node.config.getOrElse(FormGeometryKey) { "" } == "preferences" }.node
                    val field = tag("reference_input_自动指令 ID / 引用").node
                    val gap = (field.positionInWindow.y - preferences.positionInWindow.y - preferences.size.height) / density
                    check(abs(gap - 6f) <= 1f) { "Rule state field spacing $gap" }
                    geometry.put(JSONObject().put("fieldGapDp", gap))
                }
                nodes().filter { it.root === save.root && (it.node.config.contains(PreferenceContourKey) || it.node.config.contains(FormGeometryKey)) }.forEach {
                    geometry.put(JSONObject().put("bounds", it.node.boundsInWindow.toString())
                        .put("kind", it.node.config.getOrElse(FormGeometryKey) { it.node.config.getOrElse(PreferenceContourKey) { "" } }))
                }
            }
            screenshot(name); record(name, JSONObject().put("font", font).put("theme", appearance.themeMode).put("appearance", appearance.uiAppearance.name).put("geometry", geometry))
        }
        fun matrix() {
            for (style in UiAppearance.entries) for (scale in listOf(1f, 1.4f)) for (theme in listOf("LIGHT", "DARK", "MONET_LIGHT", "MONET_DARK")) {
                configure(theme, scale, style)
                for (provider in listOf(ControlCapabilities.STOP, ControlCapabilities.WAIT, ControlCapabilities.RULE_ENABLED, WallpaperAction.PROVIDER)) {
                    val before = parent.working.value; val session = open(provider)
                    val name = "$provider-$theme-$scale-$style"
                    inspect(name)
                    if (provider == ControlCapabilities.STOP && scale == 1f) {
                        touch({ clickable(text("停止范围")) }, cancel = true, capture = "$name-press")
                        check(!session.modified)
                    }
                    cancel()
                    check(session.closed && parent.working.value == before)
                }
            }
        }
        fun interactions() {
            configure("LIGHT", 1f, UiAppearance.GLASS)
            val baseline = parent.working.value
            val stop = open(ControlCapabilities.STOP)
            touch({ clickable(text("停止范围")) }, cancel = true, capture = "stop-row-cancel")
            check(stop.value.node!!.configuration.isEmpty())
            clickText("停止范围"); clickText("整条执行链")
            check(stop.value.node!!.configuration["scope"] == JsonPrimitive("ROOT"))
            val expectedStop = stop.value.node!!
            clickTag("node_config_save"); await("Stop confirmed") { edit == null }
            val inserted = parent.working.value.actions.single()
            check(stop.closed && inserted.id != expectedStop.id && inserted.copy(id = expectedStop.id) == expectedStop) {
                "Confirmed node must have fresh identity and the exact edited content"
            }
            check(repo.getRule(rule.id).actions.isEmpty())
            val confirmedParent = parent.working.value
            runBlocking { runCatching { stop.confirm() } }; check(parent.working.value == confirmedParent)
            ui { parent.update(baseline) }
            record("stop-touch-cancel-enum-single-confirm-parent-boundary",
                JSONObject().put("draftNodeId", expectedStop.id).put("insertedNodeId", inserted.id))
            val wallpaper = open(WallpaperAction.PROVIDER)
            set("图片地址 / 引用", "/owned/changed.png"); clickText("设置范围"); clickText("锁屏")
            check(ControlCapabilities.text(wallpaper.value.node!!, "target") == "LOCK")
            rotate(Configuration.ORIENTATION_LANDSCAPE)
            imeCheck("图片地址 / 引用")
            rotate(Configuration.ORIENTATION_PORTRAIT)
            check(ControlCapabilities.text(wallpaper.value.node!!, "image") == "/owned/changed.png")
            var lateInput: ((AnnotatedString) -> Boolean)? = null
            ui { lateInput = input("图片地址 / 引用").node.config[SemanticsActions.SetText].action }
            cancel(changed = true)
            ui { lateInput!!.invoke(AnnotatedString("/owned/late.png")) }
            check(wallpaper.closed && parent.working.value == baseline)
            record("wallpaper-actual-rotation-selection-late-input-discard")
            val state = open(ControlCapabilities.RULE_ENABLED)
            clickText("开关状态"); clickText("已启用")
            cancel(changed = true); check(state.closed && parent.working.value == baseline); record("saved-rule-state-draft-cancel")
            val wait = open(ControlCapabilities.WAIT)
            waitDisclosureMotion(wait)
            cancel(); check(parent.working.value == baseline); record("wait-dynamic-exit-reversal-cancel")
            collectionDrafts()
            // This layout changed in both appearances and at the actual activity font scale.
            // Exercise all sixteen docked-IME variants independently of the ordinary matrix.
            for (style in UiAppearance.entries) for (scale in listOf(1f, 1.4f)) for (theme in listOf("LIGHT", "DARK", "MONET_LIGHT", "MONET_DARK")) {
                configure(theme, scale, style)
                val session = open(WallpaperAction.PROVIDER)
                rotate(Configuration.ORIENTATION_LANDSCAPE)
                imeCheck("图片地址 / 引用", "wallpaper-ime-$theme-$scale-$style")
                rotate(Configuration.ORIENTATION_PORTRAIT)
                cancel()
                check(session.closed && parent.working.value == baseline)
            }
        }
        fun waitDisclosureMotion(wait: NodeEditSession) {
            data class Frame(val time: Long, val height: Int)
            val samples = ArrayList<Frame>()
            var sampleFailure: Throwable? = null
            fun toggleOnMain() { check(clickable(text("提前退出")).node.config[SemanticsActions.OnClick].action!!.invoke()) }
            fun toggle() = ui(::toggleOnMain)
            fun height() = tag("wait_quit_fields").node.size.height
            fun capture(name: String, change: () -> Unit): List<Frame> {
                lateinit var observer: ViewTreeObserver
                val listener = ViewTreeObserver.OnDrawListener {
                    try { samples += Frame(System.nanoTime(), height()) }
                    catch (t: Throwable) { sampleFailure = t }
                }
                ui {
                    samples.clear(); sampleFailure = null
                    samples += Frame(System.nanoTime(), height())
                    observer = activity!!.window.decorView.viewTreeObserver
                    observer.addOnDrawListener(listener)
                }
                try { change(); frames(100) }
                finally {
                    ui { if (observer.isAlive) observer.removeOnDrawListener(listener) }
                    // Retain partial frame evidence even when a scheduled reversal fails.
                    File(dir, "$name-frames.json").writeText(JSONArray(samples.toList().map {
                        JSONObject().put("nanos", it.time).put("heightPx", it.height)
                    }).toString(2))
                }
                sampleFailure?.let { throw it }
                return samples.toList()
            }
            fun majorHeight(name: String, values: List<Frame>, expanding: Boolean) {
                val full = values.maxOf { it.height }.toFloat()
                check(full > 100 * activity!!.resources.displayMetrics.density) { "Missing substantial form section" }
                val first = values.indexOfFirst { if(expanding) it.height >= full * .1f else it.height <= full * .9f }
                val last = values.indexOfFirst { if(expanding) it.height >= full * .9f else it.height <= full * .1f }
                check(first >= 0 && last > first) { "Missing major height interval $name" }
                val millis = (values[last].time - values[first].time) / 1_000_000.0
                val changing = values.subList(first, last + 1).map { it.height }.distinct().size
                check(millis >= 140 && changing >= 7) { "Imperceptible main height change $name / $millis ms / $changing frames" }
                check(if(expanding) values.last().height >= full - 1 else values.last().height == 0)
                record(name, JSONObject().put("majorHeightMs", millis).put("changingFrames", changing).put("fullHeightPx", full))
            }
            reveal { clickable(text("提前退出")) }
            val opening = capture("wait-exit-opening", ::toggle)
            majorHeight("wait-exit-opening", opening, true)
            screenshot("wait-exit-expanded")
            val closing = capture("wait-exit-closing", ::toggle)
            majorHeight("wait-exit-closing", closing, false)
            check(!ControlCapabilities.parseWait(wait.value.node!!).quitEnabled)
            val full = opening.maxOf { it.height }
            val toggles = JSONArray()
            val reversed = try {
                capture("wait-exit-reversal") {
                    var frame = 0
                    // One callback sequence: no queue-idle wait or cross-thread round trip
                    // between the initial toggle and reversals six/three frames later.
                    frames(10) {
                        if (frame == 0 || frame == 6 || frame == 9) {
                            val before = height()
                            val target = !ControlCapabilities.parseWait(wait.value.node!!).quitEnabled
                            toggles.put(JSONObject().put("frame", frame).put("nanos", System.nanoTime())
                                .put("heightBeforePx", before).put("fullHeightPx", full).put("targetExpanded", target))
                            if (frame > 0) check(before in 1 until full) { "Reversal missed intermediate height / $toggles" }
                            toggleOnMain()
                            check(ControlCapabilities.parseWait(wait.value.node!!).quitEnabled == target)
                        }
                        frame++
                    }
                }
            } finally {
                File(dir, "wait-exit-reversal-toggles.json").writeText(toggles.toString(2))
            }
            check(toggles.length() == 3)
            check(reversed.any { it.height in 1 until full })
            check(abs(reversed.last().height - full) <= 1)
            // There must be no jump to zero after a visible region has begun reversing.
            val firstVisible = reversed.indexOfFirst { it.height > full * .1f }
            check(firstVisible >= 0 && reversed.drop(firstVisible).none { it.height == 0 })
            capture("wait-exit-final-close", ::toggle)
            check(!ControlCapabilities.parseWait(wait.value.node!!).quitEnabled)
            ui {
                check(height() == 0)
                check(nodes().none { it.node.config.getOrElse(SemanticsProperties.TestTag) { "" } == "collection_link_quitEvents" })
            }
            record("wait-exit-rapid-reversal-and-disposal", JSONObject().put("toggles", toggles)
                .put("noZeroAfterVisible", true).put("finalHeightPx", reversed.last().height).put("fullHeightPx", full))
        }
        fun collectionDrafts() {
            val baseline = parent.working.value
            val wait = open(ControlCapabilities.WAIT)
            fun conditions(session: NodeEditSession) = ControlCapabilities.parseWait(session.value.node!!).condition.children
            clickTag("collection_link_condition/children")
            await("Condition management") { collections.size == 1 }
            val manager = collectionSession(); val first = conditions(manager).single().id
            clickTag("collection_copy_$first")
            check(conditions(manager).size == 2 && conditions(wait).size == 1 && parent.working.value == baseline)
            clickTag("collection_save"); await("Management confirmed") { collections.isEmpty() }
            check(manager.closed && conditions(wait).size == 2 && parent.working.value == baseline && repo.getRule(rule.id).actions.isEmpty())
            clickTag("collection_link_condition/children"); await("Management reopened") { collections.size == 1 }
            val reopened = collectionSession()
            clickTag("collection_delete_$first")
            check(conditions(reopened).size == 1 && conditions(wait).size == 2)
            leaveCollection(discard = true); check(reopened.closed && conditions(wait).size == 2)
            clickTag("collection_link_condition/children"); await("Nested management") { collections.size == 1 }
            val outer = collectionSession()
            clickText("添加条件组"); await("New group draft") { collections.size == 2 }
            val group = collectionSession(); val added = conditions(group).last()
            check(conditions(outer).size == 2 && conditions(group).size == 3)
            clickTag("collection_link_condition/children/${added.id}/children")
            await("Empty nested group") { collections.size == 3 }
            val inner = collectionSession()
            check(EditorCollections.entries(inner.value.node!!, collections.last().address).isEmpty())
            clickTag("collection_add"); await("New nested leaf") { collections.size == 4 }
            val leaf = collectionSession()
            check(EditorCollections.entries(inner.value.node!!, collections[2].address).isEmpty())
            leaveCollection(discard = true); check(leaf.closed)
            leaveCollection(discard = false); check(inner.closed)
            leaveCollection(discard = true); check(group.closed && conditions(outer).size == 2)
            leaveCollection(discard = false); check(outer.closed)
            cancel(changed = true); check(wait.closed && parent.working.value == baseline)
            record("wait-empty-single-multiple-nested-collections-confirm-cancel-boundaries")
        }
        fun run() {
            var failure: Throwable? = null
            var savedOwnedRule = false
            val previousRuntime = repo.runtime.value
            app.registerActivityLifecycleCallbacks(lifecycle)
            try {
                val info = checkNotNull(runner.uiAutomation.serviceInfo)
                automationFlags = info.flags
                info.flags = info.flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
                runner.uiAutomation.serviceInfo = info
                repo.save(rule); savedOwnedRule = true; parent = repo.edits.open(rule.id, rule, true); runBlocking { parent.declineRecovery() }
                repo.runtime.value = EditorUiChecks.FakeRuntime(repo).apply { protocol = com.hewei.hukori.ipc.Protocol.RUNTIME_VERSION }
                activity = runner.startActivitySync(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
                ui { rendering = true; render(); activity!!.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT }; frames()
                when (part) { "matrix" -> matrix(); "interactions" -> interactions(); else -> error("Unknown UI part $part") }
            } catch (t: Throwable) { failure = t; File(dir, "failure-stacktrace.txt").writeText(t.stackTraceToString()); runCatching { screenshot("failure") } }
            finally {
                val cleanup = JSONArray()
                fun retire(name: String, action: () -> Unit) {
                    try { action(); cleanup.put(JSONObject().put("resource", name).put("passed", true)) }
                    catch (error: Throwable) {
                        cleanup.put(JSONObject().put("resource", name).put("passed", false).put("error", error.stackTraceToString()))
                        val previous = failure
                        if (previous == null) failure = error else if (previous !== error) previous.addSuppressed(error)
                    }
                }
                retire("window event observer") {
                    runner.uiAutomation.setOnAccessibilityEventListener(null)
                    automationFlags?.let { flags ->
                        val info = checkNotNull(runner.uiAutomation.serviceInfo)
                        info.flags = flags
                        runner.uiAutomation.serviceInfo = info
                    }
                }
                retire("frame callback") { ui { rendering = false } }
                retire("activity callbacks") { app.unregisterActivityLifecycleCallbacks(lifecycle) }
                collections.toList().asReversed().forEach { route ->
                    retire("collection draft ${route.editKey}") {
                        repo.edits.nodeEdit(route.editKey)?.let { if (!it.closed) runBlocking { it.discard() } }
                    }
                }
                retire("node draft") { edit?.let { if (!it.closed) runBlocking { it.discard() } } }
                retire("parent draft") { if (::parent.isInitialized && !parent.closed) runBlocking { parent.discard() } }
                retire("view model tasks") { runBlocking { vm.viewModelScope.coroutineContext[Job]?.cancelAndJoin() } }
                retire("owned rule") { if (savedOwnedRule) repo.deleteRules(setOf(rule.id)) }
                retire("runtime fixture") { repo.runtime.value = previousRuntime }
                retire("window") { ui { collections.clear(); edit = null; activity?.finish() }; runner.waitForIdleSync() }
                File(dir, "cleanup.json").writeText(cleanup.toString(2))
                File(dir, "result.json").writeText(JSONObject().put("passed", failure == null).put("part", part).put("checks", results)
                    .put("lastCase", lastCase).put("scope", "Pure product UI with owned drafts; no system effects").toString(2))
            }
            runner.finish(if (failure == null) Activity.RESULT_OK else Activity.RESULT_CANCELED, Bundle().apply {
                putString("directory", dir.absolutePath)
                putString("stream", "HUKORI_CONTROL_WAIT $part passed=${failure == null} checks=${results.length()}\n${failure?.stackTraceToString().orEmpty()}")
            })
        }
    }
}
