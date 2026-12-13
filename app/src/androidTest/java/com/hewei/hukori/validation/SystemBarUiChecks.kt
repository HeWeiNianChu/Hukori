package com.hewei.hukori.validation

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.os.SystemClock
import android.view.Choreographer
import android.view.MotionEvent
import androidx.activity.compose.setContent
import androidx.compose.runtime.*
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import com.hewei.hukori.*
import com.hewei.hukori.data.*
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.*
import com.hewei.hukori.ui.design.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.nav.core.*

/** Only disabled drafts and this package's ordinary application windows. No bar actions execute. */
object SystemBarUiChecks {
    const val PACKAGE = "com.hewei.hukori.systembars.editorcheck"
    @JvmStatic fun startup(runner: Instrumentation) {
        check(runner.targetContext.packageName == PACKAGE)
        Thread.setDefaultUncaughtExceptionHandler { _, error ->
            runCatching { File(runner.targetContext.cacheDir, "system-bars-uncaught.txt").writeText(error.stackTraceToString()) }
            Runtime.getRuntime().halt(2)
        }
    }
    @JvmStatic fun run(runner: Instrumentation) {
        check(runner.targetContext.packageName == PACKAGE)
        val app = runner.targetContext.applicationContext as HukoriApplication
        val repo = app.repository
        val vm = HukoriViewModel(app)
        val dir = File(app.getExternalFilesDir(null), "system-bars-${System.currentTimeMillis()}").apply { mkdirs() }
        val checks = JSONArray()
        val geometry = JSONArray()
        val pixels = JSONArray()
        val motion = JSONArray()
        val id = "system-bars-owned-${UUID.randomUUID()}"
        var activity: MainActivity? = null
        var current by mutableStateOf<NodeEditSession?>(null)
        var theme by mutableStateOf("LIGHT")
        var large by mutableStateOf(false)
        var render: (() -> Unit)? = null
        val life = object : android.app.Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(a: Activity, state: Bundle?) {
                if (a is MainActivity) {
                    a.setShowWhenLocked(true)
                    a.setTurnScreenOn(true)
                    a.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            }
            override fun onActivityResumed(a: Activity) {
                if (a is MainActivity && a !== activity) { activity = a; render?.invoke() }
            }
            override fun onActivityStarted(a: Activity) {}
            override fun onActivityPaused(a: Activity) {}
            override fun onActivityStopped(a: Activity) {}
            override fun onActivitySaveInstanceState(a: Activity, state: Bundle) {}
            override fun onActivityDestroyed(a: Activity) {}
        }
        app.registerActivityLifecycleCallbacks(life)
        fun ui(block: () -> Unit) {
            var error: Throwable? = null
            runner.runOnMainSync { try { block() } catch (t: Throwable) { error = t } }
            error?.let { throw it }
        }
        fun roots() = android.view.inspector.WindowInspector.getGlobalWindowViews().filter { it.isShown }
        fun nodes(): List<SemanticsNode> {
            fun owner(view: android.view.View): SemanticsOwner? {
                if (view.javaClass.name == "androidx.compose.ui.platform.AndroidComposeView")
                    return view.javaClass.getMethod("getSemanticsOwner").invoke(view) as SemanticsOwner
                if (view is android.view.ViewGroup) repeat(view.childCount) { owner(view.getChildAt(it))?.let { return it } }
                return null
            }
            return roots().flatMap { owner(it)?.getAllSemanticsNodes(false).orEmpty() }.filter { node ->
                generateSequence(node.parent) { it.parent }.none { it.config.isClearingSemantics }
            }
        }
        fun tag(value: String) = nodes().firstOrNull { it.config.getOrElse(SemanticsProperties.TestTag) { "" } == value }
        fun text(value: String) = nodes().firstOrNull { it.config.getOrElse(SemanticsProperties.Text) { emptyList() }.any { it.text == value } }
        fun await(label: String, condition: () -> Boolean) {
            val done = CountDownLatch(1)
            val end = SystemClock.uptimeMillis() + 10000
            var error: Throwable? = null
            ui { Choreographer.getInstance().postFrameCallback(object : Choreographer.FrameCallback {
                override fun doFrame(time: Long) {
                    try {
                        if (condition()) { done.countDown(); return }
                        check(SystemClock.uptimeMillis() < end) { label }
                        Choreographer.getInstance().postFrameCallback(this)
                    } catch (t: Throwable) { error = t; done.countDown() }
                }
            }) }
            check(done.await(12, TimeUnit.SECONDS)) { label }; error?.let { throw it }
        }
        fun frames(count: Int = 24) { var remaining = count; await("frame deadline") { --remaining <= 0 } }
        fun clickTag(value: String) {
            await("Missing $value") { tag(value) != null }
            ui { check(tag(value)!!.config[SemanticsActions.OnClick].action!!.invoke()) }; frames(12)
        }
        fun clickText(value: String) {
            await("Missing $value") { text(value) != null }
            ui {
                var node = requireNotNull(text(value))
                while (!node.config.contains(SemanticsActions.OnClick)) node = requireNotNull(node.parent)
                check(node.config[SemanticsActions.OnClick].action!!.invoke())
            }; frames(12)
        }
        fun input() = requireNotNull(tag("reference_input_显示屏 ID"))
        fun editText(value: String) { ui { check(input().config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(value))) }; frames(6) }
        fun hideKeyboard() {
            ui {
                val imm = app.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
                roots().forEach { imm.hideSoftInputFromWindow(it.windowToken, 0) }
            }
            await("Keyboard retained") { roots().none {
                androidx.core.view.ViewCompat.getRootWindowInsets(it)?.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime()) == true
            } }; frames(12)
        }
        fun capture(name: String): Bitmap {
            runner.waitForIdleSync()
            return requireNotNull(runner.uiAutomation.takeScreenshot()).also { bitmap ->
                File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            }
        }
        fun screenBounds(node: SemanticsNode): Rect {
            val root = roots().last { view ->
                // Each form and its descendants share their Android window's bounds.
                val window = android.graphics.Rect(); view.getWindowVisibleDisplayFrame(window)
                window.width() > 0 && view.hasWindowFocus()
            }
            val screen = IntArray(2); val window = IntArray(2)
            root.getLocationOnScreen(screen); root.getLocationInWindow(window)
            return node.boundsInWindow.translate((screen[0] - window[0]).toFloat(), (screen[1] - window[1]).toFloat())
        }
        fun row(label: String): SemanticsNode = generateSequence(requireNotNull(text(label))) { it.parent }
            .first { it.config.getOrElse(PreferenceContourKey) { "" } == "row" }
        fun verifyGeometry(provider: String) {
            ui {
                val expectedScale = if (large) 1.4f else 1f
                val layouts = nodes().flatMap { node ->
                    val results = mutableListOf<TextLayoutResult>()
                    node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(results)
                    results
                }
                check(layouts.isNotEmpty() && layouts.all {
                    kotlin.math.abs(it.layoutInput.density.fontScale - expectedScale) < .01f
                }) { "Font scale did not reach dialog: $provider / $expectedScale" }
                val density = app.resources.displayMetrics.density
                val displayRow = row("显示屏").boundsInWindow
                val field = input().boundsInWindow
                check(kotlin.math.abs((field.top - displayRow.bottom) / density - 6f) <= 1f) {
                    "$provider field gap ${(field.top - displayRow.bottom) / density} dp / display=$displayRow / field=$field"
                }
                val save = requireNotNull(tag("node_config_save")).boundsInWindow
                val cancel = requireNotNull(tag("node_config_cancel")).boundsInWindow
                // Miuix 0.9.4 TextButton's default minimum is 40dp; icon targets use 48dp.
                check(save.height / density >= 39 && cancel.right < save.left) { "Buttons $save / $cancel / density=$density" }
                if (provider in SystemBars.hideActions) {
                    val labels = listOf("键盘显示时继续隐藏", "锁屏时继续隐藏", "通知面板展开时继续隐藏") +
                        if (provider == SystemBars.STATUS_HIDE) listOf("摄像头区域") else emptyList()
                    val rows = labels.map { row(it).boundsInWindow }
                    check(kotlin.math.abs((rows.first().top - field.bottom) / density - 6f) <= 1f)
                    rows.zipWithNext().forEach { (a, b) -> check(kotlin.math.abs(b.top - a.bottom) / density <= 1f) }
                }
                geometry.put(JSONObject().put("provider", provider).put("theme", theme).put("large", large)
                    .put("fontScale", expectedScale).put("textLayoutsChecked", layouts.size)
                    .put("fieldGapDp", (field.top - displayRow.bottom) / density).put("buttonHeightDp", save.height / density))
            }
        }
        fun setLargeFont(value: Boolean) {
            hideKeyboard()
            val previous = activity
            val edit = current
            val draft = edit?.value
            ui {
                large = value
                activity!!.intent.putExtra("ownedSystemBarsFontScale", if (value) 1.4f else 1f)
                activity!!.recreate()
            }
            await("Font configuration recreation missing") {
                activity !== previous && tag("node_config_save") != null &&
                    kotlin.math.abs(activity!!.resources.configuration.fontScale - if (value) 1.4f else 1f) < .01f
            }
            frames()
            check(current === edit && edit?.value == draft && edit?.closed == false)
        }
        fun difference(a: Int, b: Int) = maxOf(
            kotlin.math.abs(android.graphics.Color.red(a) - android.graphics.Color.red(b)),
            kotlin.math.abs(android.graphics.Color.green(a) - android.graphics.Color.green(b)),
            kotlin.math.abs(android.graphics.Color.blue(a) - android.graphics.Color.blue(b)))
        fun verifyPixels(provider: String, label: String, edit: NodeEditSession) {
            hideKeyboard(); frames()
            val density = app.resources.displayMetrics.density
            var box = Rect.Zero
            var description = Rect.Zero
            ui {
                box = screenBounds(row(label))
                description = screenBounds(nodes().first { it.config.getOrElse(DescriptionBlock) { false } })
            }
            val name = "$provider-${theme.lowercase()}-$label"
            val before = capture("$name-before")
            val original = edit.value
            val down = SystemClock.uptimeMillis()
            fun send(action: Int) {
                val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, box.center.x, box.center.y, 0)
                event.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
                try { runner.sendPointerSync(event) } finally { event.recycle() }
            }
            try {
                val hintPixel = before.getPixel((description.left + 8 * density).toInt(), (description.top + 24 * density).toInt())
                val backdrop = before.getPixel((description.left + 8 * density).toInt(), (description.top - 4 * density).toInt())
                check(difference(hintPixel, backdrop) >= 2) { "Description background is indistinguishable: $provider $theme" }
                send(MotionEvent.ACTION_DOWN); frames(18)
                check(edit.value == original) { "Preference committed on press" }
                val pressed = capture("$name-pressed")
                fun delta(x: Float, y: Float) = difference(
                    before.getPixel((box.left + x * density).toInt(), (box.top + y * density).toInt()),
                    pressed.getPixel((box.left + x * density).toInt(), (box.top + y * density).toInt()))
                val inner = delta(14f, 10f)
                val corner = delta(1f, 1f)
                pressed.recycle()
                check(inner >= 3 && corner <= 2) { "Preference press contour $provider/$label/$theme: inner=$inner corner=$corner" }
                pixels.put(JSONObject().put("provider", provider).put("theme", theme).put("label", label)
                    .put("innerDelta", inner).put("cornerDelta", corner).put("descriptionDelta", difference(hintPixel, backdrop)))
            } finally { send(MotionEvent.ACTION_CANCEL); before.recycle() }
            frames(); check(edit.value == original) { "Cancelled touch changed draft" }
            capture("$name-cancelled").recycle()
        }
        fun panelMotion(provider: String, change: () -> Unit) {
            val frames = JSONArray()
            val done = CountDownLatch(1)
            var failure: Throwable? = null
            ui {
                val choreographer = Choreographer.getInstance()
                var count = 0
                choreographer.postFrameCallback(object : Choreographer.FrameCallback {
                    override fun doFrame(time: Long) {
                        try {
                            val panel = requireNotNull(tag("reference_panel_content"))
                            frames.put(JSONObject().put("timeNanos", time).put("height", panel.boundsInWindow.height))
                            if (count++ == 0) change()
                            if (count >= 60) done.countDown() else choreographer.postFrameCallback(this)
                        } catch (error: Throwable) { failure = error; done.countDown() }
                    }
                })
            }
            check(done.await(4, TimeUnit.SECONDS)) { "Panel animation did not finish" }; failure?.let { throw it }
            val heights = (0 until frames.length()).map { frames.getJSONObject(it).getDouble("height") }
            check(kotlin.math.abs(heights.last() - heights.first()) > 20 * app.resources.displayMetrics.density)
            check(heights.any { it > minOf(heights.first(), heights.last()) + 2 && it < maxOf(heights.first(), heights.last()) - 2 })
            motion.put(JSONObject().put("provider", provider).put("frames", frames))
        }
        fun verifyAdaptive(provider: String, edit: NodeEditSession) {
            val original = edit.value
            val old = activity
            ui { activity!!.requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
            await("Landscape recreation missing") { activity !== old && activity!!.resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE && tag("node_config_save") != null }
            frames(); check(edit.value == original && current === edit && !edit.closed)
            // The source values survive real Activity recreation, including the same node draft.
            ui { check(input().config[SemanticsActions.OnClick].action!!.invoke()) }; frames(12)
            var root: android.view.View? = null
            ui {
                root = roots().last { it.hasWindowFocus() }
                val imm = app.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
                imm.showSoftInput(root!!.findFocus(), android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
            }
            await("Docked IME missing") {
                val insets = androidx.core.view.ViewCompat.getRootWindowInsets(root!!)
                insets?.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime()) == true &&
                    insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.ime()).bottom >= 100 * app.resources.displayMetrics.density
            }; frames()
            ui {
                val density = app.resources.displayMetrics.density
                val ime = androidx.core.view.ViewCompat.getRootWindowInsets(root!!)!!.getInsets(androidx.core.view.WindowInsetsCompat.Type.ime()).bottom
                val visible = android.graphics.Rect(); root!!.getWindowVisibleDisplayFrame(visible)
                for (tag in listOf("node_config_save", "node_config_cancel")) {
                    val node = requireNotNull(tag(tag)); val bounds = screenBounds(node)
                    check(bounds.height >= node.size.height - 1 && bounds.height >= 39 * density && bounds.bottom <= visible.bottom + 1) {
                        "Clipped IME action $provider $tag: $bounds / $visible"
                    }
                }
                check(input().boundsInWindow.height >= 40 * density) { "IME hides editable field" }
                geometry.put(JSONObject().put("provider", provider).put("landscape", true).put("imeBottomPx", ime).put("visibleHeightPx", visible.height()))
            }
            capture("$provider-landscape-ime").recycle(); hideKeyboard()
            val wide = activity
            ui { activity!!.requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT }
            await("Portrait recreation missing") { activity !== wide && activity!!.resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_PORTRAIT && tag("node_config_save") != null }
            frames(); check(edit.value == original && current === edit && !edit.closed)
            checks.put("$provider:rotation_same_draft_landscape_docked_ime_readable_actions")
        }
        fun close(edit: NodeEditSession) {
            clickTag("node_config_cancel"); await("cancelled form retained") { current == null }
            check(edit.closed); frames()
        }
        try {
            val rule = RuleDefinition(id = id, name = "系统栏配置验证", enabled = false, automatic = true,
                hook = null, triggers = emptyList(), actions = emptyList())
            repo.save(rule)
            val parent = repo.edits.open(id, rule, true)
            runBlocking { parent.declineRecovery() }
            repo.runtime.value = EditorUiChecks.FakeRuntime(repo).apply { protocol = SystemBars.MIN_RUNTIME_VERSION }
            activity = runner.startActivitySync(Intent(app, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra("ownedSystemBarsFontScale", 1f)) as MainActivity
            render = { activity!!.setContent {
                HukoriAppTheme(parseThemeModeOrDefault(theme)) {
                    val nav = rememberNavBackStack<Route>(Route.Editor(id, false))
                    NavDisplay(nav, onBack = {}) { entry<Route.Editor> {
                        Scaffold { Text("系统栏配置验证"); NodeConfigurationSheet(vm, current) { current = null } }
                    } }
                }
            } }
            ui { render!!.invoke() }
            await("Owned activity is not visible") { activity!!.hasWindowFocus() &&
                (app.getSystemService(android.content.Context.POWER_SERVICE) as android.os.PowerManager).isInteractive }
            for (definition in SystemBars.definitions) {
                val provider = definition.script!!.provider
                val fragment = NodeFragment(definition.kind, node = definition.script!!.copy(id = UUID.randomUUID().toString(), outputKey = "kept", continueOnError = true))
                check(nodePresentation(fragment, null) == NodePresentation.SHEET)
                val before = parent.working.value
                val edit = repo.edits.beginNode(id, fragment, InsertionTarget(definition.kind))
                ui { current = edit; theme = "LIGHT"; large = false }
                await("missing $provider") { tag("node_config_save") != null }; frames()
                clickText("显示屏"); clickText("手机主屏 / 0")
                editText("12")
                if (provider in SystemBars.hideActions) {
                    for (label in listOf("键盘显示时继续隐藏", "锁屏时继续隐藏", "通知面板展开时继续隐藏")) clickText(label)
                    if (provider == SystemBars.STATUS_HIDE) { clickText("摄像头区域"); clickText("延伸到摄像头区域") }
                }
                ui { edit.validate() }
                for (mode in listOf("LIGHT", "DARK", "MONET_LIGHT", "MONET_DARK")) {
                    ui { theme = mode }; frames()
                    verifyGeometry(provider)
                    capture("$provider-${mode.lowercase()}").recycle()
                    verifyPixels(provider, "显示屏", edit)
                    if (provider in SystemBars.hideActions) verifyPixels(provider, "键盘显示时继续隐藏", edit)
                }
                setLargeFont(true)
                for (mode in listOf("LIGHT", "DARK", "MONET_LIGHT", "MONET_DARK")) {
                    ui { theme = mode }; frames(); verifyGeometry(provider)
                    capture("$provider-large-${mode.lowercase()}").recycle()
                }
                // Close input tools with a live selection, then cancel the node itself.
                ui { check(input().config[SemanticsActions.SetSelection].action!!.invoke(0, 2, false)) }
                hideKeyboard()
                clickTag("input_tools_显示屏 ID")
                await("input tools missing") { tag("reference_tools_dialog") != null }
                hideKeyboard()
                panelMotion(provider) { tag("input_context")!!.config[SemanticsActions.OnClick].action!!.invoke() }
                panelMotion(provider) { tag("reference_tools_back")!!.config[SemanticsActions.OnClick].action!!.invoke() }
                runner.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK); frames()
                await("input tools retained") { tag("reference_tools_dialog") == null }
                setLargeFont(false); verifyAdaptive(provider, edit)
                editText("{display}")
                var stale: ((AnnotatedString) -> Boolean)? = null
                ui { check(input().config[SemanticsActions.SetSelection].action!!.invoke(0, 9, false)); stale = input().config[SemanticsActions.SetText].action }
                close(edit)
                ui { stale?.invoke(AnnotatedString("99")) }; frames(4)
                check(parent.working.value == before)
                checks.put("$provider:four_themes_large_geometry_dropdown_selection_tool_cancel_stale_callback")

                val save = repo.edits.beginNode(id, fragment, InsertionTarget(definition.kind))
                ui { current = save; large = false }; await("save form missing") { tag("node_config_save") != null }; frames()
                editText("5"); clickTag("node_config_save"); await("save form retained") { current == null }; frames()
                val saved = (parent.working.value.actions + parent.working.value.conditions).single { it.provider == provider }
                check(saved.configuration["displayId"] == JsonPrimitive("5") && saved.outputKey == "kept" && saved.continueOnError)
                check(repo.getRule(id).actions.isEmpty() && repo.getRule(id).conditions.isEmpty())
                val existing = repo.edits.beginNode(id, NodeFragment(definition.kind, node = saved))
                val existingBefore = parent.working.value
                ui { current = existing }; await("existing form missing") { tag("node_config_save") != null }; frames()
                editText("6"); close(existing); check(parent.working.value == existingBefore)
                checks.put("$provider:confirm_once_parent_draft_only_existing_cancel")
                runner.sendStatus(0, Bundle().apply { putString("form", definition.id) })
            }
            // Component instances share the same node fields and saved boundary.
            for (definition in SystemBars.definitions) {
                val ref = CapabilityRef(definition.id, definition.version)
                val fragment = NodeFragment(definition.kind, node = ScriptNode(component = ref))
                val before = parent.working.value
                val edit = repo.edits.beginNode(id, fragment, InsertionTarget(definition.kind))
                ui { current = edit }; await("component form missing") { tag("reference_input_显示屏 ID") != null }; frames()
                check(nodePresentation(fragment, definition) == NodePresentation.SHEET)
                editText("8"); close(edit); check(parent.working.value == before)
                checks.put("${definition.id}:component_cancel")
            }
            runBlocking { parent.discard() }
            File(dir, "result.json").writeText(JSONObject().put("checks", checks).put("geometry", geometry).put("pixels", pixels).put("motion", motion).put("failed", 0)
                .put("scope", "owned disabled drafts and ordinary app windows only; no system bar execution").toString(2))
            runner.finish(Activity.RESULT_OK, Bundle().apply { putString("stream", "HUKORI_SYSTEM_BAR_UI passed=${checks.length()} failed=0"); putString("artifacts", dir.path) })
        } catch (failure: Throwable) {
            runCatching { capture("failure").recycle() }
            File(dir, "result.json").writeText(JSONObject().put("checks", checks).put("geometry", geometry).put("pixels", pixels).put("motion", motion).put("failed", 1).put("error", failure.stackTraceToString()).toString(2))
            runner.finish(Activity.RESULT_CANCELED, Bundle().apply { putString("stack", failure.stackTraceToString()); putString("artifacts", dir.path) })
        } finally {
            app.unregisterActivityLifecycleCallbacks(life)
            current?.let { runCatching { runBlocking { it.discard() } } }
            repo.runtime.value = null; ui { activity?.finish() }; repo.delete(id)
        }
    }
}
