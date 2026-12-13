package com.hewei.hukori.validation

import android.app.Activity
import android.app.Application
import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.view.Choreographer
import android.view.inspector.WindowInspector
import androidx.activity.compose.setContent
import androidx.compose.runtime.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.AnnotatedString
import com.hewei.hukori.*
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
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.Text

/** Form and draft checks in an independent package with a fake backend; no trigger activation. */
object TouchIdleUiChecks {
    const val PACKAGE = "com.hewei.hukori.touchidle.editorcheck"
    @JvmStatic fun startup(runner: Instrumentation) {
        check(runner.targetContext.packageName == PACKAGE)
        Thread.setDefaultUncaughtExceptionHandler { _, error ->
            runCatching { File(runner.targetContext.cacheDir, "touch-idle-ui-uncaught.txt").writeText(error.stackTraceToString()) }
            Runtime.getRuntime().halt(2)
        }
    }
    @JvmStatic fun run(runner: Instrumentation) {
        check(runner.targetContext.packageName == PACKAGE)
        val app = runner.targetContext.applicationContext as HukoriApplication
        val repo = app.repository; val vm = HukoriViewModel(app)
        val dir = File(app.getExternalFilesDir(null), "touch-idle-ui-${System.currentTimeMillis()}").apply { mkdirs() }
        val results = JSONArray()
        var activity: MainActivity? = null
        var installContent: (() -> Unit)? = null
        val life = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(value: Activity) { if(value is MainActivity && value !== activity) { activity = value; installContent?.invoke() } }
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
        val rule = RuleDefinition(id = "touch-idle-ui-${UUID.randomUUID()}", name = "无操作界面验证", enabled = false, automatic = true, hook = null, actions = emptyList())
        var parent: CommandEditSession? = null
        fun ui(block: () -> Unit) { var error: Throwable? = null; runner.runOnMainSync { try { block() } catch(t: Throwable) { error = t } }; error?.let { throw it } }
        fun frames(count: Int = 48) {
            val done = CountDownLatch(1)
            ui { var left = count; val callback = object : Choreographer.FrameCallback {
                override fun doFrame(time: Long) { if(--left == 0) done.countDown() else Choreographer.getInstance().postFrameCallback(this) }
            }; Choreographer.getInstance().postFrameCallback(callback) }
            check(done.await(8, TimeUnit.SECONDS)); runner.waitForIdleSync()
        }
        fun nodes(): List<SemanticsNode> {
            fun owner(view: android.view.View): SemanticsOwner? {
                if(view.javaClass.name == "androidx.compose.ui.platform.AndroidComposeView") return view.javaClass.getMethod("getSemanticsOwner").invoke(view) as SemanticsOwner
                if(view is android.view.ViewGroup) repeat(view.childCount) { owner(view.getChildAt(it))?.let { return it } }; return null
            }
            return WindowInspector.getGlobalWindowViews().filter { it.isShown }.flatMap { owner(it)?.getAllSemanticsNodes(false).orEmpty() }
                .filter { it.boundsInWindow.width > 0 && it.boundsInWindow.height > 0 }
        }
        fun clickTag(tag: String) { ui { check(nodes().single { it.config.getOrElse(SemanticsProperties.TestTag) { "" } == tag }.config[SemanticsActions.OnClick].action!!.invoke()) }; frames() }
        fun clickText(text: String) {
            ui {
                var node = nodes().last { it.config.getOrElse(SemanticsProperties.Text) { emptyList() }.any { value -> value.text == text } }
                while(!node.config.contains(SemanticsActions.OnClick)) node = requireNotNull(node.parent)
                check(node.config[SemanticsActions.OnClick].action!!.invoke())
            }; frames()
        }
        fun capture(id: String) {
            check(activity!!.getSystemService(android.os.PowerManager::class.java).isInteractive)
            val screenshot = requireNotNull(runner.uiAutomation.takeScreenshot())
            try { File(dir,"$id.png").outputStream().use { screenshot.compress(Bitmap.CompressFormat.PNG,100,it) } } finally { screenshot.recycle() }
            ui {
                val visible = nodes()
                val layouts = mutableListOf<TextLayoutResult>()
                visible.forEach { it.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(layouts) }
                check(layouts.isNotEmpty() && layouts.all { kotlin.math.abs(it.layoutInput.density.fontScale - scale) < .01f }) { "Actual dialog font scale differs: $id" }
                File(dir,"$id-semantics.txt").writeText(visible.joinToString("\n") { "${it.boundsInWindow} ${it.config}" })
                check(visible.any { it.config.getOrElse(SemanticsProperties.TestTag) { "" } == "node_config_save" })
                val rows = visible.filter { it.config.getOrElse(PreferenceContourKey) { "" } == "row" }.sortedBy { it.boundsInWindow.top }
                check(visible.count { it.config.getOrElse(DescriptionBlock) { false } } == 1) { "Duplicate explanation blocks: $id" }
                check(rows.size >= 2)
                check(kotlin.math.abs(rows[0].boundsInWindow.bottom - rows[1].boundsInWindow.top) <= 1f) { "Consecutive choices have a gap" }
            }
            results.put(JSONObject().put("id",id).put("theme",theme).put("fontScale",scale))
        }
        fun open(component: Boolean = false): NodeEditSession {
            val trigger = if(component) TriggerInstance(component=CapabilityRef(TouchIdleTriggers.definition.id,1)) else TriggerInstance(spec=TriggerSpec(TouchIdleTriggers.ID))
            val session = repo.edits.beginNode(rule.id,NodeFragment(CapabilityKind.TRIGGER,trigger=trigger),InsertionTarget(CapabilityKind.TRIGGER))
            ui { edit = session }; frames(); return session
        }
        app.registerActivityLifecycleCallbacks(life)
        try {
            repo.save(rule); parent = repo.edits.open(rule.id,rule,true); runBlocking { parent!!.declineRecovery() }
            repo.runtime.value = EditorUiChecks.FakeRuntime(repo).apply { protocol = com.hewei.hukori.ipc.Protocol.RUNTIME_VERSION
                deviceState = DeviceCapabilityState(displays=listOf(DeviceDisplay("physical:1","测试主屏",0,1,true,true))) }
            installContent = {
                activity!!.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                activity!!.setShowWhenLocked(true); activity!!.setTurnScreenOn(true)
                activity!!.setContent { HukoriAppTheme(parseThemeModeOrDefault(theme)) {
                    Scaffold { Text("无操作界面验证") }
                    NodeConfigurationSheet(vm,edit) { edit = null }
                } }
            }
            fun startFont(font: Float) {
                if(activity != null) { ui { activity!!.finish() };frames();activity=null }
                ui { scale=font }
                runner.startActivitySync(Intent(app,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra("ownedTouchIdleFontScale",font));frames()
            }
            for(font in listOf(1f,1.6f)) {
                startFont(font)
                for(mode in listOf("LIGHT","DARK","MONET_LIGHT","MONET_DARK")) {
                ui { theme=mode }; frames()
                for(component in listOf(false,true)) {
                    val before=parent!!.working.value;val session=open(component)
                    val resolved = CapabilityRules.resolve(rule.copy(triggers=listOf(requireNotNull(session.value.trigger))),repo::capability)
                    check(TouchIdleTriggers.parse(resolved.triggerInstances().single().spec).thresholdMillis==600_000L)
                    capture("$mode-$font-$component"); clickTag("node_config_cancel")
                    check(session.closed && parent!!.working.value==before)
                }
            }
            }
            startFont(1f)
            ui { theme="LIGHT" }; frames()
            val changed=open();clickText("时间单位");clickText("小时")
            ui { val field=nodes().single { it.config.contains(SemanticsActions.SetText) };check(field.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("1"))) };frames()
            check(TouchIdleTriggers.parse(changed.value.trigger!!.spec).thresholdMillis==3_600_000L)
            clickText("屏幕范围");clickText("指定屏幕");capture("selected-scope")
            clickText("屏幕范围");clickText("全部物理屏幕")
            clickTag("node_config_save")
            check(changed.closed && parent!!.working.value.triggerInstances().size==1)
            check(repo.getRule(rule.id).triggerInstances().isEmpty()) { "Child confirmation published parent" }
            check(TouchIdleTriggers.parse(parent!!.working.value.triggerInstances().single().spec).thresholdMillis==3_600_000L)
            results.put(JSONObject().put("id","unit-scope-edit-confirm-child-only"))
            File(dir,"result.json").writeText(JSONObject().put("passed",true).put("checks",results)
                .put("limitations","No system activation, IME/rotation, pixel press, plain appearance or frame timing acceptance").toString(2))
            runner.finish(Activity.RESULT_OK,Bundle().apply { putString("stream","HUKORI_TOUCH_IDLE_UI passed=${results.length()} directory=$dir") })
        } catch(t: Throwable) {
            File(dir,"failure.txt").writeText(t.stackTraceToString())
            runner.finish(Activity.RESULT_CANCELED,Bundle().apply { putString("stream","HUKORI_TOUCH_IDLE_UI FAILED $dir\n${t.stackTraceToString()}") })
        } finally {
            app.unregisterActivityLifecycleCallbacks(life)
            runCatching { runBlocking { edit?.let { if(!it.closed)it.discard() };parent?.discard() } }
            runCatching { ui { edit=null;activity?.finish() } }
            repo.runtime.value=null;runCatching { repo.deleteRules(setOf(rule.id)) }
        }
    }
}
