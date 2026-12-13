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
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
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
import java.util.concurrent.atomic.AtomicInteger
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.nav.core.*

/** Disabled, package-owned drafts and the real management UI with a local fake runtime.
 * No real notification, panel control, system Hook, framework setting or runtime reload is invoked.
 */
object NotificationPanelUiChecks {
    const val PACKAGE = "com.hewei.hukori.notificationpanel.editorcheck"
    @JvmStatic fun startup(runner: Instrumentation) {
        check(runner.targetContext.packageName == PACKAGE)
        Thread.setDefaultUncaughtExceptionHandler { _, error ->
            runCatching { File(runner.targetContext.cacheDir, "notification-panel-uncaught.txt").writeText(error.stackTraceToString()) }
            java.lang.Runtime.getRuntime().halt(2)
        }
    }
    private class Runtime(repo: Repository) : EditorUiChecks.FakeRuntime(repo) {
        @Volatile var rules = emptyList<NotificationHideRule>()
        @Volatile var failure = false
        @Volatile var restoreFailure = false
        @Volatile var gate: CountDownLatch? = null
        @Volatile var started = CountDownLatch(1)
        val reads = AtomicInteger()
        val restores = AtomicInteger()
        init { protocol = NotificationHiding.MIN_RUNTIME_VERSION }
        override fun getNotificationHideRules(): String {
            reads.incrementAndGet(); started.countDown()
            val snapshot = rules
            check(gate?.await(10, TimeUnit.SECONDS) != false) { "owned listing deadline" }
            check(!failure) { "隐藏规则读取测试失败" }
            return Wire.json.encodeToString(NotificationHideListing(snapshot, true))
        }
        override fun restoreNotificationHideRules(hideId: String, all: Boolean): String {
            restores.incrementAndGet()
            check(!restoreFailure) { "隐藏规则恢复测试失败" }
            rules = if (all) emptyList() else rules.filterNot { it.id == hideId }
            return "{\"status\":\"SUBMITTED\"}"
        }
    }
    @JvmStatic fun run(runner: Instrumentation) {
        check(runner.targetContext.packageName == PACKAGE)
        val app = runner.targetContext.applicationContext as HukoriApplication
        val repo = app.repository
        val vm = HukoriViewModel(app)
        val dir = File(app.getExternalFilesDir(null), "notification-panel-${System.currentTimeMillis()}").apply { mkdirs() }
        val checks = JSONArray(); val geometry = JSONArray(); val motion = JSONArray()
        val id = "notification-panel-owned-${UUID.randomUUID()}"
        var activity: MainActivity? = null
        var current by mutableStateOf<NodeEditSession?>(null)
        var management by mutableStateOf(false)
        var theme by mutableStateOf("LIGHT")
        var scale by mutableFloatStateOf(1f)
        var render: (() -> Unit)? = null
        val life = object : android.app.Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(a: Activity) {
                if (a is MainActivity && a !== activity) { activity = a; render?.invoke() }
            }
            override fun onActivityCreated(a: Activity, state: Bundle?) {}
            override fun onActivityStarted(a: Activity) {}
            override fun onActivityPaused(a: Activity) {}
            override fun onActivityStopped(a: Activity) {}
            override fun onActivitySaveInstanceState(a: Activity, state: Bundle) {}
            override fun onActivityDestroyed(a: Activity) {}
        }
        app.registerActivityLifecycleCallbacks(life)
        val runtime = Runtime(repo)
        fun ui(work: () -> Unit) {
            var failure: Throwable? = null
            runner.runOnMainSync { try { work() } catch (t: Throwable) { failure = t } }
            failure?.let { throw it }
        }
        fun nodes(includeCleared: Boolean = false): List<SemanticsNode> {
            fun owner(view: android.view.View): SemanticsOwner? {
                if (view.javaClass.name == "androidx.compose.ui.platform.AndroidComposeView")
                    return view.javaClass.getMethod("getSemanticsOwner").invoke(view) as SemanticsOwner
                if (view is android.view.ViewGroup) repeat(view.childCount) { owner(view.getChildAt(it))?.let { return it } }
                return null
            }
            return android.view.inspector.WindowInspector.getGlobalWindowViews().filter { it.isShown }
                .flatMap { owner(it)?.getAllSemanticsNodes(false).orEmpty() }.filter { node ->
                    includeCleared || generateSequence(node.parent) { it.parent }.none { it.config.isClearingSemantics }
                }
        }
        fun tag(value: String) = nodes().firstOrNull { it.config.getOrElse(SemanticsProperties.TestTag) { "" } == value }
        fun text(value: String) = nodes().firstOrNull { it.config.getOrElse(SemanticsProperties.Text) { emptyList() }.any { it.text == value } }
        fun icon(value: String) = nodes().firstOrNull { value in it.config.getOrElse(SemanticsProperties.ContentDescription) { emptyList() } }
        fun action(node: SemanticsNode): () -> Boolean {
            val target = generateSequence(node) { it.parent }.first { it.config.contains(SemanticsActions.OnClick) }
            return requireNotNull(target.config[SemanticsActions.OnClick].action)
        }
        fun await(label: String, condition: () -> Boolean) {
            val done = CountDownLatch(1); val end = SystemClock.uptimeMillis() + 10000
            var failure: Throwable? = null
            ui { Choreographer.getInstance().postFrameCallback(object : Choreographer.FrameCallback {
                override fun doFrame(time: Long) {
                    try {
                        if (condition()) { done.countDown(); return }
                        check(SystemClock.uptimeMillis() < end) { label }
                        Choreographer.getInstance().postFrameCallback(this)
                    } catch (t: Throwable) { failure = t; done.countDown() }
                }
            }) }
            check(done.await(12, TimeUnit.SECONDS)) { label }; failure?.let { throw it }
        }
        fun frames(count: Int = 24) { var remaining = count; await("frame deadline") { --remaining <= 0 } }
        fun setFont(value: Float) {
            val previous = activity
            val edit = current
            val draft = edit?.value
            ui { scale = value }
            if (kotlin.math.abs(activity!!.resources.configuration.fontScale - value) < .01f) return
            ui { activity!!.intent.putExtra("ownedNotificationPanelFontScale", value); activity!!.recreate() }
            await("font configuration recreation missing") {
                activity !== previous && tag("node_config_save") != null &&
                    kotlin.math.abs(activity!!.resources.configuration.fontScale - value) < .01f
            }
            frames()
            check(current === edit && edit?.value == draft && edit?.closed == false) { "Font recreation changed the node draft" }
        }
        fun clickText(value: String) { await("Missing $value") { text(value) != null }; ui { check(action(text(value)!!)()) }; frames() }
        fun clickIcon(value: String) { await("Missing $value") { icon(value) != null }; ui { check(action(icon(value)!!)()) }; frames() }
        fun clickTag(value: String) { await("Missing $value") { tag(value) != null }; ui { check(action(tag(value)!!)()) }; frames() }
        fun capture(name: String) {
            runner.waitForIdleSync()
            requireNotNull(runner.uiAutomation.takeScreenshot()).also { bitmap ->
                File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }; bitmap.recycle()
            }
        }
        fun verifyScaleAndButtons(provider: String, sheet: Boolean) = ui {
            val layouts = nodes().flatMap { n -> mutableListOf<TextLayoutResult>().also { n.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(it) } }
            check(layouts.isNotEmpty() && layouts.all { kotlin.math.abs(it.layoutInput.density.fontScale - scale) < .01f }) { "Font scale did not reach $provider / $scale" }
            val saveNode = requireNotNull(tag("node_config_save"))
            val save = saveNode.boundsInWindow
            check(save.height >= saveNode.size.height - 1 && save.width >= saveNode.size.width - 1 && save.height > 0) { "Save action is clipped" }
            if (sheet) {
                val cancelNode = requireNotNull(tag("node_config_cancel"))
                val cancel = cancelNode.boundsInWindow
                check(cancel.right < save.left && cancel.height >= cancelNode.size.height - 1 && cancel.height > 0) { "Cancel/confirm order or clipping" }
            }
            geometry.put(JSONObject().put("provider", provider).put("theme", theme).put("fontScale", scale)
                .put("textLayouts", layouts.size).put("saveHeightPx", save.height).put("saveWidthPx", save.width))
        }
        fun rule(name: String) = NotificationHideRule(name, 0, "owned", false, "owned-boot", mapOf("packageName" to PACKAGE), revision = name, commandId = id)
        fun windowState(): JSONObject {
            var result = JSONObject()
            ui {
                val view = activity?.window?.decorView
                result = JSONObject().put("interactive", app.getSystemService(android.os.PowerManager::class.java).isInteractive)
                    .put("lifecycle", activity?.lifecycle?.currentState?.name)
                    .put("shown", view?.isShown).put("focus", view?.hasWindowFocus())
                    .put("windowVisibility", view?.windowVisibility).put("width", view?.width).put("height", view?.height)
                    .put("semanticsNodes", nodes().size)
                    .put("allSemanticsNodes", nodes(true).size)
                    .put("editorKey", current?.key).put("editorClosed", current?.closed)
                    .put("editorProvider", current?.value?.node?.provider)
                    .put("windowRoots", JSONArray(android.view.inspector.WindowInspector.getGlobalWindowViews().map {
                        "${it.javaClass.name}:shown=${it.isShown},focus=${it.hasWindowFocus()},size=${it.width}x${it.height}"
                    }))
            }
            return result
        }
        try {
            val original = RuleDefinition(id = id, name = "通知面板配置验证", enabled = false, automatic = true, hook = null, triggers = emptyList(), actions = emptyList())
            repo.save(original); val parent = repo.edits.open(id, original, true); runBlocking { parent.declineRecovery() }
            repo.runtime.value = runtime
            activity = runner.startActivitySync(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra("ownedNotificationPanelFontScale", 1f)) as MainActivity
            render = { activity!!.setContent {
                HukoriAppTheme(parseThemeModeOrDefault(theme)) {
                    val nav = rememberNavBackStack<Route>(Route.Editor(id, false))
                    NavDisplay(nav, onBack = {}) { entry<Route.Editor> {
                        when {
                            management -> NotificationHidingPage(vm) { management = false }
                            current != null && nodePresentation(current!!.value, null) == NodePresentation.PAGE ->
                                NodeConfigurationPage(vm, current!!, { current = null }, { current = null }, {})
                            else -> Scaffold { Text("通知面板配置验证"); NodeConfigurationSheet(vm, current) { current = null } }
                        }
                    } }
                }
            } }
            ui { render!!.invoke() }
            await("owned test window did not become visible/resumed") {
                activity!!.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED) &&
                    activity!!.window.decorView.isShown && activity!!.window.decorView.hasWindowFocus() &&
                    app.getSystemService(android.os.PowerManager::class.java).isInteractive && nodes().isNotEmpty()
            }
            File(dir, "startup-window.json").writeText(windowState().toString(2))
            for (definition in NotificationHiding.definitions + NotificationPanels.definitions) {
                val provider = definition.script!!.provider
                val arguments = if (provider == NotificationHiding.RESTORE) mapOf("hideId" to JsonPrimitive("owned-rule")) else emptyMap()
                val fragment = NodeFragment(definition.kind, node = definition.script!!.copy(id = UUID.randomUUID().toString(), configuration = arguments))
                val before = parent.working.value
                val edit = repo.edits.beginNode(id, fragment, InsertionTarget(definition.kind))
                ui { current = edit; management = false }
                await("form $provider") { tag("node_config_save") != null }; frames()
                for (font in listOf(1f, 1.4f)) for (mode in listOf("LIGHT", "DARK", "MONET_LIGHT", "MONET_DARK")) {
                    setFont(font); ui { theme = mode }; frames()
                    verifyScaleAndButtons(provider, nodePresentation(fragment, null) == NodePresentation.SHEET)
                    capture("$provider-$mode-$font")
                }
                setFont(1f)
                if (provider == NotificationHiding.RESTORE) {
                    val samples = JSONArray(); val done = CountDownLatch(1)
                    ui {
                        var count = 0
                        Choreographer.getInstance().postFrameCallback(object : Choreographer.FrameCallback {
                            override fun doFrame(time: Long) {
                                samples.put(JSONObject().put("frame", count).put("frameTimeNanos", time)
                                    .put("dialogHeight", tag("node_configuration_dialog")?.size?.height ?: 0)
                                    .put("fieldHeight", tag("reference_input_隐藏标识")?.boundsInWindow?.height ?: 0f))
                                if (count++ == 0) edit.update(fragment.copy(node = fragment.node!!.copy(configuration = arguments + ("restoreScope" to JsonPrimitive("ALL")))))
                                if (count < 48) Choreographer.getInstance().postFrameCallback(this) else done.countDown()
                            }
                        })
                    }
                    check(done.await(5, TimeUnit.SECONDS)); await("Restore-all retained hidden id field") { tag("reference_input_隐藏标识") == null }
                    val heights = (0 until samples.length()).map { samples.getJSONObject(it).getDouble("dialogHeight") }
                    check(heights.first() > heights.last() + 10) { "Restore scope did not change dialog height" }
                    check(heights.any { it > heights.last() + 1 && it < heights.first() - 1 }) { "Restore scope skipped intermediate geometry" }
                    motion.put(JSONObject().put("provider", provider).put("frames", samples)
                        .put("scope", "Choreographer-observed layout sequence; pixel/frame compositing not asserted"))
                    ui { edit.update(fragment) }; await("Restore-id field missing") { tag("reference_input_隐藏标识") != null }; frames()
                }
                if (nodePresentation(fragment, null) == NodePresentation.SHEET) clickTag("node_config_cancel")
                else {
                    val field = "reference_input_应用包名（留空不限）"
                    await("hide input missing") { tag(field) != null }
                    ui { check(tag(field)!!.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(PACKAGE))) }
                    check(edit.modified)
                    clickIcon("返回"); await("dirty page discard dialog missing") { tag("node_discard_confirm") != null }
                    clickText("继续编辑"); check(!edit.closed)
                    clickIcon("返回"); clickTag("node_discard_confirm")
                }
                await("cancel did not exit") { current == null }; check(parent.working.value == before)
                val save = repo.edits.beginNode(id, fragment, InsertionTarget(definition.kind))
                ui { current = save }; await("save form") { tag("node_config_save") != null }; clickTag("node_config_save")
                await("save did not exit") { current == null }
                check((parent.working.value.actions + parent.working.value.conditions).count { it.provider == provider } == 1)
                check(repo.getRule(id).actions.isEmpty() && repo.getRule(id).conditions.isEmpty())
                checks.put("$provider:four_themes_two_font_scales_cancel_and_confirm_parent_draft_only")
                runner.sendStatus(0, Bundle().apply { putString("form", provider) })
            }
            ui { management = true; scale = 1f; theme = "LIGHT" }
            await("empty management") { text("没有隐藏规则") != null }; capture("management-empty")
            for (mode in listOf("LIGHT", "DARK", "MONET_LIGHT", "MONET_DARK")) {
                ui { theme = mode }; runtime.rules = listOf(rule("owned-one"), rule("owned-two")); clickIcon("刷新隐藏规则")
                await("rules missing") { text("owned-one") != null && text("owned-two") != null }; capture("management-$mode")
                clickIcon("恢复此规则的通知"); await("confirmation missing") { text("确认") != null }; capture("confirmation-$mode")
                clickText("取消"); check(runtime.restores.get() == 0)
            }
            clickIcon("恢复此规则的通知"); clickText("确认")
            await("single restore not refreshed") { runtime.restores.get() == 1 && text("owned-one") == null && text("owned-two") != null }
            clickIcon("恢复全部通知"); clickText("取消"); check(runtime.restores.get() == 1)
            clickIcon("恢复全部通知"); clickText("确认")
            await("restore-all not refreshed") { runtime.restores.get() == 2 && text("没有隐藏规则") != null }
            checks.put("management:empty_one_many_four_themes_single_all_confirm_cancel")
            runtime.rules = listOf(rule("legacy-source-owned").copy(commandId = ""), rule("deleted-source-owned").copy(commandId = "deleted-command-owned"))
            clickIcon("刷新隐藏规则")
            await("legacy and deleted sources missing") {
                val labels = nodes().flatMap { n -> n.config.getOrElse(SemanticsProperties.Text) { emptyList() } }.map { it.text }
                labels.any { it.contains("旧规则未记录来源") } && labels.any { it.contains("已删除或不在当前列表（deleted-command-owned）") }
            }
            capture("management-source-fallbacks")
            runtime.rules = listOf(rule("restore-failure-owned")); clickIcon("刷新隐藏规则")
            await("source command missing") { nodes().any { n -> n.config.getOrElse(SemanticsProperties.Text) { emptyList() }.any { it.text.contains("来源指令：通知面板配置验证") } } && text("restore-failure-owned") != null }
            runtime.restoreFailure = true
            clickIcon("恢复此规则的通知"); clickText("确认")
            await("restore failure must retain rule") { runtime.restores.get() == 3 && text("隐藏规则恢复测试失败") != null && text("restore-failure-owned") != null }
            capture("management-restore-failure")
            check(runtime.rules.size == 1)
            runtime.restoreFailure = false
            clickIcon("恢复此规则的通知"); clickText("确认")
            await("explicit restore retry") { runtime.restores.get() == 4 && text("没有隐藏规则") != null && text("隐藏规则恢复测试失败") == null }
            checks.put("management:command_source_restore_failure_retains_rule_and_explicit_retry")
            runtime.failure = true; clickIcon("刷新隐藏规则")
            await("missing read failure") { text("隐藏规则读取测试失败") != null }; capture("management-read-failure")
            runtime.failure = false
            runtime.rules = listOf(rule("stale-runtime")); runtime.gate = CountDownLatch(1); runtime.started = CountDownLatch(1)
            clickIcon("刷新隐藏规则"); check(runtime.started.await(3, TimeUnit.SECONDS))
            val next = Runtime(repo).apply { rules = listOf(rule("new-runtime")) }
            ui { repo.runtime.value = next }; runtime.gate!!.countDown(); runtime.gate = null
            await("runtime replacement") { text("new-runtime") != null && text("stale-runtime") == null }
            clickIcon("恢复此规则的通知")
            // Exercise a pending gesture through the owned window. A retained semantics OnClick
            // cannot be called after detach: Compose reads CompositionLocal before our callback.
            var confirmX = 0f; var confirmY = 0f
            var downTime = 0L
            fun pointer(kind: Int) = ui {
                if (kind == MotionEvent.ACTION_DOWN) downTime = SystemClock.uptimeMillis()
                val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), kind, confirmX, confirmY, 0)
                event.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
                try {
                    val handled = activity!!.window.decorView.dispatchTouchEvent(event)
                    if (kind == MotionEvent.ACTION_DOWN) check(handled) { "Owned window rejected pointer down" }
                } finally { event.recycle() }
            }
            ui {
                val target = generateSequence(requireNotNull(text("确认"))) { it.parent }
                    .first { it.config.contains(SemanticsActions.OnClick) }
                confirmX = target.boundsInWindow.center.x; confirmY = target.boundsInWindow.center.y
                geometry.put(JSONObject().put("case", "management-confirm-cancelled-press")
                    .put("xPx", confirmX).put("yPx", confirmY))
            }
            capture("management-confirm-before-press")
            pointer(MotionEvent.ACTION_DOWN); frames(2); capture("management-confirm-pressed")
            ui { management = false }
            await("disposed confirmation retained semantics") { text("确认") == null }
            pointer(MotionEvent.ACTION_UP); frames(); capture("management-confirm-after-dispose")
            check(next.restores.get() == 0)
            checks.put("management:read_failure_runtime_replacement_and_disposed_confirmation_cancelled_press_no_write")
            runBlocking { parent.discard() }
            File(dir, "result.json").writeText(JSONObject().put("checks", checks).put("geometry", geometry).put("motion", motion).put("failed", 0)
                .put("scope", "owned disabled drafts, real app UI and local fake runtime; no system notification/panel effect").toString(2))
            runner.finish(Activity.RESULT_OK, Bundle().apply { putString("stream", "HUKORI_NOTIFICATION_PANEL_UI passed=${checks.length()} failed=0"); putString("artifacts", dir.path) })
        } catch (failure: Throwable) {
            runCatching { File(dir, "failure-window.json").writeText(windowState().toString(2)) }
            runCatching { var dump = ""; ui { dump = nodes(true).joinToString("\n") { "${it.size} ${it.config}" } }
                File(dir, "failure-semantics.txt").writeText(dump) }
            runCatching { capture("failure") }
            File(dir, "result.json").writeText(JSONObject().put("checks", checks).put("geometry", geometry).put("motion", motion).put("failed", 1).put("error", failure.stackTraceToString()).toString(2))
            runner.finish(Activity.RESULT_CANCELED, Bundle().apply { putString("stack", failure.stackTraceToString()); putString("artifacts", dir.path) })
        } finally {
            app.unregisterActivityLifecycleCallbacks(life)
            runtime.gate?.countDown()
            current?.let { runCatching { runBlocking { it.discard() } } }
            repo.runtime.value = null; ui { activity?.finish() }; repo.delete(id)
        }
    }
}
