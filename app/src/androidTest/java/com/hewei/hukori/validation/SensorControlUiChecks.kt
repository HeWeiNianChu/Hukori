package com.hewei.hukori.validation

import android.app.Activity
import android.app.Application
import android.app.Instrumentation
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.os.*
import android.view.*
import android.view.inspector.WindowInspector
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowInsetsCompat
import com.hewei.hukori.*
import com.hewei.hukori.data.*
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.*
import com.hewei.hukori.ui.design.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.roundToInt
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.nav.core.*

/** Real editor windows and owned drafts only: never invokes a sensor or system control. */
object SensorControlUiChecks {
    const val PACKAGE = "com.hewei.hukori.sensorcontrols.editorcheck"

    @JvmStatic fun startup(runner: Instrumentation) {
        check(runner.targetContext.packageName == PACKAGE)
        Thread.setDefaultUncaughtExceptionHandler { _, error ->
            runCatching { File(runner.targetContext.cacheDir, "sensor-ui-uncaught.txt").writeText(error.stackTraceToString()) }
            Runtime.getRuntime().halt(2)
        }
    }

    @JvmStatic fun run(runner: Instrumentation) {
        check(runner.targetContext.packageName == PACKAGE && Build.VERSION.SDK_INT >= 29)
        val app = runner.targetContext.applicationContext as HukoriApplication
        val repo = app.repository
        val vm = HukoriViewModel(app)
        val dir = File(app.getExternalFilesDir(null), "sensor-ui-${System.currentTimeMillis()}").apply { mkdirs() }
        val cases = JSONArray()
        var activity: MainActivity? = null
        var installContent: (() -> Unit)? = null
        var current by mutableStateOf<NodeEditSession?>(null)
        var theme by mutableStateOf("LIGHT")
        var fontScale = 1f
        var serial = 0
        val rule = RuleDefinition(id = "sensor-ui-${UUID.randomUUID()}", name = "传感器界面验证", hook = null, automatic = true, actions = emptyList())
        var parent: CommandEditSession? = null
        val life = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(a: Activity) { if (a is MainActivity && a !== activity) { activity = a; installContent?.invoke() } }
            override fun onActivityCreated(a: Activity, b: Bundle?) {}
            override fun onActivityStarted(a: Activity) {}
            override fun onActivityPaused(a: Activity) {}
            override fun onActivityStopped(a: Activity) {}
            override fun onActivitySaveInstanceState(a: Activity, b: Bundle) {}
            override fun onActivityDestroyed(a: Activity) {}
        }
        fun ui(block: () -> Unit) {
            var error: Throwable? = null
            runner.runOnMainSync { try { block() } catch (t: Throwable) { error = t } }
            error?.let { throw it }
        }
        data class Located(val root: View, val node: SemanticsNode)
        fun nodes(measureRetained: Boolean = false): List<Located> {
            fun owner(view: View): SemanticsOwner? {
                if (view.javaClass.name == "androidx.compose.ui.platform.AndroidComposeView")
                    return view.javaClass.getMethod("getSemanticsOwner").invoke(view) as SemanticsOwner
                if (view is android.view.ViewGroup) repeat(view.childCount) { owner(view.getChildAt(it))?.let { return it } }
                return null
            }
            return WindowInspector.getGlobalWindowViews().filter { it.isShown }.flatMap { root ->
                owner(root)?.getAllSemanticsNodes(false).orEmpty().filter { node ->
                    measureRetained || generateSequence(node.parent) { it.parent }.none { it.config.isClearingSemantics }
                }.map { Located(root, it) }
            }
        }
        fun tag(value: String) = nodes().lastOrNull { it.node.config.getOrElse(SemanticsProperties.TestTag) { "" } == value }
        fun text(value: String) = nodes().lastOrNull { it.node.config.getOrElse(SemanticsProperties.Text) { emptyList() }.any { it.text == value } }
        fun await(message: String, condition: () -> Boolean) {
            val deadline = SystemClock.uptimeMillis() + 12000
            while (true) {
                var ready = false; ui { ready = condition() }
                if (ready) return
                check(SystemClock.uptimeMillis() < deadline) { message }
                SystemClock.sleep(40) // Bounded test wait, never installed in a product event source.
            }
        }
        fun settled() { runner.waitForIdleSync(); SystemClock.sleep(650) }
        fun record(id: String, data: JSONObject = JSONObject()) {
            cases.put(data.put("id", id).put("theme", theme).put("fontScale", fontScale))
            File(dir, "result.json").writeText(JSONObject().put("complete", false).put("cases", cases).toString(2))
            runner.sendStatus(0, Bundle().apply { putString("sensorUiCase", id) })
        }
        fun clickable(item: Located): Located = Located(item.root,
            generateSequence(item.node) { it.parent }.first { it.config.contains(SemanticsActions.OnClick) })
        fun point(item: Located): Pair<Float, Float> {
            val screen = IntArray(2); val window = IntArray(2)
            item.root.getLocationOnScreen(screen); item.root.getLocationInWindow(window)
            return (item.node.boundsInWindow.center.x + screen[0] - window[0]) to
                (item.node.boundsInWindow.center.y + screen[1] - window[1])
        }
        fun pointer(action: Int, position: Pair<Float, Float>, down: Long) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, position.first, position.second, 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            try { runner.sendPointerSync(event) } finally { event.recycle() }
        }
        fun tap(find: () -> Located?) {
            var item: Located? = null; var previous: Pair<Float,Float>? = null; var stable = 0
            await("Missing, covered or moving tap target") {
                item = find()
                val ready = item != null && item!!.root.hasWindowFocus() && item!!.node.boundsInWindow.height > 0
                val xy = if (ready) point(item!!) else null
                stable = if (xy != null && xy == previous) stable + 1 else 0
                previous = xy
                ready && stable >= 2
            }
            var xy = 0f to 0f
            ui {
                item = checkNotNull(find());check(item!!.root.hasWindowFocus());xy = point(item!!)
                val located = item!!;val b = located.node.boundsInWindow
                File(dir, "tap-last.json").writeText(JSONObject().put("pointX",xy.first).put("pointY",xy.second)
                    .put("bounds",b.toString()).put("rootWidth",located.root.width).put("rootHeight",located.root.height)
                    .put("semantics",located.node.config.toString()).toString(2))
            }
            val down = SystemClock.uptimeMillis(); pointer(MotionEvent.ACTION_DOWN, xy, down)
            pointer(MotionEvent.ACTION_UP, xy, down)
        }
        fun tapOwnedSave() {
            await("Owned save button missing") { tag("sensor_application_save")?.root?.hasWindowFocus() == true }
            ui {
                val item = clickable(checkNotNull(tag("sensor_application_save")))
                check(activity?.window?.decorView === item.root) { "Picker save is not in the owned activity window" }
                val location = IntArray(2);item.root.getLocationInWindow(location)
                val b = item.node.boundsInWindow
                val x = b.center.x-location[0];val y = b.center.y-location[1]
                check(x in 0f..item.root.width.toFloat() && y in 0f..item.root.height.toFloat())
                val down = SystemClock.uptimeMillis()
                for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                    val event = MotionEvent.obtain(down,SystemClock.uptimeMillis(),action,x,y,0).apply { source=InputDevice.SOURCE_TOUCHSCREEN }
                    try { check(item.root.dispatchTouchEvent(event)) { "Owned window did not consume save touch" } }
                    finally { event.recycle() }
                }
            }
        }
        fun tapTag(value: String) = tap { tag(value)?.let(::clickable) }
        fun tapText(value: String) = tap { text(value)?.let(::clickable) }
        fun userFieldHeight(): Float = nodes(true).lastOrNull {
            it.node.config.getOrElse(SemanticsProperties.TestTag) { "" } == "reference_input_用户 ID"
        }?.node?.boundsInWindow?.height ?: 0f
        fun field(label: String): Located? {
            val item = text(label) ?: return null
            fun children(n: SemanticsNode): List<SemanticsNode> = listOf(n) + n.children.flatMap(::children)
            val node = generateSequence(item.node) { it.parent }.firstNotNullOfOrNull { p ->
                children(p).firstOrNull { it.config.contains(SemanticsActions.SetText) }
            } ?: return null
            return Located(item.root, node)
        }
        fun edit(label: String, value: String) {
            await("Missing input $label") { field(label) != null }
            ui { check(field(label)!!.node.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(value))) }
        }
        fun scrollToTop() {
            ui { nodes().filter { it.root.hasWindowFocus() }.map { it.node }
                .filter { it.config.contains(SemanticsActions.ScrollBy) && it.config.contains(SemanticsProperties.VerticalScrollAxisRange) }
                .forEach { it.config[SemanticsActions.ScrollBy].action?.invoke(0f, -100000f) } }
            settled()
        }
        fun showField(label: String) {
            scrollToTop()
            repeat(12) {
                var shown = false
                ui {
                    val item = field(label)
                    shown = item != null && item.node.boundsInWindow.height >= 28 * item.root.resources.displayMetrics.density
                    if (!shown) item?.let { located ->
                        generateSequence(located.node.parent) { it.parent }.firstOrNull { it.config.contains(SemanticsActions.ScrollBy) }
                            ?.config?.get(SemanticsActions.ScrollBy)?.action?.invoke(0f, 200f)
                    }
                }
                if (shown) return
                SystemClock.sleep(100)
            }
            error("Input is not reachable: $label")
        }
        fun ownerWindow(root: View): Window {
            fun find(view: View): Window? {
                if (view is DialogWindowProvider) return view.window
                if (view is android.view.ViewGroup) repeat(view.childCount) { find(view.getChildAt(it))?.let { return it } }
                return null
            }
            return find(root) ?: checkNotNull(activity).window.also { check(it.decorView === root) { "Unknown owned window" } }
        }
        fun capture(item: Located, label: String): Pair<Bitmap, String> {
            var window: Window? = null; var area = android.graphics.Rect()
            ui {
                window = ownerWindow(item.root)
                val b = item.node.boundsInWindow
                area = android.graphics.Rect(b.left.roundToInt(), b.top.roundToInt(), b.right.roundToInt(), b.bottom.roundToInt())
            }
            check(area.width() > 0 && area.height() > 0) { "Empty capture $label" }
            val bitmap = Bitmap.createBitmap(area.width(), area.height(), Bitmap.Config.ARGB_8888)
            val done = CountDownLatch(1); var result = -1
            PixelCopy.request(window!!, area, bitmap, { result = it; done.countDown() }, Handler(Looper.getMainLooper()))
            check(done.await(8, TimeUnit.SECONDS) && result == PixelCopy.SUCCESS) { "PixelCopy $label failed: $result" }
            val first = bitmap.getPixel(0, 0)
            check((0 until bitmap.height step 8).any { y -> (0 until bitmap.width step 8).any { x -> bitmap.getPixel(x, y) != first } }) { "Blank capture $label" }
            val file = "${serial++}-$label-$theme-$fontScale.png"
            File(dir, file).outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            return bitmap to file
        }
        fun screenshot(label: String, find: () -> Located? = { tag("node_configuration_dialog") }): String {
            var item: Located? = null; ui { item = find() }
            val (bitmap, name) = capture(checkNotNull(item) { "Missing capture $label" }, label)
            bitmap.recycle(); return name
        }
        fun back() { runner.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK); settled() }
        fun hideImeIfShown() {
            settled()
            ui {
                val root = tag("sensor_application_save")?.root ?: tag("node_configuration_dialog")?.root
                if (root != null) (app.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
                    .hideSoftInputFromWindow(root.windowToken, 0)
            }
            await("Owned keyboard did not hide") {
                val root = tag("sensor_application_save")?.root ?: tag("node_configuration_dialog")?.root
                root != null && WindowInsetsCompat.toWindowInsetsCompat(root.rootWindowInsets, root).getInsets(WindowInsetsCompat.Type.ime()).bottom == 0
            }
            settled()
        }
        fun open(def: CapabilityDefinition, args: Map<String, JsonPrimitive> = if (SensorCapabilities.sensor(def.script!!.provider) == SensorCapabilities.Sensor.APP)
            mapOf("packageName" to JsonPrimitive(PACKAGE)) else emptyMap()): NodeEditSession {
            val fragment = NodeFragment(def.kind, node = def.script!!.copy(id = UUID.randomUUID().toString(), configuration = args))
            val session = repo.edits.beginNode(rule.id, fragment, InsertionTarget(def.kind))
            ui { current = session }
            await("Missing form ${def.id}") { tag("node_config_save") != null && text(def.name) != null }
            settled(); return session
        }
        fun close() { tapTag("node_config_cancel"); await("Node cancel did not close") { current == null }; settled() }
        fun rotate(orientation: Int) {
            val previous = activity
            ui { activity!!.requestedOrientation = orientation }
            await("Owned activity did not recreate") { activity !== previous && activity?.resources?.configuration?.orientation ==
                if (orientation == ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE) android.content.res.Configuration.ORIENTATION_LANDSCAPE else android.content.res.Configuration.ORIENTATION_PORTRAIT }
            settled()
        }
        fun verifyGeometry(id: String): JSONObject {
            val report = JSONObject(); val gaps = JSONArray()
            ui {
                val all = nodes(); val layouts = mutableListOf<TextLayoutResult>()
                all.forEach { it.node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(layouts) }
                check(layouts.isNotEmpty() && layouts.all { abs(it.layoutInput.density.fontScale - fontScale) < .01f }) { "Wrong real font scale: $id" }
                val root = tag("node_configuration_dialog")!!.root
                fun kind(node: SemanticsNode): String? = when {
                    node.config.getOrElse(PreferenceContourKey) { "" } == "row" -> "row"
                    node.config.getOrElse(PreferenceContourKey) { "" } == "surface" -> "surface"
                    node.config.getOrElse(FormGeometryKey) { "" } == "field" || node.config.getOrElse(FormContentKindKey) { "" } == "FIELD" -> "field"
                    node.config.getOrElse(DescriptionBlock) { false } -> "section"
                    else -> null
                }
                val controls = all.filter { it.root === root }.map { it.node }
                    .filter { kind(it) != null && it.boundsInWindow.height >= it.size.height - 1 && it.boundsInWindow.height > 0 }
                    .filter { node -> generateSequence(node.parent) { it.parent }.none { kind(it) != null } }
                    .sortedBy { it.boundsInWindow.top }
                val density = root.resources.displayMetrics.density
                controls.zipWithNext().forEach { (a, b) ->
                    val gap = (b.boundsInWindow.top - a.boundsInWindow.bottom) / density
                    // Actual inputs and description surfaces interrupt transparent rows,
                    // including the user field revealed between separate wrappers.
                    val expected = when {
                        kind(a) == "row" && kind(b) == "row" -> 0f
                        kind(a) == "section" || kind(b) == "section" -> 12f
                        kind(a) == "field" || kind(b) == "field" -> 6f
                        else -> 12f
                    }
                    check(abs(gap - expected) < .6f) { "$id ${kind(a)} -> ${kind(b)}: $gap dp, expected $expected" }
                    gaps.put(JSONObject().put("from", kind(a)).put("to", kind(b)).put("gapDp", gap).put("expectedDp", expected))
                }
                controls.filter { kind(it) == "row" }.forEach { check(it.boundsInWindow.height / density >= 47.5f) { "$id small row" } }
                for (key in listOf("node_config_cancel", "node_config_save")) {
                    val button = tag(key)!!
                    check(button.node.boundsInWindow.height >= button.node.size.height - 1 && button.node.boundsInWindow.top >= 0 && button.node.boundsInWindow.bottom <= button.root.height + 1) { "$id inaccessible $key" }
                }
                report.put("actualFontScale", layouts.first().layoutInput.density.fontScale).put("controlGaps", gaps)
            }
            return report
        }
        fun pressCheck(id: String) {
            val draft = current?.value
            var row: Located? = null
            ui { row = nodes().firstOrNull { it.root.hasWindowFocus() && it.node.config.getOrElse(PreferenceContourKey) { "" } == "row" && it.node.boundsInWindow.height >= it.node.size.height - 1 } }
            val item = row ?: return
            val (before, beforeName) = capture(item, "$id-before-press")
            var xy = 0f to 0f; ui { xy = point(item) }; val down = SystemClock.uptimeMillis()
            try {
                pointer(MotionEvent.ACTION_DOWN, xy, down); SystemClock.sleep(180)
                val (pressed, pressedName) = capture(item, "$id-pressed")
                try {
                    var changed = 0
                    for (y in 4 until before.height - 4 step 4) for (x in 4 until before.width - 4 step 4)
                        if (before.getPixel(x, y) != pressed.getPixel(x, y)) changed++
                    check(changed > 8) { "No actual press feedback $id" }
                    for ((x, y) in listOf(1 to 1, before.width - 2 to 1, 1 to before.height - 2, before.width - 2 to before.height - 2))
                        check(before.getPixel(x, y) == pressed.getPixel(x, y)) { "Press paints transparent row corner: $id" }
                    record("$id-press", JSONObject().put("before", beforeName).put("pressed", pressedName).put("changedSamples", changed))
                } finally { pressed.recycle() }
            } finally { pointer(MotionEvent.ACTION_CANCEL, xy, down); before.recycle() }
            settled()
            check(current?.value == draft) { "Cancelled press changed draft: $id" }
            record("$id-press-cancel", JSONObject().put("screenshot", screenshot("$id-press-cancel")))
        }
        fun changeUser(id: String, specific: Boolean = true) {
            scrollToTop()
            tapText("用户"); settled()
            val heights = JSONArray(); val done = CountDownLatch(1); var error: Throwable? = null
            var root: View? = null; ui { root = tag("node_configuration_dialog")!!.root }
            var beforeHeight = 0f; ui { beforeHeight = userFieldHeight() }
            val start = SystemClock.uptimeMillis()
            val listener = ViewTreeObserver.OnDrawListener {
                try { heights.put(JSONObject().put("atMs", SystemClock.uptimeMillis() - start).put("height", userFieldHeight())) }
                catch (t: Throwable) { error = t; done.countDown() }
            }
            lateinit var frame: Choreographer.FrameCallback
            frame = Choreographer.FrameCallback {
                root!!.invalidate()
                if (SystemClock.uptimeMillis() - start >= 1000) done.countDown() else Choreographer.getInstance().postFrameCallback(frame)
            }
            ui { root!!.viewTreeObserver.addOnDrawListener(listener); Choreographer.getInstance().postFrameCallback(frame) }
            try { tapText(if (specific) "指定用户" else "当前执行用户"); check(done.await(5, TimeUnit.SECONDS)); error?.let { throw it } }
            finally { ui { root!!.viewTreeObserver.removeOnDrawListener(listener); Choreographer.getInstance().removeFrameCallback(frame) } }
            await("User field visibility did not settle") { ((field("用户 ID")?.node?.boundsInWindow?.height ?: 0f) > 0f) == specific }; settled()
            var full = beforeHeight; ui { full = maxOf(full, userFieldHeight()) }
            check(full > 0)
            val intermediate = (0 until heights.length()).count { heights.getJSONObject(it).getDouble("height").let { h -> h > 0 && h < full - 1 } }
            val state = if (specific) "expanded" else "collapsed"
            File(dir, "${serial++}-$id-user-$state-$theme-$fontScale-frames.json").writeText(heights.toString(2))
            check(intermediate > 0) { "No visible user-field transition $id" }
            record("$id-user-$state", verifyGeometry(id).put("frames", heights).put("intermediateFrames", intermediate).put("screenshot", screenshot("$id-user-$state")))
        }
        fun reverseUser(id: String, session: NodeEditSession) {
            scrollToTop()
            val heights = JSONArray(); val done = CountDownLatch(1)
            var root: View? = null; var full = 0f; var reversed = false; var error: Throwable? = null
            ui { root = tag("node_configuration_dialog")!!.root; full = userFieldHeight() }
            fun target(value: String) {
                val valueBefore = session.value
                val node = requireNotNull(valueBefore.node)
                session.update(valueBefore.copy(node = node.copy(configuration = node.configuration + ("user" to JsonPrimitive(value)))))
            }
            val reopen = Runnable { runCatching { target("SPECIFIC") }.onFailure { error = it; done.countDown() } }
            val start = SystemClock.uptimeMillis()
            val listener = ViewTreeObserver.OnDrawListener {
                try {
                    val height = userFieldHeight()
                    heights.put(JSONObject().put("atMs", SystemClock.uptimeMillis() - start).put("height", height))
                    if (!reversed && height > 0 && height < full * .75f) { reversed = true; root!!.post(reopen) }
                } catch (t: Throwable) { error = t; done.countDown() }
            }
            lateinit var frame: Choreographer.FrameCallback
            frame = Choreographer.FrameCallback {
                root!!.invalidate()
                if (SystemClock.uptimeMillis() - start >= 1200) done.countDown() else Choreographer.getInstance().postFrameCallback(frame)
            }
            ui { root!!.viewTreeObserver.addOnDrawListener(listener); Choreographer.getInstance().postFrameCallback(frame); target("CURRENT") }
            try { check(done.await(5, TimeUnit.SECONDS)); error?.let { throw it } }
            finally { ui { root!!.viewTreeObserver.removeOnDrawListener(listener); root!!.removeCallbacks(reopen); Choreographer.getInstance().removeFrameCallback(frame) } }
            settled()
            File(dir, "${serial++}-$id-user-reverse-$theme-$fontScale-frames.json").writeText(heights.toString(2))
            check(reversed) { "No in-progress reversal $id" }
            val values = (0 until heights.length()).map { heights.getJSONObject(it).getDouble("height") }
            check(values.min() > 0 && values.zipWithNext().any { (a,b) -> b > a + 1 }) { "User-field reversal snapped or did not resume: $id" }
            ui { check(abs(userFieldHeight() - full) <= 1) }
            record("$id-user-reverse", verifyGeometry(id).put("frames", heights).put("source", "owned draft targets; reverse during visible collapse"))
        }
        fun keyboard(id: String) {
            showField("用户 ID")
            tap { field("用户 ID") }; settled()
            var bottom = 0
            await("Real IME did not compress $id") {
                val root = tag("node_configuration_dialog")!!.root
                bottom = WindowInsetsCompat.toWindowInsetsCompat(root.rootWindowInsets, root).getInsets(WindowInsetsCompat.Type.ime()).bottom
                bottom > 100
            }
            edit("用户 ID", "12")
            var input: Located? = null; ui { input = field("用户 ID") }
            ui { input!!.node.config[SemanticsActions.SetSelection].action?.invoke(0, 2, false) }
            record("$id-ime", verifyGeometry(id).put("imeBottomPx", bottom).put("screenshot", screenshot("$id-ime")))
            back()
        }
        fun pickerRoot(): Located? = field("应用包名")?.let { item ->
            Located(item.root, generateSequence(item.node) { it.parent }.last())
        }
        fun selectFromList(id: String) {
            tapTag("home_search_anchor")
            await("Picker search missing") { tag("home_search_query") != null }
            ui { check(tag("home_search_query")!!.node.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(PACKAGE))) }
            await("Owned package missing from real application search") { text(PACKAGE) != null }
            // Dismiss the keyboard before tapping; search and selection still use the real page.
            back()
            var choice: Located? = null
            ui { choice = text(PACKAGE)?.let(::clickable) }
            val (before, beforeName) = capture(checkNotNull(choice), "$id-picker-unselected")
            before.recycle()
            tap { text(PACKAGE)?.let(::clickable) }; settled()
            ui { check(field("应用包名")!!.node.config[SemanticsProperties.EditableText].text == PACKAGE) }
            val (selected, selectedName) = capture(checkNotNull(choice), "$id-picker-selected")
            selected.recycle()
            record("$id-picker-search-radio", JSONObject().put("before", beforeName).put("selected", selectedName))
            // Search has its own back boundary; leave it before testing page discard.
            if (run { var expanded = false; ui { expanded = tag("home_search_query") != null }; expanded }) back()
        }
        app.registerActivityLifecycleCallbacks(life)
        try {
            repo.save(rule); parent = repo.edits.open(rule.id, rule, true); runBlocking { parent!!.declineRecovery() }
            repo.runtime.value = EditorUiChecks.FakeRuntime(repo).apply { protocol = com.hewei.hukori.ipc.Protocol.RUNTIME_VERSION }
            installContent = {
                activity!!.setContent {
                    HukoriAppTheme(parseThemeModeOrDefault(theme)) {
                        val stack = rememberNavBackStack<Route>(Route.Editor(rule.id, false))
                        CompositionLocalProvider(LocalOpenApplicationPicker provides { key -> stack.add(Route.ApplicationPicker(key)) }) {
                            NavDisplay(stack, onBack = { if (stack.size > 1) stack.removeLastOrNull() }) {
                                entry<Route.Editor> { Scaffold { Text("传感器界面验证", Modifier.fillMaxSize()) } }
                                entry<Route.ApplicationPicker> { route -> ApplicationPickerPage(vm, route.editKey, back = { stack.removeLastOrNull() }) }
                            }
                            NodeConfigurationSheet(vm, current, visible = stack.lastOrNull() !is Route.ApplicationPicker) { current = null }
                        }
                    }
                }
            }
            val definitions = SensorCapabilities.definitions
            check(definitions.size == 12 && definitions.count { it.kind == CapabilityKind.ACTION } == 8)
            for (scale in listOf(1f, 1.6f)) {
                fontScale = scale
                if (activity != null) { ui { activity!!.finish() }; settled(); activity = null }
                runner.startActivitySync(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra("ownedSensorFontScale", scale))
                await("Owned activity missing") { activity != null }; settled()
                for (mode in listOf("LIGHT", "DARK", "MONET_LIGHT", "MONET_DARK")) {
                    ui { theme = mode }; settled()
                    for (def in definitions) {
                        val id = def.script!!.provider
                        val before = parent!!.working.value
                        val session = open(def)
                        record("$id-render", verifyGeometry(id).put("screenshot", screenshot(id)))
                        pressCheck(id)
                        if (SensorCapabilities.sensor(id) != SensorCapabilities.Sensor.ALL) {
                            changeUser(id)
                            if (mode == "LIGHT") {
                                changeUser(id, false)
                                changeUser(id)
                                reverseUser(id, session)
                                edit("用户 ID", "bad")
                                tapTag("node_config_save"); settled(); check(!session.closed)
                                edit("用户 ID", "0")
                                keyboard(id)
                                rotate(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE)
                                check(session.value.node!!.configuration["userId"] == JsonPrimitive("12"))
                                record("$id-landscape", verifyGeometry(id).put("screenshot", screenshot("$id-landscape")))
                                keyboard("$id-landscape")
                                rotate(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT)
                            }
                        }
                        if (SensorCapabilities.sensor(id) == SensorCapabilities.Sensor.ALL && mode == "LIGHT") {
                            rotate(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE)
                            record("$id-landscape", verifyGeometry(id).put("screenshot", screenshot("$id-landscape")))
                            rotate(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT)
                        }
                        close(); check(parent!!.working.value == before)
                        check(repo.getRule(rule.id).actions.isEmpty())
                        record("$id-cancel-keeps-parent")
                    }
                    for (def in definitions.filter { SensorCapabilities.sensor(it.script!!.provider) == SensorCapabilities.Sensor.APP }) {
                        val id = def.script!!.provider
                        val before = parent!!.working.value
                        val session = open(def, mapOf("packageName" to JsonPrimitive("android")))
                        tapText("选择应用"); await("Picker missing") { tag("sensor_application_save") != null }; settled()
                        selectFromList(id)
                        back(); await("Picker discard missing") { tag("node_discard_confirm") != null }
                        tapText("继续编辑"); settled()
                        if (mode == "LIGHT") {
                            rotate(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE)
                            ui { check(field("应用包名")!!.node.config[SemanticsProperties.EditableText].text == PACKAGE) }
                            rotate(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT)
                        }
                        record("$id-picker", JSONObject().put("screenshot", screenshot("$id-picker", ::pickerRoot)))
                        back(); tapTag("node_discard_confirm")
                        await("Parent form missing") { tag("node_config_save") != null }; settled()
                        check(session.value.node!!.configuration["packageName"] == JsonPrimitive("android"))
                        tapText("选择应用"); await("Picker missing") { tag("sensor_application_save") != null }; settled()
                        edit("应用包名", PACKAGE); hideImeIfShown()
                        record("$id-picker-before-save", JSONObject().put("screenshot", screenshot("$id-picker-before-save", ::pickerRoot)))
                        tapOwnedSave()
                        await("Picker confirm missing") { tag("node_config_save") != null }; settled()
                        check(session.value.node!!.configuration["packageName"] == JsonPrimitive(PACKAGE))
                        check(parent!!.working.value == before)
                        var oldInput: ((AnnotatedString) -> Boolean)? = null
                        ui { oldInput = field("应用包名")!!.node.config[SemanticsActions.SetText].action; field("应用包名")!!.node.config[SemanticsActions.SetSelection].action?.invoke(0, PACKAGE.length, false) }
                        close(); ui { oldInput?.invoke(AnnotatedString("com.hewei.hukori.late")) }
                        check(parent!!.working.value == before)
                        record("$id-picker-save-cancel-selection-late-input", JSONObject().put("saveTouch", "MotionEvent dispatched to verified owned Activity decor; system input routing not asserted"))
                    }
                }
            }
            for (def in definitions) {
                val before = parent!!.working.value
                open(def); tapTag("node_config_save"); await("Confirm failed ${def.id}") { current == null }; settled()
                val after = parent!!.working.value
                val inserted = (if (def.kind == CapabilityKind.ACTION) after.actions else after.conditions).last()
                check(inserted.provider == def.script!!.provider && after != before)
                check(repo.getRule(rule.id).actions.isEmpty() && repo.getRule(rule.id).conditions.isEmpty())
                record("${def.script!!.provider}-confirm-parent-only")
            }
            File(dir, "result.json").writeText(JSONObject().put("complete", true).put("failed", 0).put("forms", 12).put("variants", 8)
                .put("capture", "PixelCopy from owned GPU windows; external overlays excluded").put("cases", cases).toString(2))
            runner.finish(Activity.RESULT_OK, Bundle().apply { putString("stream", "HUKORI_SENSOR_UI forms=12 variants=8 failed=0"); putString("artifacts", dir.path) })
        } catch (t: Throwable) {
            File(dir, "result.json").writeText(JSONObject().put("complete", false).put("failed", 1).put("error", t.stackTraceToString()).put("cases", cases).toString(2))
            runner.finish(Activity.RESULT_CANCELED, Bundle().apply { putString("stream", t.stackTraceToString()); putString("artifacts", dir.path) })
        } finally {
            runCatching { runBlocking { current?.takeUnless { it.closed }?.discard(); parent?.discard() } }
            repo.runtime.value = null
            ui { activity?.finish() }
            app.unregisterActivityLifecycleCallbacks(life)
            installContent = null; activity = null
        }
    }
}
