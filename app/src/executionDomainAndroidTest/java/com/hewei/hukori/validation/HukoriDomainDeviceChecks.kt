package com.hewei.hukori.validation

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.os.SystemClock
import androidx.activity.compose.setContent
import androidx.compose.runtime.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextLayoutResult
import kotlin.math.abs
import com.hewei.hukori.*
import com.hewei.hukori.data.*
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*
import com.hewei.hukori.ui.*
import com.hewei.hukori.ui.design.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.*
import top.yukonga.miuix.kmp.nav.core.*

/** Owned editor data and pure runtime only. Never calls an application system control. */
object HukoriDomainDeviceChecks {
    const val PACKAGE="com.hewei.hukori.domainnav.editorcheck"
    @JvmStatic fun startup(runner:Instrumentation) {
        check(runner.targetContext.packageName==PACKAGE)
        Thread.setDefaultUncaughtExceptionHandler { _,error ->
            try { File(runner.targetContext.cacheDir,"domain-uncaught.txt").writeText(android.util.Log.getStackTraceString(error)) }
            finally { Runtime.getRuntime().halt(2) }
        }
    }
    @JvmStatic fun run(runner:Instrumentation,editorOnly:Boolean) {
        check(runner.targetContext.packageName==PACKAGE)
        val app=runner.targetContext.applicationContext as HukoriApplication
        val repo=app.repository
        val directory=File(app.getExternalFilesDir(null),"domains-${System.currentTimeMillis()}").apply {mkdirs()}
        val report=JSONObject().put("device",android.os.Build.DEVICE).put("model",android.os.Build.MODEL).put("editorOnly",editorOnly)
        val passed=JSONArray()
        val geometry=JSONArray()
        val inactiveCallbacks=JSONArray()
        report.put("inactiveCallbacks",inactiveCallbacks).put("navigationStarted",false)
        report.put("groupGeometry",geometry)
        var activity:MainActivity?=null
        var parent:CommandEditSession?=null
        var current:NodeEditSession?=null
        var ownedRuleId:String?=null
        val ownedDrafts=linkedSetOf<NodeEditSession>()
        fun ui(block:()->Unit) { var failure:Throwable?=null;runner.runOnMainSync {try{block()}catch(t:Throwable){failure=t}};failure?.let {throw it} }
        fun action(value:String)=ScriptNode(language=Language.MVEL,source="'$value'",outputKey="answer")
        fun domain(children:List<ScriptNode>,mode:FlowExecution)=ScriptNode(provider=ExecutionDomains.ACTION,configuration=ExecutionDomains.config(ExecutionDomainSpec(execution=mode,actions=children)))
        fun nodes():List<SemanticsNode> {
            fun owner(view:android.view.View):SemanticsOwner? {
                if(view.javaClass.name=="androidx.compose.ui.platform.AndroidComposeView")return view.javaClass.getMethod("getSemanticsOwner").invoke(view) as SemanticsOwner
                if(view is android.view.ViewGroup)repeat(view.childCount) {owner(view.getChildAt(it))?.let {return it}}
                return null
            }
            val roots=if(android.os.Build.VERSION.SDK_INT>=29)android.view.inspector.WindowInspector.getGlobalWindowViews() else listOf(requireNotNull(activity).window.decorView)
            return roots.filter {it.isShown}.flatMap {owner(it)?.getAllSemanticsNodes(mergingEnabled=false).orEmpty()}
                .filter {n->generateSequence(n.parent){it.parent}.none {it.config.isClearingSemantics}}
        }
        fun tagged(tag:String)=nodes().lastOrNull {it.config.getOrNull(SemanticsProperties.TestTag)==tag}
        fun labeled(text:String)=nodes().lastOrNull {it.config.getOrNull(SemanticsProperties.Text)?.any {s->s.text==text}==true}
        fun await(message:String,test:()->Boolean) {
            val until=SystemClock.uptimeMillis()+10_000
            do { var found=false;ui {found=test()};if(found)return;runner.waitForIdleSync();SystemClock.sleep(40) }while(SystemClock.uptimeMillis()<until)
            error(message)
        }
        fun tap(label:String,tag:Boolean=true) {
            await("Missing control $label") {if(tag)tagged(label)!=null else labeled(label)!=null}
            ui { var node=if(tag)tagged(label)else labeled(label)
                while(node!=null && !node.config.contains(SemanticsActions.OnClick))node=node.parent
                check(node?.config?.getOrNull(SemanticsActions.OnClick)?.action?.invoke()==true) {"Control did not click: $label"}
            };runner.waitForIdleSync();SystemClock.sleep(250)
        }
        fun capture(name:String) {
            runner.waitForIdleSync();SystemClock.sleep(300)
            // Capture the separate WindowDialog too; Activity PixelCopy excludes it.
            val bitmap=requireNotNull(runner.uiAutomation.takeScreenshot())
            try { File(directory,"$name.png").outputStream().use {bitmap.compress(Bitmap.CompressFormat.PNG,100,it)} }
            finally {bitmap.recycle()}
        }
        try {
            if(!editorOnly) {
                check(android.os.Build.MODEL=="GM1910" && android.os.Build.DEVICE=="guacamoleb")
                LocalRuntimeHost(app,ShellExecutor()).use {host->
                    val done=LinkedBlockingQueue<ExecutionRecord>()
                    RuleEngine("owned-domain-art",context=app,host=host,changed={if(it.status!=RunStatus.RUNNING)done.offer(it)}).use {engine->
                        repeat(20) {index->
                            val a=action("first");val b=action("later");val read=ScriptNode(language=Language.MVEL,source="answer",outputKey="final")
                            val rule=RuleDefinition(hook=null,actions=listOf(domain(listOf(domain(listOf(a,b),FlowExecution.SEQUENTIAL)),FlowExecution.PARALLEL),read))
                            val retired=CountDownLatch(1);engine.prepareRule(rule);engine.run(rule,retirementLease=AutoCloseable {retired.countDown()})
                            val result=requireNotNull(done.poll(10,TimeUnit.SECONDS));check(result.status==RunStatus.SUCCESS) {result.error.orEmpty()}
                            check(result.steps.first {it.nodeId==read.id}.output["final"]=="later");check(retired.await(5,TimeUnit.SECONDS));engine.forgetRule(rule.id)
                            if(index==19)check(engine.isIdleForReload())
                        }
                        engine.close();check(engine.awaitClosed(5000))
                    }
                }
                passed.put("art_nested_strategy_merge_and_retirement_20")
                val measurement=HukoriDomainBenchmarkDeviceChecks.measure(app)
                File(directory,"art-benchmark.json").writeText(measurement.toString(2))
                passed.put("art_domain_benchmark_32_scenarios_800_runs")
            }
            val first=action("before")
            val scope=domain(listOf(first),FlowExecution.PARALLEL)
            val condition=ScriptNode(provider=ExecutionDomains.CONDITION,configuration=ExecutionDomains.config(ExecutionDomainSpec(condition=FlowCondition(children=listOf(FlowCondition(node=ScriptNode(language=Language.MVEL,source="true")))))))
            val rule=RuleDefinition(name="执行域独立检查",hook=HookSpec(),enabled=false,automatic=true,conditions=listOf(condition),actions=listOf(scope))
            ownedRuleId=rule.id
            repo.save(rule);parent=repo.edits.open(rule.id,rule,true);runBlocking {parent!!.declineRecovery()}
            val nested=repo.edits.beginNode(parent!!.key,NodeFragment(CapabilityKind.ACTION,node=scope)).also(ownedDrafts::add)
            val child=repo.edits.beginNode(nested.key,NodeFragment(CapabilityKind.ACTION,node=first)).also(ownedDrafts::add)
            child.update(child.value.copy(node=first.copy(source="'changed'")));runBlocking {child.confirm()}
            check(NodeTree.find(nested.child.working.value.actions,first.id)!!.source=="'changed'")
            check(parent!!.working.value==rule);runBlocking {nested.discard()};check(parent!!.working.value==rule)
            passed.put("nested_confirm_parent_discard")
            val vm=HukoriViewModel(app)
            var theme by mutableStateOf("LIGHT")
            var session by mutableStateOf<NodeEditSession?>(null)
            var sheetVisible by mutableStateOf(true)
            var saved=0;var left=0
            var sheetCallbacks=emptyList<() -> Unit>()
            fun render(font:Float) {
                if(activity!=null && abs(activity!!.resources.configuration.fontScale-font)<.01f)return
                ui {activity?.setContent {};activity?.finish()}
                activity=runner.startActivitySync(Intent(app,MainActivity::class.java)
                    .putExtra("ownedDomainsFontScale",font).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
                ui {
                    check(abs(activity!!.resources.configuration.fontScale-font)<.01f)
                    activity!!.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    if(android.os.Build.VERSION.SDK_INT>=27){activity!!.setTurnScreenOn(true);activity!!.setShowWhenLocked(true)}
                    activity!!.setContent {
                        HukoriAppTheme(parseThemeModeOrDefault(theme)) {
                            val stack=rememberNavBackStack<Route>(Route.Editor(rule.id,false))
                            NavDisplay(stack,onBack={}) {entry<Route.Editor> {session?.let {edit->key(edit.key) {
                                if(nodePresentation(edit.value,null)==NodePresentation.PAGE)NodeConfigurationPage(vm,edit,{left++},{saved++},{})
                                else NodeConfigurationSheet(vm,edit,visible=sheetVisible,
                                    callbackObserver={cancel,confirm->sheetCallbacks=listOf(cancel,confirm)},
                                    closed={ok->if(ok)saved++ else left++})
                            }}}}
                        }
                    }
                }
            }
            fun assertFont(label:String,font:Float) {
                await("No text layout for $label") {labeled(label)?.config?.getOrNull(SemanticsActions.GetTextLayoutResult)!=null}
                ui {
                    val layouts=mutableListOf<TextLayoutResult>()
                    check(requireNotNull(labeled(label)).config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts))
                    check(layouts.isNotEmpty() && layouts.all {abs(it.layoutInput.density.fontScale-font)<.01f}) {
                        "Requested $font, actual ${layouts.map {it.layoutInput.density.fontScale}} for $label"
                    }
                }
            }
            render(1f)
            for(node in listOf(scope,condition)) {
                current=repo.edits.beginNode(parent!!.key,NodeFragment(ExecutionDomains.kind(node),node=node));ui {session=current}
                await("No domain page") {tagged("execution_domain_editor")!=null}
                for(mode in listOf("LIGHT","DARK","MONET_LIGHT","MONET_DARK"))for(font in listOf(1f,1.4f)) {
                    ui {theme=mode};render(font);assertFont("执行策略",font)
                    val firstId=if(ExecutionDomains.kind(node)==CapabilityKind.ACTION)ExecutionDomains.parse(node).actions.first().id
                        else FlowCapabilities.conditions(ExecutionDomains.parse(node).condition).first().id
                    await("No domain row for geometry") {tagged("node_row_$firstId")!=null && tagged("execution_domain_hint")!=null}
                    ui {
                        val hint=requireNotNull(tagged("execution_domain_hint")).boundsInWindow
                        val row=requireNotNull(tagged("node_row_$firstId")).boundsInWindow
                        val density=requireNotNull(activity).resources.displayMetrics.density
                        val gap=(row.top-hint.bottom)/density
                        check(abs(gap-12f)<=1f/density) { "Domain group gap $gap dp, expected 12 dp" }
                        geometry.put(JSONObject().put("provider",node.provider).put("theme",mode).put("font",font).put("gapDp",gap.toDouble()))
                    }
                    capture("${node.provider}-$mode-$font")
                    ui {val save=requireNotNull(tagged("node_config_save"));check(save.boundsInWindow.height>0)}
                }
                ui {theme="LIGHT"};render(1f)
                tap("执行策略",false);tap("顺序",false)
                check(ExecutionDomains.parse(current!!.value.node!!).execution==FlowExecution.SEQUENTIAL)
                check(parent!!.working.value==rule)
                ui {current!!.confirmExit.value=true}
                tap("node_discard_confirm");await("Discard did not end draft") {current!!.closed}
                check(parent!!.working.value==rule);check(repo.getRule(rule.id)==rule)
                ui {session=null};current=null
            }
            passed.put("both_domain_pages_four_themes_two_fonts_strategy_discard")
            current=repo.edits.beginNode(parent!!.key,NodeFragment(CapabilityKind.ACTION,node=scope));ui {session=current}
            await("No saved domain") {tagged("execution_domain_editor")!=null}
            tap("执行策略",false);tap("顺序",false);tap("node_config_save")
            await("Save did not end draft") {current!!.closed && saved==1}
            check(ExecutionDomains.parse(parent!!.working.value.actions.single()).execution==FlowExecution.SEQUENTIAL)
            check(repo.getRule(rule.id)==rule);ui {session=null};current=null
            passed.put("domain_confirm_updates_parent_once_without_publishing")
            for(definition in ApplicationCapabilities.definitions) {
                val node=definition.script!!.copy(configuration=mapOf("packageName" to JsonPrimitive(PACKAGE)))
                current=repo.edits.beginNode(parent!!.key,NodeFragment(definition.kind,node=node),InsertionTarget(definition.kind));ui {session=current}
                await("No application sheet ${definition.id}") {labeled("确定")!=null && labeled("取消")!=null}
                for(mode in listOf("LIGHT","DARK","MONET_LIGHT","MONET_DARK"))for(font in listOf(1f,1.4f)) {
                    ui {theme=mode};render(font);assertFont("确定",font);capture("${node.provider}-$mode-$font")
                    ui {check(requireNotNull(labeled("确定")).boundsInWindow.height>0);check(requireNotNull(labeled("取消")).boundsInWindow.height>0)}
                }
                // Keep the real callbacks from the active sheet, then deliver them after
                // hiding/disposal. Rendering an exit snapshot must never confirm/discard a draft.
                for(phase in listOf("hidden","disposed")) {
                    val beforeSaved=saved;val beforeLeft=left;val beforeParent=parent!!.working.value
                    var callbacks=emptyList<() -> Unit>()
                    ui {
                        check(sheetCallbacks.size==2)
                        callbacks=sheetCallbacks
                        if(phase=="hidden")sheetVisible=false else session=null
                    }
                    runner.waitForIdleSync()
                    await("Inactive sheet remained interactive") {tagged("node_config_cancel")==null}
                    ui {callbacks.forEach {it()}}
                    runner.waitForIdleSync()
                    check(!current!!.closed && saved==beforeSaved && left==beforeLeft && parent!!.working.value==beforeParent)
                    inactiveCallbacks.put(JSONObject().put("provider",node.provider).put("phase",phase)
                        .put("draftOpen",true).put("parentUnchanged",true).put("closedCallbacks",0))
                    ui {sheetVisible=true;session=current}
                    await("Sheet did not reopen after $phase") {tagged("node_config_cancel")!=null}
                }
                tap("取消",false);await("Cancel did not end application draft") {current!!.closed}
                check(repo.getRule(rule.id)==rule);ui {session=null};current=null
            }
            passed.put("five_application_sheets_four_themes_two_window_fonts_cancel")
            passed.put("inactive_application_sheet_callbacks_preserve_drafts")
            ui { activity?.setContent {}; activity?.finish(); activity=null }
            report.put("navigationStarted",true)
            report.put("navigation",HukoriDomainNavigationChecks.run(runner,directory))
            passed.put("actual_application_navigation_ime_rotation_and_touch")
            report.put("passed",passed).put("status","passed")
        } catch(t:Throwable) {report.put("passed",passed).put("status","failed").put("error",android.util.Log.getStackTraceString(t))}
        finally {
            val cleanup=JSONArray()
            fun release(label:String,block:()->Unit) {try{block()}catch(t:Throwable){cleanup.put("$label: ${android.util.Log.getStackTraceString(t)}")}}
            release("activity") {ui {activity?.setContent {};activity?.finish()}}
            release("current draft") {runBlocking {current?.takeUnless {it.closed}?.discard()}}
            ownedDrafts.toList().asReversed().forEach {draft -> release("draft ${draft.key}") {runBlocking {draft.takeUnless {it.closed}?.discard()}}}
            release("parent") {runBlocking {parent?.discard()}}
            ownedRuleId?.let {id -> release("fixture $id") {repo.delete(id)}}
            report.put("cleanupComplete",cleanup.length()==0)
            if(cleanup.length()>0)report.put("status","failed").put("cleanupErrors",cleanup)
            File(directory,"report.json").writeText(report.toString(2))
            val result=Bundle();result.putString("stream","HUKORI_DOMAINS ${report.optString("status")} ${directory.absolutePath}\n${report.toString(2)}")
            runner.finish(if(report.optString("status")=="passed")Activity.RESULT_OK else Activity.RESULT_CANCELED,result)
        }
    }
}
