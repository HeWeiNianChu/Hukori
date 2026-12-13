package com.hewei.hukori.validation

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.content.Context
import android.content.pm.ActivityInfo
import android.app.KeyguardManager
import android.os.PowerManager
import android.view.InputDevice
import android.view.WindowManager
import android.graphics.Bitmap
import android.os.Bundle
import android.os.SystemClock
import android.view.Choreographer
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import com.hewei.hukori.HukoriApplication
import com.hewei.hukori.MainActivity
import com.hewei.hukori.data.*
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.*
import com.hewei.hukori.ui.design.*
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/** Product forms/drafts and own data. No action execution, system window, privileged capture or key injection. */
object ScreenToolsDeviceChecks {
    const val PACKAGE = "com.hewei.hukori.screentoolshewei.editorcheck"
    @JvmStatic fun run(runner: Instrumentation, part: String) {
        check(runner.targetContext.packageName == PACKAGE)
        require(part in setOf("configuration", "geometry", "rotation-diagnostic", "input-lifetime", "motion-diagnostic")) { "Unknown screen tools check: " + part }
        ConfigurationFixture(runner as ScreenToolsInstrumentation, part).run()
    }

    internal data class Located(val root: View, val node: SemanticsNode)
    internal class ConfigurationFixture(val runner: ScreenToolsInstrumentation, val part: String) {
        val app = runner.targetContext.applicationContext as HukoriApplication
        val repo = app.repository
        val vm = HukoriViewModel(app)
        val directory = File(app.getExternalFilesDir(null), "screen-tools-$part-" + System.currentTimeMillis()).apply { mkdirs() }
        val evidence = JSONArray()
        val report = JSONObject().put("scope", "Own-package configuration UI and nested drafts; no system action execution")
            .put("checks", evidence)
        val ownedRule = RuleDefinition(id = "screen-tools-ui-" + UUID.randomUUID(), name = "屏幕工具配置验证",
            enabled = false, automatic = false, hook = null, actions = emptyList())
        lateinit var parent: CommandEditSession
        var activity: MainActivity? = null
        var edit by mutableStateOf<NodeEditSession?>(null)
        var theme by mutableStateOf(HukoriThemeMode.LIGHT)
        var appearance by mutableStateOf(UiAppearance.GLASS)
        var drawTick by mutableIntStateOf(0)
        var afterDraw: (() -> Unit)? = null
        val routes = mutableStateListOf<Route>()
        var case = "startup"
        var closed = 0
        var scale = 1f
        var ruleSaved = false
        val definitions = ScreenToolActions.definitions + listOf(KeyChordAction.definition, AppInfoAction.definition)

        fun presentation(value: NodeFragment) = nodePresentation(value,
            value.component?.let { ref -> definitions.single { it.id == ref.id } })

