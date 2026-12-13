package com.hewei.hukori.validation

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.os.SystemClock
import androidx.activity.compose.setContent
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
import com.hewei.hukori.*
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.*
import com.hewei.hukori.ui.design.*
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/** Own package, storage and in-process Binder stubs only; never connects to a system hook endpoint. */
object ScreenshotTriggerUiChecks {
    @JvmStatic fun run(runner: Instrumentation) {
        val app=runner.targetContext.applicationContext as HukoriApplication
        check(app.packageName=="com.hewei.hukori.screenshot.editorcheck")
        val dir=File(app.getExternalFilesDir(null),"screenshot-${System.currentTimeMillis()}").apply{mkdirs()}
        val passed=JSONArray()
        val repo=app.repository
        val trigger=TriggerInstance(id="owned-screenshot",spec=TriggerSpec(ScreenshotTriggers.ID))
        val rule=RuleDefinition(id="screenshot-owned-${UUID.randomUUID()}",name="截图配置验证",hook=null,automatic=true,triggers=listOf(trigger),actions=emptyList())
        var activity:MainActivity?=null
        var large by mutableStateOf(false)
        fun ui(block:()->Unit) {var failure:Throwable?=null;runner.runOnMainSync{try{block()}catch(t:Throwable){failure=t}};failure?.let{throw it}}
        fun nodes():List<SemanticsNode> {
            fun owner(view:android.view.View):SemanticsOwner? {
                if(view.javaClass.name=="androidx.compose.ui.platform.AndroidComposeView")return view.javaClass.getMethod("getSemanticsOwner").invoke(view) as SemanticsOwner
                if(view is android.view.ViewGroup)repeat(view.childCount){owner(view.getChildAt(it))?.let{return it}}
                return null
            }
            return android.view.inspector.WindowInspector.getGlobalWindowViews().filter{it.isShown}.flatMap{owner(it)?.getAllSemanticsNodes(mergingEnabled=false).orEmpty()}
                .filter{n->generateSequence(n.parent){it.parent}.none{it.config.isClearingSemantics}}
        }
        fun node(tag:String)=nodes().firstOrNull{it.config.getOrElse(SemanticsProperties.TestTag){""}==tag}
        fun text(value:String)=nodes().firstOrNull{it.config.getOrElse(SemanticsProperties.Text){emptyList()}.any{t->t.text==value}}
        fun waitFor(message:String,condition:()->Boolean) {val end=SystemClock.uptimeMillis()+15000;while(true){var ready=false;ui{ready=condition()};if(ready)return;check(SystemClock.uptimeMillis()<end){message};SystemClock.sleep(60)}}
        fun click(tag:String) {waitFor("Missing $tag"){node(tag)!=null};ui{check(node(tag)!!.config[SemanticsActions.OnClick].action?.invoke()==true)};SystemClock.sleep(250)}
        fun clickText(value:String) {waitFor("Missing text $value"){text(value)!=null};ui{val target=generateSequence(text(value)){it.parent}.first{it.config.contains(SemanticsActions.OnClick)};check(target.config[SemanticsActions.OnClick].action?.invoke()==true)};SystemClock.sleep(250)}
        fun capture(name:String){SystemClock.sleep(650);runner.uiAutomation.takeScreenshot()?.let{b->File(dir,"$name.png").outputStream().use{b.compress(Bitmap.CompressFormat.PNG,100,it)};b.recycle()}}
        var parent:com.hewei.hukori.data.CommandEditSession?=null
        try {
            ScreenshotTriggerContractChecks.run(app,dir,passed)
            repo.previewAppearance{it.copy(themeMode="LIGHT")}
            repo.save(rule)
            val edit=repo.edits.open(rule.id,rule,true);parent=edit
            runBlocking{edit.declineRecovery()}
            repo.runtime.value=EditorUiChecks.FakeRuntime(repo).apply{protocol=ScreenshotTriggers.MIN_RUNTIME_VERSION}
            val vm=HukoriViewModel(app)
            activity=runner.startActivitySync(Intent(app,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            ui {
                activity!!.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                activity!!.setTurnScreenOn(true);activity!!.setShowWhenLocked(true)
                activity!!.setContent {
                    val density=LocalDensity.current
                    CompositionLocalProvider(LocalDensity provides Density(density.density,if(large)1.4f else 1f)) {
                        HukoriApp(vm,initialRoute=Route.Editor(rule.id,false))
                    }
                }
            }
            waitFor("editor"){node("node_row_${trigger.id}")!=null}
            click("node_row_${trigger.id}")
            waitFor("screenshot dialog"){node("node_configuration_sheet")!=null && text("保存成功")!=null && text("任意应用")!=null}
            capture("01-default-saved-light");passed.put("default_saved_all_apps_compact_dialog")
            clickText("触发时机");capture("02-stage-menu");clickText("发起截图")
            check(edit.working.value.triggerInstances().single()==trigger)
            clickText("监听应用")
            waitFor("application picker"){node("application_picker_save")!=null}
            clickText("筛选方式");clickText("包名匹配")
            waitFor("package matcher"){node("match_packageName")!=null}
            ui {
                val group=node("match_packageName")!!
                val input=nodes().first{it.config.contains(SemanticsActions.SetText)&&it.boundsInRoot.overlaps(group.boundsInRoot)}
                check(input.config[SemanticsActions.SetText].action?.invoke(AnnotatedString("com.example.screenshot"))==true)
            }
            click("application_picker_save")
            waitFor("resume parent dialog"){node("node_configuration_sheet")!=null}
            check(edit.working.value.triggerInstances().single()==trigger)
            capture("03-requested-app-match")
            click("node_config_cancel")
            waitFor("cancel closes dialog"){node("node_configuration_sheet")==null}
            check(edit.working.value.triggerInstances().single()==trigger && repo.getRule(rule.id)==rule)
            passed.put("picker_confirmation_and_node_cancel_keep_parent_and_store_unchanged")
            click("node_row_${trigger.id}");clickText("触发时机");clickText("发起截图")
            click("node_config_save")
            waitFor("confirm updates only draft"){ScreenshotTriggers.stage(edit.working.value.triggerInstances().single().spec)=="REQUESTED"}
            check(repo.getRule(rule.id)==rule);passed.put("node_confirmation_updates_parent_draft_only")
            waitFor("confirmed dialog closed"){node("node_configuration_sheet")==null}
            ui{repo.previewAppearance{it.copy(themeMode="DARK")};large=true}
            SystemClock.sleep(650)
            click("node_row_${trigger.id}")
            waitFor("large font buttons"){node("node_config_save")!=null && node("node_config_cancel")!=null}
            waitFor("large font save button must fit") {node("node_config_save")?.boundsInWindow?.let{it.top>=0 && it.bottom<=activity!!.resources.displayMetrics.heightPixels}==true}
            capture("04-requested-dark-large-font")
            clickText("触发时机");clickText("保存成功")
            waitFor("stage popup dismissed"){text("发起截图")==null && text("保存成功")!=null}
            SystemClock.sleep(650)
            runner.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
            waitFor("back closes dialog"){node("node_configuration_sheet")==null}
            check(ScreenshotTriggers.stage(edit.working.value.triggerInstances().single().spec)=="REQUESTED")
            passed.put("dark_large_font_and_system_back_discard")
            click("node_context_${trigger.id}")
            waitFor("context variables"){node("context_stage")!=null && node("context_screenshotType")!=null}
            capture("05-context-variables");passed.put("context_variables_available")
            File(dir,"result.json").writeText(JSONObject().put("passed",passed).put("failed",0).toString(2))
            runner.finish(Activity.RESULT_OK,Bundle().apply{putString("stream","HUKORI_SCREENSHOT passed=${passed.length()} failed=0");putString("artifacts",dir.path)})
        } catch(t:Throwable) {
            capture("failure")
            File(dir,"result.json").writeText(JSONObject().put("passed",passed).put("failed",1).put("error",t.stackTraceToString()).toString(2))
            runner.finish(Activity.RESULT_CANCELED,Bundle().apply{putString("stack",t.stackTraceToString());putString("artifacts",dir.path)})
        } finally {
            repo.runtime.value=null
            ui{activity?.finish()}
            runBlocking{parent?.discard()}
            if(parent!=null)repo.delete(rule.id)
        }
    }
}
