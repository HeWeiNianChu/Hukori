package com.hewei.hukori.validation

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.*
import com.hewei.hukori.MainActivity
import com.hewei.hukori.HukoriApplication
import com.hewei.hukori.data.*
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.*
import com.hewei.hukori.ui.design.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import top.yukonga.miuix.kmp.basic.*
import java.io.File
import java.util.UUID

/** Isolated UI/editor exercise; never publishes or installs a system hook. */
object PrivacyUsageUiChecks {
    @JvmStatic fun run(runner: Instrumentation) {
        check(runner.targetContext.packageName == "com.hewei.hukori.privacy.editorcheck")
        val app = runner.targetContext.applicationContext as HukoriApplication
        val repo = app.repository
        val vm = HukoriViewModel(app)
        val rule = RuleDefinition(id="privacy-owned-${UUID.randomUUID()}",name="隐私触发器验证",hook=null,automatic=true,enabled=false,triggers=emptyList())
        val dir = File(app.getExternalFilesDir(null),"privacy-ui-${System.currentTimeMillis()}").apply {mkdirs()}
        var activity: MainActivity? = null
        var current by mutableStateOf<NodeEditSession?>(null)
        var picker by mutableStateOf<String?>(null)
        fun ui(action:()->Unit) { var error:Throwable?=null;runner.runOnMainSync { try {action()} catch(t:Throwable){error=t} };error?.let{throw it} }
        fun nodes():List<SemanticsNode> {
            fun owner(view:android.view.View):SemanticsOwner? {
                if(view.javaClass.name=="androidx.compose.ui.platform.AndroidComposeView") return view.javaClass.getMethod("getSemanticsOwner").invoke(view) as SemanticsOwner
                if(view is android.view.ViewGroup) repeat(view.childCount) { owner(view.getChildAt(it))?.let{return it} }
                return null
            }
            return android.view.inspector.WindowInspector.getGlobalWindowViews().filter{it.isShown}.flatMap {owner(it)?.getAllSemanticsNodes(mergingEnabled=false).orEmpty()}
        }
        fun tag(value:String)=nodes().firstOrNull{it.config.getOrElse(SemanticsProperties.TestTag){""}==value}
        fun text(value:String)=nodes().firstOrNull{it.config.getOrElse(SemanticsProperties.Text){emptyList()}.any{it.text==value}}
        fun waitFor(label:String,condition:()->Boolean) {val until=SystemClock.uptimeMillis()+10000;while(true){var ok=false;ui{ok=condition()};if(ok)return;check(SystemClock.uptimeMillis()<until){label};SystemClock.sleep(60)}}
        fun clickNode(find:()->SemanticsNode?) {waitFor("control missing"){find()!=null};ui{
            var n=find();while(n!=null && n.config.getOrNull(SemanticsActions.OnClick)==null)n=n.parent
            check(n?.config?.getOrNull(SemanticsActions.OnClick)?.action?.invoke()==true)
        };SystemClock.sleep(250)}
        fun shot(name:String) {runner.uiAutomation.takeScreenshot()?.let{b->File(dir,"$name.png").outputStream().use{b.compress(Bitmap.CompressFormat.PNG,100,it)};b.recycle()}}
        fun fresh()=repo.edits.beginNode(rule.id,NodeFragment(CapabilityKind.TRIGGER,trigger=TriggerInstance(spec=TriggerSpec(ApplicationTriggers.PRIVACY))),InsertionTarget(CapabilityKind.TRIGGER))
        try {
            repo.save(rule)
            val parent=repo.edits.open(rule.id,rule,true);runBlocking{parent.declineRecovery()}
            repo.runtime.value=EditorUiChecks.FakeRuntime(repo).apply{protocol=PrivacyUsage.MIN_RUNTIME_VERSION}
            activity=runner.startActivitySync(Intent(app,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            ui {
                activity!!.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                activity!!.setTurnScreenOn(true);activity!!.setShowWhenLocked(true)
                activity!!.setContent {HukoriAppTheme {
                    CompositionLocalProvider(LocalOpenApplicationPicker provides {picker=it}) {
                        Scaffold { Column(Modifier.fillMaxSize()){Text("隐私触发器验证")}
                            picker?.let { key->ApplicationPickerPage(vm, key, back = { picker=null }) }
                            NodeConfigurationSheet(vm,current,visible=picker==null){current=null}
                        }
                    }
                }}
                current=fresh()
            }
            waitFor("privacy sheet missing"){tag("node_configuration_sheet")!=null && text("监控项目")!=null}
            shot("01-default")
            clickNode{text("事件类型")};clickNode{text("开始使用")}
            ui{check(ApplicationTriggers.selectedEvents(current!!.value.trigger!!.spec)==setOf("STOPPED"))}
            runner.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK);SystemClock.sleep(250)
            clickNode{text("监控项目")};clickNode{text("定位")};clickNode{text("相机")}
            ui{check(PrivacyUsage.selected(current!!.value.trigger!!.spec)==setOf("MICROPHONE"))}
            runner.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK);SystemClock.sleep(250)
            shot("02-end-microphone")
            clickNode{text("监听应用")};waitFor("app picker missing"){tag("application_picker_save")!=null}
            clickNode{tag("application_picker_save")};waitFor("sheet not restored"){tag("node_config_cancel")!=null}
            clickNode{tag("node_config_cancel")};waitFor("cancel did not close"){current==null}
            check(parent.working.value.triggerInstances().isEmpty())
            ui { current=fresh(); val edit=current!!;val trigger=edit.value.trigger!!
                edit.update(edit.value.copy(trigger=trigger.copy(spec=trigger.spec.copy(configuration=mapOf(
                    "apps" to JsonArray(listOf(JsonPrimitive("test.privacy.app"))),"operations" to JsonArray(listOf(JsonPrimitive("CAMERA"))),"events" to JsonArray(listOf(JsonPrimitive("STOPPED")))))))) }
            clickNode{tag("node_config_save")};waitFor("save did not close"){current==null}
            val saved=parent.working.value.triggerInstances().single().spec
            check(PrivacyUsage.selected(saved)==setOf("CAMERA"));check(ApplicationTriggers.strings(saved,"apps")==setOf("test.privacy.app"))
            check(repo.getRule(rule.id).triggerInstances().isEmpty())
            File(dir,"result.txt").writeText("HUKORI_PRIVACY_UI passed: defaults, selections, picker-return, cancel, confirm, parent-boundary\n")
            runner.finish(Activity.RESULT_OK,Bundle().apply{putString("stream","HUKORI_PRIVACY_UI PASS");putString("directory",dir.absolutePath)})
        } catch(t:Throwable) {
            shot("failure");File(dir,"failure.txt").writeText(android.util.Log.getStackTraceString(t))
            runner.finish(Activity.RESULT_CANCELED,Bundle().apply{putString("stream","HUKORI_PRIVACY_UI FAIL\n${android.util.Log.getStackTraceString(t)}");putString("directory",dir.absolutePath)})
        } finally {activity?.let{ui{it.finish()}}}
    }
}
