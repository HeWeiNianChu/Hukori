package com.hewei.hukori.validation

import android.app.Application
import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.view.Choreographer
import android.view.inspector.WindowInspector
import androidx.activity.compose.setContent
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.semantics.*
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
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.Text

/** Isolated app-action editor; the runtime is fake and no application/system action executes. */
object ApplicationActionUiChecks {
    const val PACKAGE = "com.hewei.hukori.appactions.editorcheck"
    @JvmStatic fun startup(runner: Instrumentation) {
        check(runner.targetContext.packageName == PACKAGE)
        Thread.setDefaultUncaughtExceptionHandler { _, error ->
            runCatching { File(runner.targetContext.cacheDir, "app-actions-ui-uncaught.txt").writeText(error.stackTraceToString()) }
            Runtime.getRuntime().halt(2)
        }
    }
    @JvmStatic fun run(runner: Instrumentation) {
        check(runner.targetContext.packageName == PACKAGE)
        val app = runner.targetContext.applicationContext as HukoriApplication
        val repo = app.repository; val vm = HukoriViewModel(app)
        val dir = File(app.getExternalFilesDir(null), "app-actions-ui-${System.currentTimeMillis()}").apply { mkdirs() }
        val results = JSONArray()
        var activity: MainActivity? = null
        var installContent: (() -> Unit)? = null
        val life = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(value: Activity) {
                if(value is MainActivity && value !== activity) { activity = value; installContent?.invoke() }
            }
            override fun onActivityCreated(value: Activity, state: Bundle?) {}
            override fun onActivityStarted(value: Activity) {}
            override fun onActivityPaused(value: Activity) {}
            override fun onActivityStopped(value: Activity) {}
            override fun onActivitySaveInstanceState(value: Activity, state: Bundle) {}
            override fun onActivityDestroyed(value: Activity) {}
        }
        var edit by mutableStateOf<NodeEditSession?>(null)
        var theme by mutableStateOf("LIGHT")
        var scale by mutableFloatStateOf(1f)
        var picker by mutableStateOf<String?>(null)
        val rule = RuleDefinition(id = "app-actions-ui-${UUID.randomUUID()}", name = "应用动作界面验证", enabled = false, automatic = false, hook = null, actions = emptyList())
        var parent: CommandEditSession? = null
        fun ui(block: () -> Unit) { var error: Throwable? = null; runner.runOnMainSync { try { block() } catch(t: Throwable) { error = t } }; error?.let { throw it } }
        fun frames(count: Int = 48) {
            val latch = CountDownLatch(1)
            ui { var remaining = count
                val callback = object : Choreographer.FrameCallback { override fun doFrame(time: Long) {
                    if(--remaining == 0) latch.countDown() else Choreographer.getInstance().postFrameCallback(this)
                } }; Choreographer.getInstance().postFrameCallback(callback)
            }
            check(latch.await(8, TimeUnit.SECONDS)); runner.waitForIdleSync()
        }
        fun nodes(): List<SemanticsNode> {
            fun owner(view: android.view.View): SemanticsOwner? {
                if(view.javaClass.name == "androidx.compose.ui.platform.AndroidComposeView") return view.javaClass.getMethod("getSemanticsOwner").invoke(view) as SemanticsOwner
                if(view is android.view.ViewGroup) repeat(view.childCount) { owner(view.getChildAt(it))?.let { return it } }
                return null
            }
            return WindowInspector.getGlobalWindowViews().filter { it.isShown }.flatMap { owner(it)?.getAllSemanticsNodes(false).orEmpty() }
                .filter { it.boundsInWindow.width > 0 && it.boundsInWindow.height > 0 }
        }
        fun clickTag(tag: String) { ui { val target = nodes().single { it.config.getOrElse(SemanticsProperties.TestTag) { "" } == tag }; check(target.config[SemanticsActions.OnClick].action!!.invoke()) }; frames() }
        fun capture(id: String) {
            val screenshot = requireNotNull(runner.uiAutomation.takeScreenshot())
            try { File(dir, "$id.png").outputStream().use { screenshot.compress(Bitmap.CompressFormat.PNG, 100, it) } } finally { screenshot.recycle() }
        }
        fun open(def: CapabilityDefinition, component: Boolean = false, values: Map<String, JsonPrimitive> = emptyMap()): NodeEditSession {
            val fragment = NodeFragment(def.kind, node = if(component) ScriptNode(component = CapabilityRef(def.id, def.version, values))
                else def.script!!.copy(id = UUID.randomUUID().toString(), configuration = values))
            val session = repo.edits.beginNode(rule.id, fragment, InsertionTarget(def.kind))
            ui { edit = session }; frames()
            return session
        }
        fun inspect(id: String) {
            capture(id)
            val geometry = JSONArray()
            ui {
                val visible = nodes()
                File(dir, "$id-semantics.txt").writeText(visible.joinToString("\n") { "${it.boundsInWindow} ${it.config}" })
                check(visible.any { it.config.getOrElse(SemanticsProperties.TestTag) { "" } == "node_config_save" || it.config.getOrElse(SemanticsProperties.ContentDescription) { emptyList() }.contains("保存节点") }) { "Save control missing: $id" }
                val rows = visible.filter { it.config.getOrElse(PreferenceContourKey) { "" } == "row" }.sortedBy { it.boundsInWindow.top }
                for(row in rows) {
                    val b = row.boundsInWindow
                    geometry.put(JSONObject().put("left", b.left).put("top", b.top).put("right", b.right).put("bottom", b.bottom))
                }
            }
            capture(id); results.put(JSONObject().put("id", id).put("theme", theme).put("fontScale", scale).put("rows", geometry))
        }
        fun dismiss(session: NodeEditSession) {
            runBlocking { if(!session.closed) session.discard() }; ui { edit = null; picker = null }; frames()
        }
        app.registerActivityLifecycleCallbacks(life)
        try {
            repo.save(rule); parent = repo.edits.open(rule.id, rule, true); runBlocking { parent!!.declineRecovery() }
            repo.runtime.value = EditorUiChecks.FakeRuntime(repo).apply { protocol = com.hewei.hukori.ipc.Protocol.RUNTIME_VERSION }
            installContent = {
                activity!!.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                activity!!.setShowWhenLocked(true); activity!!.setTurnScreenOn(true)
                activity!!.setContent {
                    HukoriAppTheme(parseThemeModeOrDefault(theme)) {
                        val density = LocalDensity.current
                        CompositionLocalProvider(LocalDensity provides Density(density.density, scale), LocalOpenApplicationPicker provides { picker = it }) {
                            val current = edit
                            if(picker != null) ApplicationPickerPage(vm, picker!!, back = { picker = null })
                            else if(current != null && nodePresentation(current.value, current.value.component?.let(repo::cachedCapability)) == NodePresentation.PAGE)
                                NodeConfigurationPage(vm, current, back = { edit = null }, saved = { edit = null }, open = {})
                            else Scaffold { Text("应用动作界面验证", Modifier.fillMaxSize()) }
                            NodeConfigurationSheet(vm, current?.takeIf { nodePresentation(it.value, it.value.component?.let(repo::cachedCapability)) == NodePresentation.SHEET }, visible = picker == null) { edit = null }
                        }
                    }
                }
            }
            runner.startActivitySync(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            frames()
            val definitions = ApplicationActions.definitions
            for(font in listOf(1f, 1.6f)) for(mode in listOf("LIGHT", "DARK", "MONET_LIGHT", "MONET_DARK")) {
                ui { theme = mode; scale = font }; frames()
                for(def in definitions) {
                    val before = parent!!.working.value
                    val session = open(def)
                    inspect("${def.script!!.provider}-$mode-$font")
                    if(nodePresentation(session.value, def) == NodePresentation.SHEET) {
                        clickTag("node_config_cancel"); check(session.closed)
                    } else dismiss(session)
                    check(parent!!.working.value == before) { "Cancelling published a node: ${def.id}" }
                }
            }
            ui { theme = "LIGHT"; scale = 1f }
            val variants = listOf(
                ApplicationActions.DELAY to mapOf("mode" to JsonPrimitive("WAKEUP"), "unit" to JsonPrimitive("MS"), "duration" to JsonPrimitive("0")),
                ApplicationActions.FINISH_ACTIVITY to mapOf("packageName" to JsonPrimitive(PACKAGE), "activityClass" to JsonPrimitive("com.hewei.hukori.MainActivity"), "selection" to JsonPrimitive("ALL")),
                ApplicationActions.CLEAR_BACKGROUND to mapOf("excludedPackages" to JsonPrimitive(PACKAGE), "keepAudio" to JsonPrimitive("NO")))
            variants.forEachIndexed { index, (provider, values) ->
                val def = requireNotNull(SystemControls.definition(provider)); val session = open(def, values = values)
                inspect("variant-$index"); dismiss(session)
            }
            val targetDef = requireNotNull(SystemControls.definition(ApplicationActions.CLEAR_CACHE))
            val backNode = open(targetDef, values = mapOf("packages" to JsonPrimitive(PACKAGE)))
            fun ownedBack() {
                ui { check(activity?.hasWindowFocus() == true) { "Owned editor lost focus" } }
                runner.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK); frames()
            }
            ui { picker = backNode.key }; frames(); ownedBack()
            ui { check(picker == null) { "Unchanged selection did not close on back" } }
            check(!backNode.closed && backNode.value.node!!.configuration["packages"] == JsonPrimitive(PACKAGE))
            ui { picker = backNode.key }; frames()
            ui {
                val field = nodes().first { it.config.getOrElse(SemanticsProperties.EditableText) { androidx.compose.ui.text.AnnotatedString("") }.text == PACKAGE }
                check(field.config[SemanticsActions.SetText].action!!.invoke(androidx.compose.ui.text.AnnotatedString(PACKAGE + "\napp.discarded")))
            }
            frames(); ownedBack(); clickTag("node_discard_confirm")
            ui { check(picker == null) }
            check(backNode.value.node!!.configuration["packages"] == JsonPrimitive(PACKAGE))
            dismiss(backNode); check(parent!!.working.value.actions.isEmpty())
            results.put(JSONObject().put("id", "child-system-back-unchanged-and-changed-discard"))
            val pickerNode = open(targetDef, values = mapOf("packages" to JsonPrimitive(PACKAGE)))
            ui { picker = pickerNode.key }; frames()
            ui {
                val field = nodes().first { it.config.getOrElse(SemanticsProperties.EditableText) { androidx.compose.ui.text.AnnotatedString("") }.text == PACKAGE }
                check(field.config[SemanticsActions.SetText].action!!.invoke(androidx.compose.ui.text.AnnotatedString(PACKAGE + "\napp.second")))
            }
            frames(); capture("picker-multiple")
            clickTag("application_action_picker_save")
            check(pickerNode.value.node!!.configuration["packages"] == JsonPrimitive(PACKAGE + "\napp.second"))
            check(parent!!.working.value.actions.isEmpty())
            dismiss(pickerNode); check(parent!!.working.value.actions.isEmpty())
            check(repo.getRule(rule.id).actions.isEmpty())
            results.put(JSONObject().put("id", "child-confirm-parent-discard"))
            ApplicationActions.definitions.forEach { def ->
                val before = parent!!.working.value; val session = open(def, component = true)
                inspect("component-${def.script!!.provider}"); dismiss(session); check(parent!!.working.value == before)
            }
            val def = requireNotNull(SystemControls.definition(ApplicationActions.DELAY)); val saved = open(def)
            clickTag("node_config_save"); check(saved.closed && parent!!.working.value.actions.size == 1)
            check(repo.getRule(rule.id).actions.isEmpty()) { "Node confirmation crossed parent publication boundary" }
            results.put(JSONObject().put("id", "confirmation-applies-once-parent-unpublished"))
            File(dir, "result.json").writeText(JSONObject().put("passed", true).put("checks", results).put("limitations", "No actual system effects, IME, rotation, frame timing or pixel press assertions. LocalDensity fontScale does not establish WindowDialog font scale.").toString(2))
            runner.finish(Activity.RESULT_OK, Bundle().apply { putString("stream", "HUKORI_APPLICATION_ACTION_UI passed=${results.length()} directory=$dir") })
        } catch(t: Throwable) {
            File(dir, "failure.txt").writeText(t.stackTraceToString())
            runner.finish(Activity.RESULT_CANCELED, Bundle().apply { putString("stream", "HUKORI_APPLICATION_ACTION_UI FAILED $dir\n${t.stackTraceToString()}") })
        } finally {
            app.unregisterActivityLifecycleCallbacks(life)
            runCatching { runBlocking { edit?.let { if(!it.closed) it.discard() }; parent?.discard() } }
            runCatching { ui { edit = null; activity?.finish() } }
            repo.runtime.value = null; runCatching { repo.deleteRules(setOf(rule.id)) }
        }
    }
}
