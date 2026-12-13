package com.hewei.hukori.validation

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import androidx.activity.compose.setContent
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
import com.hewei.hukori.*
import com.hewei.hukori.data.*
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.*
import com.hewei.hukori.ui.design.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import java.io.File
import java.util.UUID
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.nav.core.*

/** All edits are isolated in this package. No system backend, hardware actions, or rules are enabled. */
object ConnectivityUiChecks {
    @JvmStatic fun run(runner: Instrumentation) {
        check(runner.targetContext.packageName in setOf("com.hewei.hukori.connectivity.editorcheck", "com.hewei.hukori.connectivityreuse.editorcheck"))
        val app = runner.targetContext.applicationContext as HukoriApplication
        val repo = app.repository
        val dir = File(app.getExternalFilesDir(null), "connectivity-${System.currentTimeMillis()}").apply { mkdirs() }
        val results = mutableListOf<String>()
        var activity: MainActivity? = null
        var current by mutableStateOf<NodeEditSession?>(null)
        var theme by mutableStateOf("LIGHT")
        var large by mutableStateOf(false)
        val id = "connectivity-ui-${UUID.randomUUID()}"
        val rule = RuleDefinition(id = id, name = "连接能力配置验证", enabled = false, hook = null, automatic = true, triggers = emptyList(), actions = emptyList())
        val vm = HukoriViewModel(app)
        fun ui(block: () -> Unit) { var error: Throwable? = null; runner.runOnMainSync { try { block() } catch(t: Throwable) { error = t } }; error?.let { throw it } }
        fun nodes(): List<SemanticsNode> {
            fun owner(view: android.view.View): SemanticsOwner? {
                if(view.javaClass.name == "androidx.compose.ui.platform.AndroidComposeView") return view.javaClass.getMethod("getSemanticsOwner").invoke(view) as SemanticsOwner
                if(view is android.view.ViewGroup) repeat(view.childCount) { owner(view.getChildAt(it))?.let { return it } }
                return null
            }
            return android.view.inspector.WindowInspector.getGlobalWindowViews().filter { it.isShown }.flatMap { owner(it)?.getAllSemanticsNodes(mergingEnabled = false).orEmpty() }
                .filter { n -> generateSequence(n.parent) { it.parent }.none { it.config.isClearingSemantics } }
        }
        fun tag(value: String) = nodes().firstOrNull { it.config.getOrElse(SemanticsProperties.TestTag) { "" } == value }
        fun waitFor(label: String, check: () -> Boolean) {
            val deadline = SystemClock.uptimeMillis() + 12000
            while(true) { var ready = false; ui { ready = check() }; if(ready) return; check(SystemClock.uptimeMillis() < deadline) { label }; SystemClock.sleep(60) }
        }
        fun clickTag(value: String) { waitFor("Missing $value") { tag(value) != null }; ui { check(tag(value)!!.config[SemanticsActions.OnClick].action?.invoke() == true) }; SystemClock.sleep(180) }
        fun text(value: String) = nodes().firstOrNull { it.config.getOrElse(SemanticsProperties.Text) { emptyList() }.any { t -> t.text == value } }
        fun clickText(value: String) {
            waitFor("Missing text $value") { text(value) != null }
            ui { var node = requireNotNull(text(value)); while(!node.config.contains(SemanticsActions.OnClick)) node = requireNotNull(node.parent); check(node.config[SemanticsActions.OnClick].action?.invoke() == true) }
            SystemClock.sleep(220)
        }
        fun capture(name: String) { runner.waitForIdleSync(); SystemClock.sleep(220); runner.uiAutomation.takeScreenshot()?.let { image -> File(dir,"$name.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG,100,it) }; image.recycle() } }
        fun cancel(edit: NodeEditSession) {
            if(nodePresentation(edit.value, null) == NodePresentation.SHEET) clickTag("node_config_cancel")
            else {
                runner.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                waitFor("page discard missing") { tag("node_discard_confirm") != null }
                clickTag("node_discard_confirm")
            }
            waitFor("cancel did not close") { current == null }
        }
        try {
            repo.save(rule)
            val parent = repo.edits.open(id, rule, true)
            runBlocking { parent.declineRecovery() }
            repo.runtime.value = EditorUiChecks.FakeRuntime(repo).apply { protocol = 28 }
            activity = runner.startActivitySync(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            ui {
                activity!!.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                activity!!.setTurnScreenOn(true); activity!!.setShowWhenLocked(true)
                activity!!.setContent {
                    val density = LocalDensity.current
                    CompositionLocalProvider(LocalDensity provides Density(density.density, if(large) 1.4f else 1f)) {
                        HukoriAppTheme(parseThemeModeOrDefault(theme)) {
                            val nav = rememberNavBackStack<Route>(Route.Editor(id, false))
                            NavDisplay(nav, onBack = {}) { entry<Route.Editor> {
                                val edit = current
                                if(edit != null && nodePresentation(edit.value, null) == NodePresentation.PAGE)
                                    NodeConfigurationPage(vm, edit, { current = null }, { current = null }, {})
                                else Scaffold { Text("连接能力配置验证"); NodeConfigurationSheet(vm, edit) { current = null } }
                            } }
                        }
                    }
                }
            }
            for(d in ConnectivityCapabilities.definitions) {
                val provider = requireNotNull(d.script).provider
                val fragment = NodeFragment(d.kind, node = d.script!!.copy(id = UUID.randomUUID().toString(), outputKey = "kept", continueOnError = true))
                val before = parent.working.value
                var edit = repo.edits.beginNode(id, fragment, InsertionTarget(d.kind))
                ui { current = edit }
                waitFor("configuration missing") { tag("node_config_save") != null }
                val field = d.parameters.first()
                val chosen = field.choices.last()
                clickText(field.label); clickText(ConnectivityCapabilities.label(provider, field.key, chosen))
                ui { check(edit.value.node!!.configuration[field.key] == JsonPrimitive(chosen)); edit.validate() }
                cancel(edit)
                check(parent.working.value == before)
                results += "$provider:new_cancel"

                edit = repo.edits.beginNode(id, fragment, InsertionTarget(d.kind))
                ui { current = edit }
                waitFor("configuration reopen missing") { tag("node_config_save") != null }
                clickText(field.label); clickText(ConnectivityCapabilities.label(provider, field.key, chosen))
                if(provider in ConnectivityCapabilities.connections) {
                    ui {
                        val input = nodes().first { it.config.contains(SemanticsActions.SetText) }
                        check(input.config[SemanticsActions.SetText].action?.invoke(AnnotatedString("测试设备\n工作网络")) == true)
                    }
                }
                if(provider.contains("mobile_data")) {
                    clickText("SIM 范围"); clickText("指定 SIM 卡槽"); clickText("卡槽"); clickText("SIM 2")
                }
                capture(provider.replace('.', '-') + "-light")
                clickTag("node_config_save")
                waitFor("save did not close") { current == null }
                val saved = (parent.working.value.actions + parent.working.value.conditions).single { it.provider == provider }
                check(saved.outputKey == "kept" && saved.continueOnError)
                check(saved.configuration[field.key] == JsonPrimitive(chosen))
                check(repo.getRule(id).actions.isEmpty() && repo.getRule(id).conditions.isEmpty())
                results += "$provider:confirm_parent_only"

                ui { theme = "MONET_DARK"; large = true }
                val existing = repo.edits.beginNode(id, NodeFragment(d.kind, node = saved))
                ui { current = existing }
                waitFor("existing configuration missing") { tag("node_config_save") != null }
                ui { existing.update(existing.value.copy(node = saved.copy(configuration = saved.configuration + (field.key to JsonPrimitive(field.choices.first()))))) }
                capture(provider.replace('.', '-') + "-monet-dark-large")
                for(mode in listOf("DARK", "MONET_LIGHT")) {
                    ui { theme = mode; large = false }
                    capture(provider.replace('.', '-') + "-" + mode.lowercase())
                }
                if(provider in ConnectivityCapabilities.connections) ui {
                    val input = nodes().first { it.config.contains(SemanticsActions.SetSelection) }
                    check(input.config[SemanticsActions.SetSelection].action?.invoke(0, 2, false) == true)
                }
                cancel(existing)
                check((parent.working.value.actions + parent.working.value.conditions).single { it.id == saved.id } == saved)
                results += "$provider:existing_cancel_four_themes"
                ui { theme = "LIGHT"; large = false }
            }
            check(parent.working.value.actions.size == 7 && parent.working.value.conditions.size == 11)
            Wire.validateRule(parent.working.value)
            check(CommandTransfer.parse(CommandTransfer.export(listOf(parent.working.value))).issues.isEmpty())
            File(dir, "results.json").writeText(Wire.json.encodeToString(results))
            runner.finish(Activity.RESULT_OK, Bundle().apply { putString("stream", "HUKORI_CONNECTIVITY_UI passed=${results.size} failed=0"); putString("directory", dir.absolutePath) })
        } catch(t: Throwable) {
            capture("failure")
            File(dir, "failure.txt").writeText(android.util.Log.getStackTraceString(t))
            runner.finish(Activity.RESULT_CANCELED, Bundle().apply { putString("stream", "HUKORI_CONNECTIVITY_UI passed=${results.size} failed=1\n${android.util.Log.getStackTraceString(t)}"); putString("directory", dir.absolutePath) })
        } finally {
            current?.let { runCatching { runBlocking { it.discard() } } }
            ui { activity?.finish() }
            repo.delete(id)
        }
    }
}