        fun ui(block: () -> Unit) {
            var failure: Throwable? = null
            runner.runOnMainSync { try { block() } catch (error: Throwable) { failure = error } }
            failure?.let { throw it }
        }
        /** Bounded rendered-frame observation, only while this test is active. */
        fun frames(count: Int = 24, observe: (() -> Unit)? = null) {
            val done = CountDownLatch(1)
            var failure: Throwable? = null
            lateinit var callback: Choreographer.FrameCallback
            ui {
                var remaining = count
                callback = Choreographer.FrameCallback {
                    try { observe?.invoke() } catch (error: Throwable) { failure = error; done.countDown(); return@FrameCallback }
                    if (--remaining == 0) done.countDown() else Choreographer.getInstance().postFrameCallback(callback)
                }
                Choreographer.getInstance().postFrameCallback(callback)
            }
            try { check(done.await(15, TimeUnit.SECONDS)) { "Frame timeout: " + case } }
            finally { ui { Choreographer.getInstance().removeFrameCallback(callback) } }
            failure?.let { throw it }
            runner.waitForIdleSync()
        }
        fun awaitUi(message: String, predicate: () -> Boolean) {
            repeat(40) {
                var ready = false
                ui { ready = predicate() }
                if (ready) return
                frames(6)
            }
            error(message + " / " + case)
        }
        fun nodes(): List<Located> {
            fun owner(view: View): SemanticsOwner? {
                if (view.javaClass.name == "androidx.compose.ui.platform.AndroidComposeView")
                    return view.javaClass.getMethod("getSemanticsOwner").invoke(view) as SemanticsOwner
                if (view is ViewGroup) repeat(view.childCount) { owner(view.getChildAt(it))?.let { value -> return value } }
                return null
            }
            return WindowInspector.getGlobalWindowViews().filter { it.isShown }.flatMap { root ->
                owner(root)?.getAllSemanticsNodes(false).orEmpty()
                    .filter { node -> generateSequence(node.parent) { it.parent }.none { it.config.isClearingSemantics } }
                    .map { Located(root, it) }
            }
        }
        fun screenContext(): JSONObject {
            val power = app.getSystemService(Context.POWER_SERVICE) as PowerManager
            val keyguard = app.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
            return JSONObject().put("interactive", power.isInteractive).put("keyguardLocked", keyguard.isKeyguardLocked)
                .put("keepScreenOn", ((activity?.window?.attributes?.flags ?: 0) and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) != 0)
                .put("activityFinishing", activity?.isFinishing).put("activityDestroyed", activity?.isDestroyed)
                .put("orientation", activity?.resources?.configuration?.orientation)
                .put("visibleRoots", WindowInspector.getGlobalWindowViews().count { it.isShown })
                .put("focusedRoots", WindowInspector.getGlobalWindowViews().count { it.isShown && it.hasWindowFocus() })
        }
        fun checkVisible() {
            ui {
                val state = screenContext()
                check(state.getBoolean("interactive") && !state.getBoolean("keyguardLocked") &&
                    state.getBoolean("keepScreenOn") && state.getInt("visibleRoots") > 0 && state.getInt("focusedRoots") > 0) {
                    "Owned fixture is not visibly interactive: $case / $state; do not change global screen settings or bypass keyguard"
                }
            }
        }
        fun tag(value: String): Located = requireNotNull(nodes().lastOrNull {
            it.node.config.getOrElse(SemanticsProperties.TestTag) { "" } == value
        }) { "Missing tag " + value + " / " + case }
        fun label(value: String, snapshot: List<Located> = nodes()): Located {
            val found = requireNotNull(snapshot.lastOrNull {
                it.node.config.getOrElse(SemanticsProperties.Text) { emptyList() }.any { text -> text.text == value } ||
                    value in it.node.config.getOrElse(SemanticsProperties.ContentDescription) { emptyList() }
            }) { "Missing label " + value + " / " + case }
            return found.copy(node = generateSequence(found.node) { it.parent }.firstOrNull {
                it.config.contains(SemanticsActions.OnClick)
            } ?: found.node)
        }
        fun field(name: String): Located {
            val group = tag("reference_input_" + name)
            if (group.node.config.contains(SemanticsActions.SetText)) return group
            return requireNotNull(nodes().lastOrNull { item ->
                item.root === group.root && item.node.config.contains(SemanticsActions.SetText) &&
                    generateSequence(item.node) { it.parent }.any { it.id == group.node.id }
            }) { "No editable descendant for $name / $case" }
        }
        fun reveal(find: () -> Located) {
            repeat(4) {
                ui {
                    val target = find().node
                    val scroll = generateSequence(target.parent) { it.parent }.firstOrNull { it.config.contains(SemanticsActions.ScrollBy) }
                    if (scroll != null) {
                        val bounds = scroll.boundsInWindow
                        val top = target.positionInWindow.y
                        val bottom = top + target.size.height
                        val delta = if (bottom > bounds.bottom) bottom - bounds.bottom else if (top < bounds.top) top - bounds.top else 0f
                        if (abs(delta) > 1) check(scroll.config[SemanticsActions.ScrollBy].action!!.invoke(0f, delta))
                    }
                }
                frames(8)
            }
        }
        /** Fixed draw-time observation, not a loop that waits for a passing pixel comparison. */
        private fun heldPressDraws(): List<Long> {
            val done = CountDownLatch(1)
            val times = ArrayList<Long>()
            var failure: Throwable? = null
            var frameTime = 0L
            lateinit var callback: Choreographer.FrameCallback
            ui {
                check(afterDraw == null) { "Another owned draw observation is active" }
                callback = Choreographer.FrameCallback { time ->
                    try {
                        frameTime = time
                        drawTick++
                        activity!!.window.decorView.invalidate()
                    } catch (error: Throwable) { failure = error; done.countDown() }
                    if (done.count > 0) Choreographer.getInstance().postFrameCallback(callback)
                }
                afterDraw = {
                    try {
                        if (frameTime != 0L && times.lastOrNull() != frameTime) {
                            check(times.size < 512) { "Held press exceeded its frame evidence budget" }
                            times += frameTime
                            if (times.size >= 8 && times.last() - times.first() >= 300_000_000L) done.countDown()
                        }
                    } catch (error: Throwable) { failure = error; done.countDown() }
                }
                Choreographer.getInstance().postFrameCallback(callback)
            }
            try { check(done.await(3, TimeUnit.SECONDS)) { "Held press did not draw: $case" } }
            finally { ui { Choreographer.getInstance().removeFrameCallback(callback); afterDraw = null } }
            failure?.let { throw it }
            return times.toList()
        }
        fun touch(find: () -> Located, cancel: Boolean = false, settleFrames: Int = 24,
                  revealFirst: Boolean = true, whilePressed: ((List<Long>) -> Unit)? = null) {
            checkVisible()
            if (revealFirst) reveal(find)
            lateinit var target: Located
            var x = 0f; var y = 0f
            ui {
                target = find()
                check(target.node.boundsInWindow.height > 8)
                val offset = IntArray(2).also { target.root.getLocationInWindow(it) }
                val center = target.node.boundsInWindow.center
                x = center.x - offset[0]; y = center.y - offset[1]
            }
            val down = SystemClock.uptimeMillis()
            fun send(action: Int) {
                val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0)
                event.source = InputDevice.SOURCE_TOUCHSCREEN
                try { ui { target.root.dispatchTouchEvent(event) } } finally { event.recycle() }
            }
            send(MotionEvent.ACTION_DOWN)
            var observed = false
            try {
                // LazyColumn defers PressInteraction while deciding tap versus scroll.
                if (whilePressed == null) frames(4) else whilePressed(heldPressDraws())
                observed = true
            } finally { send(if (cancel || !observed) MotionEvent.ACTION_CANCEL else MotionEvent.ACTION_UP) }
            if (settleFrames > 0) frames(settleFrames)
        }
        fun clickTag(value: String) = touch({ tag(value) })
        fun click(value: String) = touch({ label(value) })
        fun setText(name: String, value: String) {
            reveal { tag("reference_input_" + name) }
            ui { check(field(name).node.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(value))) }
            frames()
        }
        fun capture(suffix: String, requireVisible: Boolean = true) {
            if (requireVisible) checkVisible()
            val bitmap = requireNotNull(runner.uiAutomation.takeScreenshot())
            try { File(directory, case + "-" + suffix + ".png").outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) } }
            finally { bitmap.recycle() }
        }
        fun render() {
            activity!!.setContent { HukoriAppTheme(themeMode = theme, appearance = AppearancePreferences(uiAppearance = appearance)) {
                Box(Modifier.fillMaxSize().drawWithContent { drawTick; drawContent(); afterDraw?.invoke() }) {
                    CompositionLocalProvider(LocalNodeNavigate provides { routes.add(it) },
                        LocalOpenApplicationPicker provides { routes.add(Route.ApplicationPicker(it)) }) {
                        when (val route = routes.lastOrNull()) {
                            is Route.NodeCollection -> NodeCollectionPage(vm, route, { routes.removeAt(routes.lastIndex) }, { routes.add(it) })
                            is Route.ApplicationPicker -> ApplicationPickerPage(vm, route.editKey, { routes.removeAt(routes.lastIndex) })
                            else -> {
                                val current = edit
                                if (current == null) Box(Modifier.fillMaxSize())
                                else if (presentation(current.value) == NodePresentation.SHEET)
                                    NodeConfigurationSheet(vm, current, closed = { closed++; edit = null })
                                else NodeConfigurationPage(vm, current, back = { closed++; edit = null },
                                    saved = { closed++; edit = null }, open = { routes.add(it) })
                            }
                        }
                    }
                }
            } }
        }
        fun startActivity(fontScale: Float, orientation: Int = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT) {
            ui { runner.ownedOrientation = orientation; activity?.finish(); activity = null }
            scale = fontScale
            runner.startActivitySync(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra("screenToolsFontScale", scale))
            frames()
            checkVisible()
        }
        fun begin(definition: CapabilityDefinition, component: Boolean = false): NodeEditSession {
            val current = repo.edits.beginNode(ownedRule.id, fragment(definition, component), InsertionTarget(CapabilityKind.ACTION))
            ui { edit = current }
            awaitUi("Configuration did not become visible") { nodes().any {
                it.node.config.getOrElse(SemanticsProperties.TestTag) { "" } == "node_config_save"
            } }
            frames()
            checkVisible()
            return current
        }
        fun record(row: JSONObject) {
            evidence.put(row)
            File(directory, "progress.json").writeText(evidence.toString(2))
            runner.sendStatus(0, Bundle().apply { putString("stream", "HUKORI_SCREEN_TOOLS_CASE " + row.getString("case") + "\n") })
        }
        fun fragment(definition: CapabilityDefinition, component: Boolean): NodeFragment {
            var body = requireNotNull(definition.script).copy(id = UUID.randomUUID().toString())
            if (body.provider == AppInfoAction.PROVIDER) body = AppInfoAction.withSpec(body, AppInfoSpec(query = PACKAGE))
            return NodeFragment(CapabilityKind.ACTION, node = if (!component) body else ScriptNode(
                component = CapabilityRef(definition.id, definition.version, arguments = body.configuration)))
        }
        fun currentBody(): ScriptNode {
            val node = requireNotNull(edit!!.value.node)
            val definition = node.component?.let { ref -> definitions.single { it.id == ref.id } }
            return if (definition == null) node else CapabilityRules.editorBody(node, definition)
        }
        fun checkFont() {
            ui {
                val layouts = ArrayList<TextLayoutResult>()
                nodes().forEach { it.node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(layouts) }
                check(layouts.isNotEmpty()) { "No text layout evidence" }
                check(layouts.all { abs(it.layoutInput.density.fontScale - scale) < .01f }) { "Independent window ignored font scale" }
            }
        }
        fun choose(title: String, choice: String) { click(title); capture("menu-" + title); click(choice) }
        fun closeSelectedInputTools(input: String) {
            val before = edit!!.value
            reveal { tag("reference_input_" + input) }
            ui { check(field(input).node.config[SemanticsActions.SetSelection].action!!.invoke(0, 1, false)) }
            clickTag("input_tools_" + input)
            clickTag("reference_tools_close")
            frames()
            check(edit!!.value == before && parent.working.value.actions.isEmpty()) {
                "Closing input tools with a selection changed the node/parent draft"
            }
        }
        fun exercise(definition: CapabilityDefinition) {
            when (definition.script!!.provider) {
                ScreenToolActions.COPY, ScreenToolActions.DRAWBOARD -> {
                    if (definition.script!!.provider == ScreenToolActions.DRAWBOARD) {
                        choose("初始画板", "冻结截图并编辑")
                        check(ScreenToolActions.parse(currentBody()).canvas == ScreenToolCanvas.FROZEN)
                        choose("初始画板", "实时透明画板")
                    }
                    choose("宿主身份", "应弦应用")
                    check(ScreenToolActions.parse(currentBody()).windowType == 2038)
                    choose("动作何时继续", "窗口显示后继续")
                    check(ScreenToolActions.parse(currentBody()).completion == ScreenToolCompletion.SHOWN)
                    choose("动作何时继续", "等待用户完成")
                    choose("宿主身份", "系统宿主")
                    check(ScreenToolActions.parse(currentBody()).windowType == 2010)
                    setText("显示屏 ID", "0")
                }
                AppInfoAction.PROVIDER -> {
                    choose("查询应用", "应用名称（精确匹配）")
                    setText("应用名称", "应弦")
                    closeSelectedInputTools("应用名称")
                    choose("查询应用", "当前前台应用")
                    ui { check(nodes().none { it.node.config.getOrElse(SemanticsProperties.TestTag) { "" } == "reference_input_应用名称" }) }
                    choose("查询应用", "包名")
                    setText("应用包名", PACKAGE)
                    click("选择应用")
                    awaitUi("Application picker did not open") { routes.lastOrNull() is Route.ApplicationPicker }
                    clickTag("sensor_application_save")
                    awaitUi("Application picker did not return") { routes.isEmpty() }
                    check(AppInfoAction.parse(currentBody()).userId == (android.os.Process.myUid() / 100000).toString())
                }
                KeyChordAction.PROVIDER -> {
                    setText("保持时间（毫秒）", "75")
                    check(KeyChordAction.parse(currentBody()).holdMs == "75")
                    clickTag("collection_link_members")
                    awaitUi("Key collection did not open") { routes.lastOrNull() is Route.NodeCollection }
                    val before = edit!!.value
                    val manager = routes.last() as Route.NodeCollection
                    clickTag("collection_edit_ctrl")
                    awaitUi("Key item did not open") { routes.size == 2 }
                    // Actual item back leaves an unchanged independent child; it cannot publish its parent.
                    click("返回")
                    awaitUi("Key item did not return") { routes.size == 1 }
                    check(edit!!.value == before && repo.edits.nodeEdit(manager.editKey) != null)
                    clickTag("collection_save")
                    awaitUi("Key manager did not return") { routes.isEmpty() }
                    check(parent.working.value.actions.isEmpty())
                }
            }
            val input = when (definition.script!!.provider) {
                AppInfoAction.PROVIDER -> "应用包名"
                KeyChordAction.PROVIDER -> "保持时间（毫秒）"
                else -> "显示屏 ID"
            }
            closeSelectedInputTools(input)
            capture("configured")
            checkFont()
            edit!!.validate()
            check(parent.working.value.actions.isEmpty() && repo.getRule(ownedRule.id).actions.isEmpty())
        }
        fun discardThroughUi() {
            val current = requireNotNull(edit)
            val count = closed
            if (presentation(current.value) == NodePresentation.SHEET) clickTag("node_config_cancel")
            else {
                click("返回")
                if (current.modified) clickTag("node_discard_confirm")
            }
            awaitUi("Node did not close") { edit == null && closed == count + 1 }
            check(current.closed && parent.working.value.actions.isEmpty())
        }
        fun runConfiguration() {
            for (font in listOf(1f, 1.4f)) {
                startActivity(font)
                for (mode in listOf(HukoriThemeMode.LIGHT, HukoriThemeMode.DARK, HukoriThemeMode.MONET_LIGHT, HukoriThemeMode.MONET_DARK)) {
                    ui { theme = mode }
                    for (definition in definitions) for (component in listOf(false, true)) {
                        case = definition.script!!.provider + "-" + mode.name + "-" + font + "-" + component
                        begin(definition, component)
                        capture("initial")
                        exercise(definition)
                        discardThroughUi()
                        val row = JSONObject().put("case", case).put("cancelPreservesParent", true).put("fontScale", font)
                        if (definition.script!!.provider == AppInfoAction.PROVIDER) {
                            row.put("queryTargetSwitchPassed", true).put("querySelectionToolsClosePreservesDraft", true)
                        }
                        record(row)
                    }
                }
            }
            // Confirm each action through its real UI. Only the parent draft may change.
            for ((index, definition) in definitions.withIndex()) {
                case = definition.script!!.provider + "-confirm"
                begin(definition)
                clickTag("node_config_save")
                awaitUi("Node confirmation did not close") { edit == null }
                check(parent.working.value.actions.size == index + 1 && repo.getRule(ownedRule.id).actions.isEmpty())
                record(JSONObject().put("case", case).put("onlyParentDraftChanged", true))
            }
        }
        fun run() {
            var failure: Throwable? = null
            try {
                check(android.os.Build.VERSION.SDK_INT >= 29) { "UI semantics fixture requires WindowInspector; product minSdk remains 26" }
                repo.save(ownedRule)
                ruleSaved = true
                parent = repo.edits.open(ownedRule.id, repo.getRule(ownedRule.id), true)
                ui { runner.ownedActivityCreated = { created -> activity = created; render() } }
                when (part) {
                    "configuration" -> runConfiguration()
                    "rotation-diagnostic" -> {
                        report.put("diagnosticOnly", true)
                        ScreenToolsConfigurationGeometry.runRotationDiagnostic(this)
                    }
                    "motion-diagnostic" -> {
                        report.put("diagnosticOnly", true)
                        ScreenToolsConfigurationGeometry.runMotionDiagnostic(this)
                    }
                    "input-lifetime" -> {
                        report.put("diagnosticOnly", true)
                        ScreenToolsInputLifetime.run(this)
                    }
                    else -> ScreenToolsConfigurationGeometry.run(this)
                }
                runBlocking { parent.discard() }
                check(repo.getRule(ownedRule.id).actions.isEmpty())
            } catch (error: Throwable) {
                failure = error
                runCatching { ui { report.put("failureWindowContext", screenContext()) } }
                runCatching { capture("failed", requireVisible = false) }
                runCatching { ui { File(directory, "failure-semantics.txt").writeText(nodes().joinToString("\n") { it.node.config.toString() }) } }
            } finally {
                try {
                    runBlocking { edit?.discard(); if (::parent.isInitialized) parent.discard() }
                    ui {
                        afterDraw = null; runner.ownedActivityCreated = null; runner.ownedActivityEvent = null
                        edit = null; routes.clear(); activity?.finish()
                    }
                    if (ruleSaved) repo.delete(ownedRule.id)
                } catch (cleanup: Throwable) { if (failure == null) failure = cleanup else failure.addSuppressed(cleanup) }
            }
            report.put("success", failure == null).put("lastCase", case).put("directory", directory.absolutePath)
            failure?.let { report.put("error", it.stackTraceToString()) }
            File(directory, "result.json").writeText(report.toString(2))
            runner.finish(if (failure == null) Activity.RESULT_OK else Activity.RESULT_CANCELED,
                Bundle().apply { putString("stream", "HUKORI_SCREEN_TOOLS_UI success=${failure == null} directory=${directory.absolutePath}\n" + report.toString(2)) })
        }
    }
}
