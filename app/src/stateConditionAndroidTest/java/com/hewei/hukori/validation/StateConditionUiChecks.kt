package com.hewei.hukori.validation

import android.app.Activity
import android.app.Application
import android.app.Instrumentation
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.os.Bundle
import android.os.SystemClock
import android.view.*
import android.view.inspector.WindowInspector
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.AlignmentLine
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.core.view.ViewCompat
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

/** Real product forms and drafts, fake runtime. No condition execution or device-state query. */
object StateConditionUiChecks {
    const val PACKAGE = "com.hewei.hukori.stateui.editorcheck"
    @JvmStatic fun run(runner: Instrumentation, part: String) {
        check(runner.targetContext.packageName == PACKAGE)
        Fixture(runner, part).run()
    }
    private data class Located(val root: View, val node: SemanticsNode)
    private class Fixture(val runner: Instrumentation, val part: String) {
        val app = runner.targetContext.applicationContext as HukoriApplication
        val repo = app.repository
        val vm = HukoriViewModel(app)
        val dir = File(app.getExternalFilesDir(null), "state-ui-$part-${System.currentTimeMillis()}").apply { mkdirs() }
        val checks = JSONArray()
        val windowClosures = JSONArray()
        val rule = RuleDefinition(id = "state-ui-${UUID.randomUUID()}", name = "状态条件界面验证", enabled = false,
            automatic = true, hook = null, actions = emptyList())
        lateinit var parent: CommandEditSession
        var activity: MainActivity? = null
        var edit by mutableStateOf<NodeEditSession?>(null)
        var picker by mutableStateOf<String?>(null)
        var appearance by mutableStateOf(AppearancePreferences())
        var scale = 1f
        var rendering = false
        var lastCase = "startup"
        var layoutContent by mutableStateOf<(@Composable () -> Unit)?>(null)
        val definitions = StateConditions.definitions + ConnectivityCapabilities.definitions.filter { it.script?.provider == ConnectivityCapabilities.WIFI_CONNECTION }
        val life = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(value: Activity) {
                if (value is MainActivity && value !== activity) { activity = value; if (rendering) render() }
            }
            override fun onActivityCreated(value: Activity, state: Bundle?) {}
            override fun onActivityStarted(value: Activity) {}
            override fun onActivityPaused(value: Activity) {}
            override fun onActivityStopped(value: Activity) {}
            override fun onActivitySaveInstanceState(value: Activity, state: Bundle) {}
            override fun onActivityDestroyed(value: Activity) {}
        }
        fun ui(block: () -> Unit) {
            var error: Throwable? = null
            runner.runOnMainSync { try { block() } catch (t: Throwable) { error = t } }
            error?.let { throw it }
        }
        fun frames(count: Int = 24, sample: (() -> Unit)? = null) {
            val done = CountDownLatch(1)
            var error: Throwable? = null
            var scheduled: Choreographer.FrameCallback? = null
            ui {
                var remaining = count
                val callback = object : Choreographer.FrameCallback {
                    override fun doFrame(time: Long) {
                        try { sample?.invoke() } catch (t: Throwable) { error = t; done.countDown(); return }
                        if (--remaining <= 0) done.countDown() else Choreographer.getInstance().postFrameCallback(this)
                    }
                }
                scheduled = callback
                Choreographer.getInstance().postFrameCallback(callback)
            }
            try { check(done.await(15, TimeUnit.SECONDS)) { "Frames timed out: $lastCase" } }
            finally { ui { scheduled?.let { Choreographer.getInstance().removeFrameCallback(it) } } }
            error?.let { throw it }; runner.waitForIdleSync()
        }
        fun await(message: String, predicate: () -> Boolean) {
            repeat(30) { var ready = false; ui { ready = predicate() }; if (ready) return; frames(6) }
            error("$message ($lastCase)")
        }
        fun nodes(): List<Located> {
            fun owner(view: View): SemanticsOwner? {
                if (view.javaClass.name == "androidx.compose.ui.platform.AndroidComposeView")
                    return view.javaClass.getMethod("getSemanticsOwner").invoke(view) as SemanticsOwner
                if (view is ViewGroup) repeat(view.childCount) { owner(view.getChildAt(it))?.let { return it } }
                return null
            }
            return WindowInspector.getGlobalWindowViews().filter { it.isShown }.flatMap { root ->
                // Each modal is a separate owned window; the hidden Activity flag alone
                // does not keep it awake. This ends with the fixture's windows.
                root.keepScreenOn = true
                owner(root)?.getAllSemanticsNodes(false).orEmpty()
                    .filter { node -> generateSequence(node.parent) { it.parent }.none { it.config.isClearingSemantics } }
                    .map { Located(root, it) }
            }
        }
        fun tag(value: String) = requireNotNull(nodes().lastOrNull { it.node.config.getOrElse(SemanticsProperties.TestTag) { "" } == value }) { "Missing tag: $value / $lastCase" }
        fun text(value: String) = requireNotNull(nodes().lastOrNull { it.node.config.getOrElse(SemanticsProperties.Text) { emptyList() }.any { it.text == value } }) { "Missing text: $value / $lastCase" }
        fun action(value: String): Located {
            val found = text(value)
            return found.copy(node = generateSequence(found.node) { it.parent }.first { it.config.contains(SemanticsActions.OnClick) })
        }
        fun icon(description: String): Located {
            val found = nodes().last { it.node.config.getOrElse(SemanticsProperties.ContentDescription) { emptyList() }.contains(description) }
            return found.copy(node = generateSequence(found.node) { it.parent }.first { it.config.contains(SemanticsActions.OnClick) })
        }
        fun fields() = nodes().filter { it.node.config.contains(SemanticsActions.SetText) }
        fun field(label: String): Located {
            val match = nodes().lastOrNull { it.node.config.getOrElse(SemanticsProperties.TestTag) { "" } == "reference_input_$label" }
            if (match != null) return fields().last { item -> generateSequence(item.node) { it.parent }.any { it.id == match.node.id } }
            val labelNode = text(label)
            return fields().filter { it.root === labelNode.root }.minBy {
                val dx = it.node.positionInWindow.x - labelNode.node.positionInWindow.x
                val dy = it.node.positionInWindow.y - labelNode.node.positionInWindow.y
                dx * dx + dy * dy
            }
        }
        fun reveal(find: () -> Located) {
            repeat(3) {
                var scrolled = false
                ui {
                    val target = find().node
                    val scroll = generateSequence(target.parent) { it.parent }.firstOrNull { it.config.contains(SemanticsActions.ScrollBy) }
                    if (scroll != null) {
                        val viewport = scroll.boundsInWindow
                        // Query the full coordinate chain. positionInWindow can use Compose's
                        // cached rect-list offset while a modal/IME is being relaid out.
                        val raw = target.layoutInfo.coordinates.boundsInWindow(clipBounds = false)
                        val top = raw.top
                        val bottom = raw.bottom
                        val delta = if (bottom > viewport.bottom) bottom - viewport.bottom else if (top < viewport.top) top - viewport.top else 0f
                        if (abs(delta) > 1) {
                            check(scroll.config[SemanticsActions.ScrollBy].action!!.invoke(0f, delta))
                            scrolled = true
                        }
                    }
                }
                if (!scrolled) return
                frames(48)
            }
        }
        /** Screenshot baselines must not sample the enclosing Window's entrance translation. */
        fun settlePressTarget(name: String, find: () -> Located) {
            val done = CountDownLatch(1)
            val samples = JSONArray()
            var failure: Throwable? = null
            var callback: Choreographer.FrameCallback? = null
            var stable = 0
            var anchor: FloatArray? = null
            var root: View? = null
            ui {
                val observer = object : Choreographer.FrameCallback {
                    override fun doFrame(time: Long) {
                        try {
                            val target = find()
                            check(target.root.isAttachedToWindow) { "Press target detached: $name" }
                            val bounds = target.node.layoutInfo.coordinates.boundsInWindow(clipBounds = false)
                            val screen = IntArray(2).also { target.root.getLocationOnScreen(it) }
                            val window = IntArray(2).also { target.root.getLocationInWindow(it) }
                            val rect = floatArrayOf(bounds.left + screen[0] - window[0],
                                bounds.top + screen[1] - window[1], bounds.right + screen[0] - window[0],
                                bounds.bottom + screen[1] - window[1])
                            val previous = anchor
                            if (target.root === root && previous != null &&
                                rect.indices.all { abs(rect[it] - previous[it]) < .01f }) stable++
                            else { root = target.root; anchor = rect; stable = 1 }
                            samples.put(JSONObject().put("frameNs", time).put("rect", JSONArray(rect.toList()))
                                .put("stableFrames", stable))
                            if (stable >= 8) { done.countDown(); return }
                            check(samples.length() < 240) { "Press geometry did not settle: $name" }
                            Choreographer.getInstance().postFrameCallback(this)
                        } catch (error: Throwable) { failure = error; done.countDown() }
                    }
                }
                callback = observer
                Choreographer.getInstance().postFrameCallback(observer)
            }
            try {
                check(done.await(5, TimeUnit.SECONDS)) { "Press geometry timed out: $name" }
                failure?.let { throw it }
            } finally {
                ui { callback?.let { Choreographer.getInstance().removeFrameCallback(it) }; root = null }
                File(dir, "$name-settle.json").writeText(JSONObject().put("stableFrames", stable)
                    .put("requiredStableFrames", 8).put("tolerancePx", .01).put("samples", samples).toString(2))
            }
            runner.waitForIdleSync()
        }
        fun touch(find: () -> Located, cancel: Boolean = false, pressName: String? = null, slideOut: Boolean = false) {
            reveal(find)
            pressName?.let {
                settlePressTarget(it, find)
                capture("$it-stable-reference")
                frames(8)
            }
            var x = 0f; var y = 0f
            ui {
                val target = find()
                check(target.node.boundsInWindow.height > 8) { "Target clipped $lastCase" }
                val screen = IntArray(2).also { target.root.getLocationOnScreen(it) }
                val window = IntArray(2).also { target.root.getLocationInWindow(it) }
                val center = target.node.boundsInWindow.center
                x = center.x + screen[0] - window[0]; y = center.y + screen[1] - window[1]
            }
            pressName?.let { name ->
                ui {
                    val target = find(); val b = target.node.boundsInWindow
                    val screen = IntArray(2).also { target.root.getLocationOnScreen(it) }
                    val window = IntArray(2).also { target.root.getLocationInWindow(it) }
                    File(dir, "$name-target.json").writeText(JSONObject().put("left", b.left + screen[0] - window[0])
                        .put("top", b.top + screen[1] - window[1]).put("right", b.right + screen[0] - window[0])
                        .put("bottom", b.bottom + screen[1] - window[1]).put("density", target.root.resources.displayMetrics.density).toString(2))
                }
                capture("$name-before")
            }
            val down = SystemClock.uptimeMillis()
            fun send(action: Int) {
                val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0)
                event.source = InputDevice.SOURCE_TOUCHSCREEN
                try { check(runner.uiAutomation.injectInputEvent(event, true)) } finally { event.recycle() }
            }
            send(MotionEvent.ACTION_DOWN); frames(if (pressName == null) 8 else 30)
            pressName?.let { capture("$it-down") }
            if (slideOut) {
                val startX = x
                repeat(8) { step ->
                    x = startX + (4f - startX) * (step + 1) / 8f
                    send(MotionEvent.ACTION_MOVE); frames(1)
                }
            }
            send(if (cancel) MotionEvent.ACTION_CANCEL else MotionEvent.ACTION_UP); frames()
            pressName?.let { capture("$it-after") }
        }
        fun click(value: String) = touch({ tag(value) })
        fun clickText(value: String) = touch({ action(value) })
        /** A disappearing modal still intercepts touches until its actual Window is removed. */
        fun closeWindow(value: String) {
            lateinit var root: View
            val detached = CountDownLatch(1)
            var detachedAt = 0L
            val listener = object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(view: View) = Unit
                override fun onViewDetachedFromWindow(view: View) {
                    detachedAt = SystemClock.uptimeMillis()
                    detached.countDown()
                }
            }
            ui {
                root = tag(value).root
                check(root.isAttachedToWindow) { "Closing window already detached: $value" }
                root.addOnAttachStateChangeListener(listener)
            }
            val started = SystemClock.uptimeMillis()
            try {
                click(value)
                var attachedAfterTouch = false
                ui { attachedAfterTouch = root.isAttachedToWindow }
                check(detached.await(5, TimeUnit.SECONDS)) { "Window did not detach after $value / $lastCase" }
                ui { check(!root.isAttachedToWindow) }
                windowClosures.put(JSONObject().put("control", value).put("case", lastCase)
                    .put("attachedAfterTouch", attachedAfterTouch).put("elapsedMs", detachedAt - started)
                    .put("event", "onViewDetachedFromWindow"))
                runner.waitForIdleSync()
            } finally {
                ui { root.removeOnAttachStateChangeListener(listener) }
            }
        }
        fun set(label: String, value: String) {
            ui { check(field(label).node.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(value))) }; frames()
        }
        fun textCount(value: String): Int = nodes().count { item -> item.node.config.getOrElse(SemanticsProperties.Text) { emptyList() }.any { it.text == value } }
        fun verifySingleError(session: NodeEditSession) {
            val expected = requireNotNull(stateConditionValidationMessage(session.value, session.value.component?.let(repo::cachedCapability)))
            ui { check(textCount(expected) == 1) { "Expected one input error: $expected / ${textCount(expected)}" } }
        }
        fun back() { runner.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK); frames() }
        fun outside() {
            var x = 0f; var y = 0f
            ui {
                val dialog = tag("node_configuration_dialog")
                val screen = IntArray(2).also { dialog.root.getLocationOnScreen(it) }
                val window = IntArray(2).also { dialog.root.getLocationInWindow(it) }
                x = dialog.node.boundsInWindow.center.x + screen[0] - window[0]
                y = maxOf(40f, dialog.node.boundsInWindow.top / 2) + screen[1] - window[1]
            }
            val down = SystemClock.uptimeMillis()
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0)
                event.source = InputDevice.SOURCE_TOUCHSCREEN
                try { check(runner.uiAutomation.injectInputEvent(event, true)) } finally { event.recycle() }
            }; frames()
        }
        fun capture(name: String) {
            val bitmap = requireNotNull(runner.uiAutomation.takeScreenshot())
            try { File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) } }
            finally { bitmap.recycle() }
            ui { File(dir, "$name.txt").writeText(nodes().joinToString("\n") { "${it.node.id} ${it.node.boundsInWindow} ${it.node.size} ${it.node.config}" }) }
        }
        fun record(id: String, extra: JSONObject = JSONObject()) {
            checks.put(extra.put("id", id)); File(dir, "progress.json").writeText(checks.toString(2))
            runner.sendStatus(0, Bundle().apply { putString("stream", "STATE_UI $id\n") })
        }
        fun render() {
            activity!!.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            activity!!.setShowWhenLocked(true); activity!!.setTurnScreenOn(true)
            activity!!.setContent {
                HukoriAppTheme(parseThemeModeOrDefault(appearance.themeMode), appearance = appearance) {
                    CompositionLocalProvider(LocalOpenApplicationPicker provides { picker = it }) {
                        val current = edit
                        val layout = layoutContent
                        if (layout != null) layout()
                        else if (picker != null) ApplicationPickerPage(vm, picker!!, back = { picker = null })
                        else if (current != null && nodePresentation(current.value, current.value.component?.let(repo::cachedCapability)) == NodePresentation.PAGE)
                            NodeConfigurationPage(vm, current, back = { edit = null }, saved = { edit = null }, open = {})
                        else HukoriPopupScaffold { Box(Modifier.fillMaxSize()) }
                        NodeConfigurationSheet(vm, current?.takeIf { nodePresentation(it.value, it.value.component?.let(repo::cachedCapability)) == NodePresentation.SHEET }, visible = picker == null) { edit = null }
                    }
                }
            }
        }
        fun configure(theme: String = "LIGHT", font: Float = 1f, style: UiAppearance = UiAppearance.GLASS) {
            check(edit == null)
            if (abs(activity!!.resources.configuration.fontScale - font) > .01f) {
                val old = activity
                ui { activity!!.intent.putExtra("ownedStateFontScale", font); activity!!.recreate() }
                await("Activity font override absent") { activity !== old && abs(activity!!.resources.configuration.fontScale - font) < .01f }
            }
            scale = font; ui { appearance = AppearancePreferences(themeMode = theme, uiAppearance = style) }; frames()
        }
        fun open(provider: String, values: Map<String, String> = emptyMap(), component: Boolean = false): NodeEditSession {
            lastCase = provider
            val def = definitions.single { it.script?.provider == provider }
            val defaults = if (provider == StateConditions.APP) mapOf("packageName" to PACKAGE) else emptyMap()
            val config = (defaults + values).mapValues { JsonPrimitive(it.value) }
            val fragment = NodeFragment(CapabilityKind.CONDITION, node = if (component) ScriptNode(component = CapabilityRef(def.id, def.version, config))
                else requireNotNull(def.script).copy(id = UUID.randomUUID().toString(), configuration = config))
            val session = repo.edits.beginNode(rule.id, fragment, InsertionTarget(CapabilityKind.CONDITION))
            ui { edit = session }; frames(36)
            await("Node not visible") { nodes().any { it.node.config.getOrElse(SemanticsProperties.TestTag) { "" } == "node_config_save" } }
            return session
        }
        fun cancel() {
            var sheet = false; ui { sheet = nodes().any { it.node.config.getOrElse(SemanticsProperties.TestTag) { "" } == "node_config_cancel" } }
            if (sheet) click("node_config_cancel") else touch({ icon("返回") })
            await("Cancel failed") { edit == null }; frames()
        }
        fun save() { click("node_config_save"); await("Save failed") { edit == null }; frames() }
        fun inspect(id: String) {
            lastCase = id
            val geometry = JSONArray()
            ui {
                val save = tag("node_config_save")
                check(save.node.boundsInWindow.height >= save.node.size.height - 1) { "Save clipped $id" }
                val layouts = mutableListOf<TextLayoutResult>()
                nodes().filter { it.root === save.root }.forEach { it.node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(layouts) }
                check(layouts.isNotEmpty() && layouts.all { abs(it.layoutInput.density.fontScale - scale) < .01f }) { "Actual font differs $id: ${layouts.map { it.layoutInput.density.fontScale }}" }
                nodes().filter { it.root === save.root }.forEach {
                    if (it.node.config.contains(PreferenceContourKey) || it.node.config.contains(FormGeometryKey)) {
                        val b = it.node.boundsInWindow
                        geometry.put(JSONObject().put("kind", it.node.config.getOrElse(FormGeometryKey) { it.node.config.getOrElse(PreferenceContourKey) { "" } })
                            .put("x", b.left).put("y", b.top).put("width", b.width).put("height", b.height))
                    }
                }
            }
            capture(id)
            record(id, JSONObject().put("fontScale", scale).put("theme", appearance.themeMode).put("appearance", appearance.uiAppearance.name).put("geometry", geometry))
        }
        fun matrix(smoke: Boolean = false) {
            check(definitions.size == 9)
            for (style in if (smoke) listOf(UiAppearance.GLASS) else UiAppearance.entries) for (font in if (smoke) listOf(1f) else listOf(1f, 1.4f)) for (theme in if (smoke) listOf("LIGHT") else listOf("LIGHT", "DARK", "MONET_LIGHT", "MONET_DARK")) {
                configure(theme, font, style)
                for (definition in definitions) {
                    val before = parent.working.value
                    val session = open(definition.script!!.provider)
                    inspect("${definition.script!!.provider}-$theme-$font-${style.name}")
                    cancel(); check(session.closed && parent.working.value == before)
                }
            }
        }
        fun variants() {
            for (style in UiAppearance.entries) for (font in listOf(1f, 1.4f)) for (theme in listOf("LIGHT", "DARK", "MONET_LIGHT", "MONET_DARK")) {
                configure(theme, font, style)
                val suffix = "$theme-$font-${style.name}"
                for (mode in listOf("DATE", "RANGE")) {
                    val calendar = open(StateConditions.CALENDAR, mapOf("mode" to mode))
                    inspect("calendar-$mode-$suffix")
                    if (mode == "DATE") set("日期（YYYY-MM-DD）", "2026-02-30")
                    else {
                        set("起始日期（YYYY-MM-DD）", "2026-12-31")
                        set("结束日期（YYYY-MM-DD）", "2026-01-01")
                    }
                    click("node_config_save"); verifySingleError(calendar)
                    capture("calendar-error-$mode-$suffix")
                    val error = requireNotNull(stateConditionValidationMessage(calendar.value, null))
                    if (mode == "DATE") set("日期（YYYY-MM-DD）", "2028-02-29")
                    else set("结束日期（YYYY-MM-DD）", "2027-01-01")
                    ui { check(textCount(error) == 0) }; cancel()
                }
                for (component in listOf(false, true)) {
                    val battery = open(StateConditions.BATTERY_LEVEL, component = component)
                    set("电量阈值（0–100）", "101"); click("node_config_save"); verifySingleError(battery)
                    capture("battery-error-$component-$suffix")
                    val error = requireNotNull(stateConditionValidationMessage(battery.value, battery.value.component?.let(repo::cachedCapability)))
                    set("电量阈值（0–100）", "50"); ui { check(textCount(error) == 0) }; cancel()
                    record("battery-error-recovery-$component-$suffix")
                }
                val time = open(StateConditions.TIME_RANGE)
                click("time_open_start")
                capture("time-wheel-$suffix")
                touch({ action("设置方式") }, cancel = true, pressName = "time-child-row-$suffix")
                clickText("设置方式"); clickText("输入")
                set("小时（0–23）", "23"); set("分钟（0–59）", "59")
                capture("time-input-$suffix")
                closeWindow("time_cancel_start"); check(time.value.node!!.configuration["start"] == null)
                cancel(); check(parent.working.value.conditions.isEmpty())
                record("calendar-modes-and-time-child-$suffix")
            }
        }
        fun interactions() {
            configure()
            for (definition in definitions) {
                val before = parent.working.value
                val session = open(definition.script!!.provider)
                save(); check(session.closed && parent.working.value.conditions.size == before.conditions.size + 1)
                check(repo.getRule(rule.id).conditions.isEmpty())
                ui { parent.transform { before } }
                record("confirm-once-parent-unpublished-${definition.script!!.provider}")
            }
            val duplicate = open(StateConditions.BATTERY_LEVEL)
            ui {
                val confirm = tag("node_config_save").node.config[SemanticsActions.OnClick].action!!
                check(confirm()); confirm()
            }
            await("Duplicate confirmation did not close") { edit == null }
            check(duplicate.closed && parent.working.value.conditions.size == 1 && repo.getRule(rule.id).conditions.isEmpty())
            ui { parent.transform { it.copy(conditions = emptyList()) } }
            record("duplicate-confirm-parent-only")
            for (definition in StateConditions.definitions) {
                val before = parent.working.value
                open(definition.script!!.provider, component = true); inspect("component-${definition.script!!.provider}"); cancel()
                check(parent.working.value == before)
            }
            for (provider in listOf(StateConditions.CHARGING, StateConditions.CALL, StateConditions.IME, StateConditions.SCREEN_ON)) {
                val session = open(provider)
                clickText("状态是否满足"); clickText("否")
                check(session.value.node!!.configuration["state"] == JsonPrimitive("OFF"))
                clickText("状态是否满足"); clickText("是")
                check(session.value.node!!.configuration["state"] == JsonPrimitive("ON"))
                back(); await("Back did not cancel") { edit == null }
                check(parent.working.value.conditions.isEmpty()); record("boolean-dropdown-back-$provider")
            }
            val existingDraft = open(StateConditions.BATTERY_LEVEL)
            set("电量阈值（0–100）", "25"); save()
            val saved = parent.working.value.conditions.single()
            val reedit = repo.edits.beginNode(rule.id, NodeFragment(CapabilityKind.CONDITION, node = saved))
            ui { edit = reedit }; frames()
            set("电量阈值（0–100）", "75"); cancel()
            check(parent.working.value.conditions.single() == saved && existingDraft.closed)
            ui { parent.transform { it.copy(conditions = emptyList()) } }
            open(StateConditions.CHARGING); outside(); await("Outside dismissal failed") { edit == null }
            check(parent.working.value.conditions.isEmpty()); record("existing-edit-cancel-and-outside-dismissal")
            val time = open(StateConditions.TIME_RANGE)
            ui {
                val first = tag("time_open_start").node.boundsInWindow
                val last = tag("time_open_end").node.boundsInWindow
                check(abs(last.top - first.bottom) <= 1) { "Time row gap ${last.top-first.bottom}" }
            }
            touch({ tag("time_open_start") }, cancel = true, pressName = "time-row-press-cancel")
            check(time.value.node!!.configuration["start"] == null)
            touch({ tag("time_open_start") }, pressName = "time-row-slide-cancel", slideOut = true)
            check(time.value.node!!.configuration["start"] == null)
            ui { check(nodes().none { it.node.config.getOrElse(SemanticsProperties.TestTag) { "" } == "time_confirm_start" }) }
            record("time-row-slide-cancels-click")
            click("time_open_start"); clickText("设置方式"); clickText("输入")
            set("小时（0–23）", "99"); set("分钟（0–59）", "35")
            capture("time-invalid")
            ui { check(tag("time_confirm_start").node.config.contains(SemanticsProperties.Disabled)) }
            set("小时（0–23）", "22"); closeWindow("time_cancel_start")
            check(time.value.node!!.configuration["start"] == null)
            click("time_open_start"); clickText("设置方式"); clickText("输入")
            set("小时（0–23）", "22"); set("分钟（0–59）", "35"); closeWindow("time_confirm_start")
            check(time.value.node!!.configuration["start"] == JsonPrimitive("22:35"))
            cancel(); check(parent.working.value.conditions.isEmpty()); record("time-child-error-cancel-confirm-parent-cancel")
            val emptyWeek = open(StateConditions.CALENDAR, mapOf("weekdays" to ""))
            click("node_config_save"); check(edit === emptyWeek); capture("calendar-empty-weekdays"); verifySingleError(emptyWeek)
            clickText("星期"); clickText("周日"); back()
            save(); check(parent.working.value.conditions.single().configuration["weekdays"] == JsonPrimitive("7"))
            ui { parent.transform { it.copy(conditions = emptyList()) } }; record("calendar-empty-weekday-error-recovery")
            val calendar = open(StateConditions.CALENDAR)
            clickText("星期"); clickText("周六"); back()
            check(calendar.value.node!!.configuration["weekdays"].toString().contains("6"))
            clickText("判断方式"); clickText("指定日期")
            set("日期（YYYY-MM-DD）", "2026-02-30"); click("node_config_save"); check(edit === calendar); capture("calendar-invalid"); verifySingleError(calendar)
            set("日期（YYYY-MM-DD）", "2028-02-29"); ui { check(textCount("请输入有效日期（YYYY-MM-DD）") == 0) }
            val old = activity; ui { activity!!.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
            await("Rotation not delivered") { activity!!.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE }; frames(48)
            check(edit === calendar && calendar.value.node!!.configuration["date"] == JsonPrimitive("2028-02-29"))
            capture("calendar-rotated")
            ui { activity!!.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT }
            await("Portrait not restored") { activity!!.resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT }
            frames(48)
            await("Calendar form not restored") { nodes().any { it.node.config.getOrElse(SemanticsProperties.Text) { emptyList() }.any { it.text == "判断方式" } } }
            clickText("判断方式"); clickText("日期范围")
            set("起始日期（YYYY-MM-DD）", "2026-12-31"); set("结束日期（YYYY-MM-DD）", "2026-01-01")
            click("node_config_save"); check(edit === calendar); capture("calendar-range-invalid"); verifySingleError(calendar)
            set("结束日期（YYYY-MM-DD）", "2027-01-01"); ui { check(textCount("结束日期不能早于起始日期") == 0) }
            inspect("calendar-range-valid"); cancel(); record("calendar-weekday-date-range-rotation-errors", JSONObject().put("activityRecreated", old !== activity))
            val battery = open(StateConditions.BATTERY_LEVEL)
            for (comparison in listOf("LT", "LE", "EQ", "NE", "GE", "GT")) {
                clickText("比较"); clickText(SystemControls.label("compare", comparison))
                check(battery.value.node!!.configuration["compare"] == JsonPrimitive(comparison))
            }
            set("电量阈值（0–100）", "101"); click("node_config_save"); check(edit === battery); capture("battery-invalid"); verifySingleError(battery)
            set("电量阈值（0–100）", "0"); save(); ui { parent.transform { it.copy(conditions = emptyList()) } }; record("battery-six-comparisons-invalid-and-zero")
            val application = open(StateConditions.APP)
            clickText("选择应用"); await("Application picker absent") { picker != null }
            click("home_search_anchor")
            ui { check(fields().minBy { it.node.positionInWindow.y }.node.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("hukori-no-such-app-123456"))) }; frames(48)
            await("Search empty state absent") { nodes().any { it.node.config.getOrElse(SemanticsProperties.Text) { emptyList() }.any { it.text == "没有匹配的应用" } } }
            capture("application-search-empty")
            click("home_search_cancel")
            click("home_search_anchor")
            ui { check(fields().minBy { it.node.positionInWindow.y }.node.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("com.hewei.hukori.stateui.editorcheck.test"))) }; frames(48)
            await("Installed owned test row missing") { nodes().any { it.node.config.getOrElse(SemanticsProperties.Text) { emptyList() }.any { it.text == "com.hewei.hukori.stateui.editorcheck.test" } } }
            clickText("com.hewei.hukori.stateui.editorcheck.test")
            check(application.value.node!!.configuration["packageName"] == JsonPrimitive(PACKAGE))
            capture("application-list-selection-parent-unchanged")
            var retiredSearchInput: ((AnnotatedString) -> Boolean)? = null
            ui { retiredSearchInput = tag("home_search_query").node.config[SemanticsActions.SetText].action }
            click("home_search_cancel"); frames(48)
            // Deliver a retained editor callback after exit, like delayed IME cleanup.
            // The old search must neither reopen nor block the visible confirmation button.
            ui { requireNotNull(retiredSearchInput).invoke(AnnotatedString("late-search-cleanup")) }
            frames(24)
            ui { check(nodes().none { it.node.config.getOrElse(SemanticsProperties.TestTag) { "" } == "home_search_query" }) }
            capture("application-search-retired-input-ignored")
            click("sensor_application_save")
            await("Application picker did not return") { picker == null }
            record("application-search-late-input-confirmation")
            check(application.value.node!!.configuration["packageName"] == JsonPrimitive("com.hewei.hukori.stateui.editorcheck.test"))
            clickText("选择应用"); set("应用包名", "com.android.systemui"); back()
            clickText("继续编辑"); check(picker != null); back(); clickText("放弃修改")
            await("Discard did not leave picker") { picker == null }
            check(application.value.node!!.configuration["packageName"] == JsonPrimitive("com.hewei.hukori.stateui.editorcheck.test"))
            cancel(); check(parent.working.value.conditions.isEmpty()); record("application-child-confirm-discard-parent-cancel")
            val wifi = open(ConnectivityCapabilities.WIFI_CONNECTION)
            set("SSID（每行一条，留空不限）", "Hukori-Test-WiFi")
            set("BSSID（留空不限）", "02:00:00:00:00:01")
            capture("wifi-configured")
            save(); check(wifi.closed && parent.working.value.conditions.single().configuration["ssid"] == JsonPrimitive("Hukori-Test-WiFi"))
            check(repo.getRule(rule.id).conditions.isEmpty()); ui { parent.transform { it.copy(conditions = emptyList()) } }
            record("wifi-ssid-bssid-confirm-parent-unpublished")
        }
        fun motion() {
            for (theme in listOf("LIGHT", "DARK", "MONET_LIGHT", "MONET_DARK")) {
                configure(theme)
                val session = open(StateConditions.CALENDAR)
                val samples = JSONArray()
                var startHeight = 0f
                ui { startHeight = tag("node_configuration_sheet").node.boundsInWindow.height }
                clickText("判断方式")
                // Keep the pre-change sample and invoke the real menu callback without the
                // touch helper's settling wait. These are layout samples, not GPU timing.
                ui {
                    samples.put(JSONObject().put("ns", System.nanoTime()).put("height", startHeight))
                    check(action("日期范围").node.config[SemanticsActions.OnClick].action!!.invoke())
                }
                frames(80) {
                    val sheet = tag("node_configuration_sheet").node
                    samples.put(JSONObject().put("ns", System.nanoTime()).put("height", sheet.boundsInWindow.height))
                }
                var endHeight = 0f
                ui { endHeight = tag("node_configuration_sheet").node.boundsInWindow.height }
                check(abs(endHeight - startHeight) > 20) { "No calendar height change" }
                val heights = (0 until samples.length()).map { samples.getJSONObject(it).getDouble("height") }
                check(heights.any { it > minOf(startHeight, endHeight) + 2 && it < maxOf(startHeight, endHeight) - 2 }) { "No intermediate calendar frames" }
                File(dir, "calendar-motion-$theme.json").writeText(samples.toString(2))
                inspect("calendar-motion-$theme")
                // Two date inputs must retain the shared six-dp field spacing.
                ui {
                    val first = nodes().last { it.node.config.getOrElse(SemanticsProperties.TestTag) { "" } == "reference_input_起始日期（YYYY-MM-DD）" }
                    val second = nodes().last { it.node.config.getOrElse(SemanticsProperties.TestTag) { "" } == "reference_input_结束日期（YYYY-MM-DD）" }
                    captureEdges("calendar-$theme-field", first)
                    val modeGap = (first.node.boundsInWindow.top - action("判断方式").node.boundsInWindow.bottom) / first.root.resources.displayMetrics.density
                    check(abs(modeGap - 6f) < .6f) { "Mode to date field gap $modeGap" }
                    val gap = (second.node.boundsInWindow.top - first.node.boundsInWindow.bottom) / first.root.resources.displayMetrics.density
                    check(abs(gap - 6f) < .6f) { "Date field gap $gap" }
                    val hint = nodes().filter { it.root === second.root && it.node.config.getOrElse(DescriptionBlock) { false } && it.node.boundsInWindow.top >= second.node.boundsInWindow.bottom }.minBy { it.node.boundsInWindow.top }
                    val descriptionGap = (hint.node.boundsInWindow.top - second.node.boundsInWindow.bottom) / second.root.resources.displayMetrics.density
                    File(dir, "calendar-spacing-$theme.json").writeText(JSONObject().put("modeFieldGapDp", modeGap).put("fieldGapDp", gap).put("descriptionGapDp", descriptionGap).put("first", first.node.boundsInWindow.toString()).put("second", second.node.boundsInWindow.toString()).put("description", hint.node.boundsInWindow.toString()).toString(2))
                    check(abs(descriptionGap - 12f) < .6f) { "Description gap $descriptionGap" }
                }
                clickText("判断方式")
                val collapse = JSONArray()
                ui {
                    collapse.put(JSONObject().put("ns", System.nanoTime())
                        .put("height", tag("node_configuration_sheet").node.boundsInWindow.height))
                    check(action("指定星期").node.config[SemanticsActions.OnClick].action!!.invoke())
                }
                frames(80) {
                    val sample = JSONObject().put("ns", System.nanoTime())
                        .put("height", tag("node_configuration_sheet").node.boundsInWindow.height)
                    // The entering row may not own semantics on the first transition frame.
                    val week = nodes().lastOrNull { item -> item.node.config.getOrElse(SemanticsProperties.Text) { emptyList() }.any { it.text == "星期" } }
                    val row = week?.let { generateSequence(it.node) { node -> node.parent }.firstOrNull { node -> node.config.contains(SemanticsActions.OnClick) } }
                    sample.put("weekRowPresent", row != null)
                    if (row != null) sample.put("gapPx", row.boundsInWindow.top - action("判断方式").node.boundsInWindow.bottom)
                    collapse.put(sample)
                }
                File(dir, "calendar-collapse-$theme.json").writeText(collapse.toString(2))
                val collapsedHeight = collapse.getJSONObject(collapse.length() - 1).getDouble("height")
                check(abs(collapsedHeight - startHeight) <= 1) { "Calendar did not return to its original height" }
                val collapseHeights = (0 until collapse.length()).map { collapse.getJSONObject(it).getDouble("height") }
                check(collapseHeights.any { it > minOf(endHeight, startHeight) + 2 && it < maxOf(endHeight, startHeight) - 2 }) { "No intermediate calendar collapse frames" }
                capture("calendar-collapsed-$theme")
                ui {
                    val one = action("判断方式").node.boundsInWindow
                    val two = action("星期").node.boundsInWindow
                    check(abs(two.top-one.bottom) <= 1) { "Hidden date fields left spacing: ${two.top-one.bottom}px" }
                }
                touch({ action("判断方式") }, cancel = true, pressName = "calendar-row-$theme")
                check(session.value.node!!.configuration["mode"] == JsonPrimitive("WEEKDAYS"))
                val reversal = JSONArray()
                fun mode(value: String) { ui { val fragment = session.value; val node = requireNotNull(fragment.node); session.update(fragment.copy(node = node.copy(configuration = node.configuration + ("mode" to JsonPrimitive(value))))) } }
                mode("RANGE"); frames(5) { reversal.put(tag("node_configuration_sheet").node.boundsInWindow.height) }
                mode("WEEKDAYS"); frames(5) { reversal.put(tag("node_configuration_sheet").node.boundsInWindow.height) }
                mode("DATE"); frames(60) { reversal.put(tag("node_configuration_sheet").node.boundsInWindow.height) }
                ui { check(field("日期（YYYY-MM-DD）").node.size.height > 0) }
                File(dir, "calendar-reversal-$theme.json").writeText(reversal.toString(2))
                cancel(); record("calendar-motion-spacing-press-$theme")
            }
        }
        /** Read only the task's edge keys and public Compose layout diagnostics. */
        fun captureEdges(name: String, target: Located) {
            val keys = linkedMapOf<String, AlignmentLine>()
            val owner = Class.forName("com.hewei.hukori.ui.FormLayoutKt")
            for (side in listOf("firstEdges", "lastEdges")) {
                val field = owner.getDeclaredField(side).apply { isAccessible = true }
                (field.get(null) as Map<*, *>).forEach { (kind, line) -> keys["$side-$kind"] = line as AlignmentLine }
            }
            val rows = JSONArray()
            generateSequence(target.node.layoutInfo) { it.parentInfo }.take(30).forEach { layout ->
                val row = JSONObject().put("id", layout.semanticsId).put("width", layout.width).put("height", layout.height)
                    .put("position", layout.coordinates.positionInWindow().toString())
                val values = JSONObject()
                keys.forEach { (key, line) -> values.put(key, layout.coordinates[line]) }
                row.put("edges", values)
                val modifiers = JSONArray()
                layout.getModifierInfo().forEach { info ->
                    val edges = JSONObject()
                    keys.forEach { (key, line) -> edges.put(key, info.coordinates[line]) }
                    modifiers.put(JSONObject().put("modifier", info.modifier.toString()).put("edges", edges))
                }
                val children = JSONArray()
                val childGetter = layout.javaClass.methods.firstOrNull { it.name.startsWith("getChildren") && it.parameterCount == 0 }
                (childGetter?.invoke(layout) as? List<*>)?.forEach { value ->
                    val child = value as androidx.compose.ui.layout.LayoutInfo
                    val edges = JSONObject()
                    keys.forEach { (key, line) -> edges.put(key, child.coordinates[line]) }
                    children.put(JSONObject().put("id", child.semanticsId).put("height", child.height)
                        .put("placed", child.isPlaced).put("edges", edges).put("description", value.toString()))
                }
                rows.put(row.put("modifiers", modifiers).put("children", children))
            }
            File(dir, "$name-edges.json").writeText(rows.toString(2))
        }
        fun spacing() {
            for (theme in listOf("LIGHT", "DARK", "MONET_LIGHT", "MONET_DARK")) for (font in listOf(1f, 1.4f)) {
                configure(theme, font)
                var branch by mutableStateOf("ROW")
                var shown by mutableStateOf(true)
                ui {
                    layoutContent = {
                        CompositionLocalProvider(LocalFormWindow provides true) {
                            FormBlocks(Modifier.padding(top = 48.dp).padding(12.dp)) {
                                Box { FormFields { FormSwitchPreference("边界前项", false, {}) } }
                                HukoriReveal(shown, scene = HukoriDisclosureScene.DependentField, modifier = Modifier.testTag("spacing_reveal")) {
                                    HukoriFormSwap(branch) { mode ->
                                        Box(Modifier.graphicsLayer { translationX = 2f }) {
                                            when (mode) {
                                                "ROW" -> FormPreferences(outlined = false) { MultiChoice(mapOf("one" to "一"), setOf("one"), "边界中项") {} }
                                                "FIELD" -> FormFields { EditorField("边界字段", "内容", reference = true) {} }
                                                "OUTLINED" -> FormPreferences(Modifier.testTag("spacing_outline"), outlined = true) { MultiChoice(mapOf("one" to "一"), setOf("one"), "有框中项") {} }
                                                else -> HintText("边界说明")
                                            }
                                        }
                                    }
                                }
                                Box { FormFields { FormSwitchPreference("边界后项", true, {}) } }
                            }
                        }
                    }
                }
                frames(60)
                fun gap(label: String, left: () -> Located, right: () -> Located, expected: Float) {
                    ui {
                        val a = left(); val b = right()
                        captureEdges("spacing-$theme-$font-$label", b)
                        val actual = (b.node.boundsInWindow.top-a.node.boundsInWindow.bottom)/a.root.resources.displayMetrics.density
                        check(abs(actual-expected)<.6f) { "$label expected $expected dp, got $actual" }
                        record("spacing-$theme-$font-$label", JSONObject().put("gapDp", actual).put("expectedDp", expected))
                    }
                }
                fun verifyRow(label: String) {
                    gap("$label-before", { action("边界前项") }, { action("边界中项") }, 0f)
                    gap("$label-after", { action("边界中项") }, { action("边界后项") }, 0f)
                }
                verifyRow("initial")
                ui { branch="FIELD" }; frames(80)
                gap("field-before", { action("边界前项") }, { field("边界字段") }, 6f)
                gap("field-after", { field("边界字段") }, { action("边界后项") }, 6f)
                ui { branch="HELP" }; frames(80)
                fun hint() = nodes().single { it.node.config.getOrElse(DescriptionBlock) { false } }
                gap("help-before", { action("边界前项") }, ::hint, 12f)
                gap("help-after", ::hint, { action("边界后项") }, 12f)
                ui { branch="OUTLINED" }; frames(80)
                gap("outline-before", { action("边界前项") }, { tag("spacing_outline") }, 12f)
                gap("outline-after", { tag("spacing_outline") }, { action("边界后项") }, 12f)
                ui { branch="ROW" }; frames(80); verifyRow("returned")
                ui { shown=false }; frames(80)
                gap("hidden", { action("边界前项") }, { action("边界后项") }, 0f)
                ui { shown=true }; frames(80); verifyRow("reopened")
                capture("spacing-$theme-$font")
                ui { layoutContent=null }; frames()
            }
        }
        fun ime() {
            for (font in listOf(1f, 1.4f)) for (landscape in listOf(false, true)) {
                configure("MONET_DARK", font)
                ui { activity!!.requestedOrientation = if (landscape) ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE else ActivityInfo.SCREEN_ORIENTATION_PORTRAIT }
                await("Orientation missing") { activity!!.resources.configuration.orientation == if (landscape) Configuration.ORIENTATION_LANDSCAPE else Configuration.ORIENTATION_PORTRAIT }
                frames(48)
                val session = open(StateConditions.APP)
                touch({ field("应用包名") })
                await("Docked IME absent") { val item = field("应用包名"); val inset = ViewCompat.getRootWindowInsets(item.root); inset?.isVisible(WindowInsetsCompat.Type.ime()) == true && inset.getInsets(WindowInsetsCompat.Type.ime()).bottom >= 100 * item.root.resources.displayMetrics.density }
                set("应用包名", "com.example.unsaved")
                reveal { field("应用包名") }
                ui {
                    val input = field("应用包名"); captureEdges("ime-$font-$landscape", input)
                    val scroll = generateSequence(input.node.parent) { it.parent }.firstOrNull { it.config.contains(SemanticsActions.ScrollBy) }
                    File(dir, "ime-$font-$landscape-geometry.json").writeText(JSONObject()
                        .put("position", input.node.positionInWindow.toString()).put("visible", input.node.boundsInWindow.toString())
                        .put("unclipped", input.node.layoutInfo.coordinates.boundsInWindow(clipBounds = false).toString())
                        .put("size", input.node.size.toString()).put("scrollViewport", scroll?.boundsInWindow.toString())
                        .put("scrollValue", scroll?.config?.getOrNull(SemanticsProperties.VerticalScrollAxisRange)?.value?.invoke()).toString(2))
                }
                var bottom = 0
                var imeVisible = false
                ui {
                    val input = field("应用包名")
                    check(input.node.boundsInWindow.height >= input.node.size.height - 1) { "IME clips input: ${input.node.boundsInWindow} / ${input.node.size}" }
                    val imeInsets = ViewCompat.getRootWindowInsets(input.root)!!
                    bottom = imeInsets.getInsets(WindowInsetsCompat.Type.ime()).bottom
                    imeVisible = imeInsets.isVisible(WindowInsetsCompat.Type.ime())
                    check(input.node.config[SemanticsActions.SetSelection].action!!.invoke(0, 5, false))
                }
                val id = "ime-$font-$landscape"
                capture("$id-input")
                if (!landscape) {
                    click("input_tools_应用包名"); capture("$id-tools-selection")
                    click("reference_tools_close")
                    check(session.value.node!!.configuration["packageName"] == JsonPrimitive("com.example.unsaved"))
                }
                reveal { tag("node_config_cancel") }
                capture("$id-buttons")
                click("node_config_cancel"); await("Cancel with selection failed") { edit == null }
                check(session.closed && parent.working.value.conditions.isEmpty())
                open(StateConditions.APP); check(edit!!.value.node!!.configuration["packageName"] == JsonPrimitive(PACKAGE)); cancel()
                record(id, JSONObject().put("dockedImePx", bottom).put("imeVisible", imeVisible)
                    .put("imeDocked", imeVisible && bottom > 0).put("selectionCancel", true))
            }
        }
        fun vpnAuthentication() {
            fun openFilter(provider: String, component: Boolean): NodeEditSession {
                lastCase = "vpn-auth-$provider-$component"
                val definition = BuiltinCapabilities.definitions.single { it.trigger?.provider == provider || it.script?.provider == provider }
                val reference = CapabilityRef(definition.id, definition.version)
                val fragment = if (definition.kind == CapabilityKind.TRIGGER) NodeFragment(definition.kind,
                    trigger = if (component) TriggerInstance(component = reference) else TriggerInstance(spec = requireNotNull(definition.trigger)))
                else NodeFragment(definition.kind, node = if (component) ScriptNode(component = reference) else requireNotNull(definition.script).copy(id = UUID.randomUUID().toString()))
                val session = repo.edits.beginNode(rule.id, fragment, InsertionTarget(definition.kind))
                ui { edit = session }; frames(36)
                await("Filter form not visible") { nodes().any { it.node.config.getOrElse(SemanticsProperties.TestTag) { "" } == "node_config_save" } }
                return session
            }
            for (font in listOf(1f, 1.4f)) for (theme in listOf("LIGHT", "DARK", "MONET_LIGHT", "MONET_DARK")) {
                configure(theme, font)
                for (component in listOf(false, true)) {
                    val before = parent.working.value
                    val auth = openFilter(Providers.AUTHENTICATION, component)
                    clickText("失败触发方式"); clickText("连续失败达到次数")
                    set("连续失败次数（1–1000）", "3")
                    check(auth.value.trigger!!.spec.authentication.failureThreshold == 3)
                    inspect("authentication-count-$theme-$font-$component")
                    set("连续失败次数（1–1000）", "0"); click("node_config_save")
                    check(!auth.closed && edit === auth && parent.working.value == before)
                    set("连续失败次数（1–1000）", "3")
                    clickText("失败触发方式"); clickText("每次失败")
                    check(auth.value.trigger!!.spec.authentication.failureThreshold == null)
                    clickText("失败触发方式"); clickText("连续失败达到次数")
                    check(auth.value.trigger!!.spec.authentication.failureThreshold == 3)
                    save()
                    check(parent.working.value.triggerInstances().last().spec.authentication.failureThreshold == 3)
                    check(repo.getRule(rule.id).triggerInstances().isEmpty())
                    ui { parent.transform { before } }
                    for (provider in listOf(StateTriggers.VPN, DeviceAppControls.VPN)) {
                        val session = openFilter(provider, component)
                        val label = "应用包名（留空为任意应用）"
                        set(label, "com.example.vpn")
                        inspect("vpn-filter-$provider-$theme-$font-$component")
                        clickText(if (provider == StateTriggers.VPN) "指定应用（可选）" else "选择应用")
                        await("Optional picker not visible") { picker != null && nodes().any { it.node.config.getOrElse(SemanticsProperties.TestTag) { "" } == "sensor_application_save" } }
                        clickText("任意应用"); click("sensor_application_save")
                        await("Optional picker not closed") { picker == null }; frames()
                        val values = session.value.trigger?.spec?.configuration ?: session.value.node!!.let {
                            if (it.component != null) it.component!!.arguments else it.configuration
                        }
                        check((values["packageName"] as? JsonPrimitive)?.content.orEmpty().isEmpty())
                        cancel(); check(parent.working.value == before && session.closed)
                    }
                    record("vpn-auth-native-component-drafts-$theme-$font-$component")
                }
            }
        }

        fun run() {
            var failure: Throwable? = null
            var ruleSaved = false
            val cleanupResults = JSONArray()
            fun cleanup(name: String, block: () -> Unit) {
                val result = JSONObject().put("id", name)
                try {
                    block()
                    result.put("passed", true)
                } catch (error: Throwable) {
                    result.put("passed", false).put("error", error.stackTraceToString())
                    val primary = failure
                    if (primary == null) failure = error else if (primary !== error) primary.addSuppressed(error)
                }
                cleanupResults.put(result)
            }
            app.registerActivityLifecycleCallbacks(life)
            try {
                repo.save(rule); ruleSaved = true
                parent = repo.edits.open(rule.id, rule, true); runBlocking { parent.declineRecovery() }
                repo.runtime.value = EditorUiChecks.FakeRuntime(repo).apply { protocol = com.hewei.hukori.ipc.Protocol.RUNTIME_VERSION }
                activity = runner.startActivitySync(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
                ui { rendering = true; render(); activity!!.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT }; frames()
                when (part) { "vpn-auth" -> vpnAuthentication(); "smoke" -> matrix(true); "matrix" -> matrix(); "variants" -> variants(); "motion" -> motion(); "spacing" -> spacing(); "interactions" -> interactions(); "ime" -> ime(); else -> error("Unknown UI part $part") }
            } catch (t: Throwable) {
                failure = t; File(dir, "failure.txt").writeText(t.stackTraceToString()); runCatching { capture("failure-$lastCase") }
            } finally {
                cleanup("node-draft") {
                    edit?.let { node -> runBlocking { node.discard() }; check(node.closed) }
                }
                cleanup("ui-state") {
                    ui { edit = null; picker = null; layoutContent = null; rendering = false }
                    runner.waitForIdleSync()
                }
                cleanup("lifecycle-callback") { app.unregisterActivityLifecycleCallbacks(life) }
                cleanup("parent-draft") {
                    if (::parent.isInitialized) {
                        runBlocking { parent.discard() }
                        check(parent.closed)
                        repo.edits.retireClosed(parent.key)
                    }
                }
                // Only the disabled rule created by this fixture is removed.
                cleanup("owned-rule") { if (ruleSaved) repo.delete(rule.id) }
                cleanup("activity-finish") { ui { activity?.finish() }; runner.waitForIdleSync() }
                failure?.let { File(dir, "failure.txt").writeText(it.stackTraceToString()) }
                File(dir, "result.json").writeText(JSONObject().put("passed", failure == null).put("part", part).put("package", PACKAGE).put("lastCase", lastCase).put("checks", checks).put("windowClosures", windowClosures).put("cleanup", cleanupResults).put("scope", "Pure configuration UI; no condition execution").toString(2))
            }
            runner.finish(if (failure == null) Activity.RESULT_OK else Activity.RESULT_CANCELED, Bundle().apply {
                putString("directory", dir.absolutePath)
                putString("stream", "HUKORI_STATE_UI part=$part passed=${failure == null} checks=${checks.length()}\n${failure?.stackTraceToString().orEmpty()}")
            })
        }
    }
}
