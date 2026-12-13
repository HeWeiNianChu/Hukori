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
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.hewei.hukori.*
import com.hewei.hukori.data.*
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*
import com.hewei.hukori.store.RuleCodec
import com.hewei.hukori.ui.*
import com.hewei.hukori.ui.design.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import top.yukonga.miuix.kmp.nav.core.*

/** Only the dedicated app UID and its drafts are touched. No module or system action is executed. */
object FlowDeviceChecks {
    @JvmStatic fun run(runner:Instrumentation, editorOnly:Boolean) {
        check(runner.targetContext.packageName=="com.hewei.hukori.flow.editorcheck")
        val app=runner.targetContext.applicationContext as HukoriApplication
        val repo=app.repository
        val dir=File(app.getExternalFilesDir(null),"flow-check-${System.currentTimeMillis()}").apply { mkdirs() }
        val passed=JSONArray()
        var activity:MainActivity?=null
        val report=JSONObject().put("model",android.os.Build.MODEL).put("sdk",android.os.Build.VERSION.SDK_INT)
        fun ui(block:()->Unit){var error:Throwable?=null;runner.runOnMainSync{try{block()}catch(e:Throwable){error=e}};error?.let{throw it}}
        fun condition(value:Boolean)=FlowCondition(node=ScriptNode(language=Language.MVEL,source=value.toString()))
        fun flow(spec:FlowSpec,provider:String=FlowCapabilities.SWITCH)=ScriptNode(provider=provider,configuration=FlowCapabilities.config(spec))
        fun action(value:String)=ScriptNode(language=Language.MVEL,source="'$value'",outputKey="answer")
        fun run(nodes:List<ScriptNode>):ExecutionRecord {
            var result:ExecutionRecord?=null;val done=CountDownLatch(1)
            val host=LocalRuntimeHost(app,ShellExecutor())
            val e=RuleEngine("独立分支验证",context=app,host=host,changed={if(it.status!=RunStatus.RUNNING){result=it;done.countDown()}})
            try {val r=RuleDefinition(hook=null,actions=nodes);e.prepareRule(r);e.run(r);check(done.await(12,TimeUnit.SECONDS));return requireNotNull(result)}
            finally {e.close();check(e.awaitClosed(5000)){"owned engine not closed"};host.close()}
        }
        fun capture(name:String) {
            val current=activity ?: return
            runner.waitForIdleSync();SystemClock.sleep(300)
            var image:Bitmap?=null;val done=CountDownLatch(1);var status=-1
            ui {
                val view=current.window.decorView
                if(view.width>0 && view.height>0) {
                    image=Bitmap.createBitmap(view.width,view.height,Bitmap.Config.ARGB_8888)
                    android.view.PixelCopy.request(current.window,requireNotNull(image),{code->status=code;done.countDown()},android.os.Handler(android.os.Looper.getMainLooper()))
                }else done.countDown()
            }
            try {check(done.await(4,TimeUnit.SECONDS) && status==android.view.PixelCopy.SUCCESS){"Owned window capture failed: $status"}
                requireNotNull(image).let { b->File(dir,"$name.png").outputStream().use{b.compress(Bitmap.CompressFormat.PNG,100,it)} }
            }finally{image?.recycle()}
        }
        try {
            val first=action("first");val second=action("second");val fallback=action("fallback")
            val spec=FlowSpec(policy=FlowPolicy.ALL,branches=listOf(
                FlowBranch(name="条件 A",condition=condition(true),block=FlowBlock(listOf(first))),
                FlowBranch(name="条件 B",condition=condition(true),block=FlowBlock(listOf(second)))),fallback=FlowBlock(listOf(fallback)))
            if (!editorOnly) {
            val result=run(listOf(flow(spec)));check(result.status==RunStatus.SUCCESS){result.error.orEmpty()}
            check(result.steps.filter{it.nodeId in listOf(first.id,second.id,fallback.id)}.map{it.nodeId}==listOf(first.id,second.id));passed.put("all_matches_no_default")
            val conditional=run(listOf(flow(spec,FlowCapabilities.IF)));check(conditional.status==RunStatus.SUCCESS);check(conditional.steps.none{it.nodeId in listOf(second.id,fallback.id)});passed.put("if_first_only")
            val defaultResult=run(listOf(flow(spec.copy(branches=spec.branches.map{it.copy(condition=condition(false))}))));check(defaultResult.steps.any{it.nodeId==fallback.id});passed.put("default_no_match")
            val nested=flow(spec.copy(branches=listOf(FlowBranch(condition=condition(true),block=FlowBlock(List(8){action("$it")},FlowExecution.PARALLEL)))))
            val outer=flow(FlowSpec(branches=listOf(FlowBranch(condition=condition(true),block=FlowBlock(List(6){NodeTree.newInstance(nested)},FlowExecution.PARALLEL)))))
            fun resources()=JSONObject().put("worker_threads",Thread.getAllStackTraces().keys.count{it.isAlive && it.name=="hukori-worker"}).put("fd_count",File("/proc/self/fd").list()?.size ?: -1).put("heap_bytes",Runtime.getRuntime().totalMemory()-Runtime.getRuntime().freeMemory())
            val before=resources()
            repeat(20){val r=run(listOf(outer));check(r.status==RunStatus.SUCCESS){"parallel run $it: ${r.status} ${r.error} ${r.steps.filter{it.status!=RunStatus.SUCCESS}}"}}
            val after=resources();check(after.getInt("worker_threads")==0)
            report.put("repeated_execution_resources",JSONObject().put("before",before).put("after",after).put("runs",20))
            passed.put("nested_parallel_repeated_20")
            val value=flow(FlowSpec(mode=FlowMode.VALUE,selector=JsonPrimitive(Long.MAX_VALUE),branches=listOf(FlowBranch(match=FlowMatch(value=JsonPrimitive(Long.MAX_VALUE)),block=FlowBlock(listOf(action("exact")))))))
            check(run(listOf(value)).status==RunStatus.SUCCESS);passed.put("int64_value_switch")
            }

            val rule=RuleDefinition(name="分支编辑独立验证",hook=null,automatic=false,triggers=emptyList(),actions=listOf(flow(spec)))
            repo.save(rule)
            val parent=repo.edits.open(rule.id,rule,true);runBlocking{parent.declineRecovery()}
            val edit=repo.edits.beginNode(parent.key,NodeFragment(CapabilityKind.ACTION,node=rule.actions.single()))
            val b=FlowCapabilities.parse(edit.value.node!!).branches.first()
            val child=repo.edits.beginNode(edit.key,NodeFragment(CapabilityKind.ACTION,node=b.block.actions.first()))
            child.update(child.value.copy(node=child.value.node!!.copy(source="'edited'")))
            runBlocking{child.confirm()}
            check(NodeTree.find(edit.child.working.value.actions,b.block.actions.first().id)!!.source=="'edited'")
            check(NodeTree.find(parent.working.value.actions,b.block.actions.first().id)!!.source!="'edited'")
            runBlocking{edit.discard()};check(parent.working.value==rule);passed.put("child_confirm_parent_cancel")
            val roundTrip=RuleCodec.decode(RuleCodec.encode(rule));check(roundTrip==rule)
            check(CommandTransfer.parse(CommandTransfer.export(listOf(rule))).canImport);passed.put("storage_share_roundtrip")
            val shown=repo.edits.beginNode(parent.key,NodeFragment(CapabilityKind.ACTION,node=rule.actions.single()))
            val vm=HukoriViewModel(app)
            activity=runner.startActivitySync(Intent(app,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            var theme by mutableStateOf("LIGHT")
            var fontScale by mutableFloatStateOf(1f)
            var branchId by mutableStateOf("")
            var shownNode by mutableStateOf(shown)
            ui {
                activity!!.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                if(android.os.Build.VERSION.SDK_INT>=27){activity!!.setTurnScreenOn(true);activity!!.setShowWhenLocked(true)}
                activity!!.setContent {
                    val d=LocalDensity.current
                    CompositionLocalProvider(LocalDensity provides Density(d.density,fontScale)) {
                        HukoriAppTheme(parseThemeModeOrDefault(theme)) {
                            val stack=rememberNavBackStack<Route>(Route.Editor(rule.id,true))
                            NavDisplay(stack,onBack={}) { entry<Route.Editor> {
                                key(shownNode.key) { NodeConfigurationPage(vm,shownNode,{},{},{},branchId) }
                            } }
                        }
                    }
                }
            }
            capture("01-switch-overview")
            ui {branchId=FlowCapabilities.parse(shown.value.node!!).branches.first().id};capture("02-case-conditions")
            for (mode in listOf("LIGHT", "DARK", "MONET_LIGHT", "MONET_DARK")) for (scale in listOf(1f, 1.4f)) {
                ui { theme = mode; fontScale = scale }
                capture("03-case-$mode-$scale")
            }
            ui {
                val s=FlowCapabilities.parse(shown.value.node!!)
                shown.update(shown.value.copy(node=FlowCapabilities.withSpec(shown.value.node!!,s.copy(mode=FlowMode.VALUE,selector=JsonPrimitive("{answer}")))))
                branchId="";theme="LIGHT";fontScale=1f
            };capture("04-switch-value")
            ui {
                val ifFragment=NodeFragment(CapabilityKind.ACTION,node=flow(spec,FlowCapabilities.IF))
                shownNode=repo.edits.beginNode(parent.key,ifFragment,InsertionTarget(CapabilityKind.ACTION))
            }
            capture("05-if-overview")
            passed.put("render_switch_case_four_themes_two_font_scales_and_value_if")
            fun nodes():List<SemanticsNode> {
                fun owner(view:android.view.View):SemanticsOwner? {
                    if(view.javaClass.name=="androidx.compose.ui.platform.AndroidComposeView")return view.javaClass.getMethod("getSemanticsOwner").invoke(view) as SemanticsOwner
                    if(view is android.view.ViewGroup)repeat(view.childCount){owner(view.getChildAt(it))?.let{return it}}
                    return null
                }
                val roots = if (android.os.Build.VERSION.SDK_INT >= 29) android.view.inspector.WindowInspector.getGlobalWindowViews() else listOf(activity!!.window.decorView)
                return roots.filter { it.isShown }.flatMap { owner(it)?.getAllSemanticsNodes(mergingEnabled=false).orEmpty() }
                    .filter { node -> generateSequence(node.parent) { it.parent }.none { it.config.isClearingSemantics } }
            }
            fun tagged(tag: String) = nodes().lastOrNull { it.config.getOrNull(SemanticsProperties.TestTag) == tag }
            fun labeled(label: String) = nodes().lastOrNull { node -> node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true }
            fun await(reason: String, predicate: () -> Boolean) {
                val deadline = SystemClock.uptimeMillis() + 15000
                do {
                    var ready = false
                    ui { ready = predicate() }
                    if (ready) return
                    SystemClock.sleep(60)
                } while (SystemClock.uptimeMillis() < deadline)
                error(reason)
            }
            fun tap(label: String, locate: () -> SemanticsNode? = { tagged(label) }) {
                await("Missing click target $label") {
                    generateSequence(locate()) { it.parent }.firstOrNull { it.config.contains(SemanticsActions.OnClick) }
                        ?.config?.get(SemanticsActions.OnClick)?.action?.invoke() == true
                }
                runner.waitForIdleSync();SystemClock.sleep(300)
            }
            fun tapLabel(label: String) = tap(label) { labeled(label) }
            fun selected(label: String) = generateSequence(labeled(label)) { it.parent }.any { it.config.getOrNull(SemanticsProperties.Selected) == true }
            fun reveal(list: String, tag: String) {
                await("Could not scroll $list to $tag") {
                    val row = tagged(tag)
                    if (row != null && row.boundsInWindow.height >= row.size.height - 1 && row.size.height > 0) true else {
                        val host = tagged(list)
                        host?.config?.getOrNull(SemanticsActions.ScrollBy)?.action?.invoke(0f, host.size.height * .45f)
                        false
                    }
                }
            }
            fun back() = tap("返回") { nodes().lastOrNull { "返回" in it.config.getOrElse(SemanticsProperties.ContentDescription) { emptyList() } } }
            fun rowOffset(tag: String): Float? {
                val list = tagged("flow_branch_editor") ?: return null
                return tagged(tag)?.let { it.boundsInWindow.top - list.boundsInWindow.top }
            }
            var renderEditor: (() -> Unit)? = null
            val lifecycle = object : android.app.Application.ActivityLifecycleCallbacks {
                override fun onActivityResumed(next: Activity) {
                    if (next is MainActivity && next !== activity) { activity = next; renderEditor?.invoke() }
                }
                override fun onActivityCreated(next: Activity, state: Bundle?) {}
                override fun onActivityStarted(next: Activity) {}
                override fun onActivityPaused(next: Activity) {}
                override fun onActivityStopped(next: Activity) {}
                override fun onActivitySaveInstanceState(next: Activity, state: Bundle) {}
                override fun onActivityDestroyed(next: Activity) {}
            }
            app.registerActivityLifecycleCallbacks(lifecycle)
            try { for (direct in listOf(true, false)) {
                val group = FlowCondition(children = listOf(condition(true)))
                val removable = action("only in case two")
                val caseTwo = FlowBranch(condition = FlowCondition(children = listOf(group)), block = FlowBlock(listOf(removable)))
                val switch = flow(FlowSpec(branches = listOf(FlowBranch(condition = condition(false)), caseTwo)))
                val siblings = List(16) { index -> action("before $index").copy(outputKey = "") }
                val elseIf = FlowBranch(condition = condition(true), block = FlowBlock(siblings + switch))
                val ifNode = flow(FlowSpec(branches = listOf(FlowBranch(condition = condition(false)), elseIf)), FlowCapabilities.IF)
                val fixture = newCommandDefinition(direct).copy(name = "嵌套分支 $direct", enabled = false, actions = listOf(ifNode))
                repo.save(fixture)
                val original = repo.getRule(fixture.id)
                renderEditor = { activity!!.setContent { HukoriApp(vm, initialRoute = Route.Editor(fixture.id, direct)) } }
                ui { requireNotNull(renderEditor).invoke() }
                val outerTag = "node_row_${ifNode.id}"
                val switchTag = "node_row_${switch.id}"
                reveal("command_node_list", outerTag); tap(outerTag)
                await("Missing initial If tab") { selected("如果") }
                tapLabel("否则如果")
                reveal("flow_branch_editor", switchTag)
                var beforeTop = Float.NaN
                var steadySince = SystemClock.uptimeMillis()
                await("Switch row did not settle before opening") {
                    val position = rowOffset(switchTag) ?: return@await false
                    if (position != beforeTop) { beforeTop = position; steadySince = SystemClock.uptimeMillis() }
                    SystemClock.uptimeMillis() - steadySince >= 350
                }
                capture("06-before-$direct")
                tap(switchTag); tapLabel("Case 2")
                if (direct) {
                    val portrait = android.content.res.Configuration.ORIENTATION_PORTRAIT
                    val initialOrientation = activity!!.resources.configuration.orientation
                    val next = if (initialOrientation == portrait) android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE else android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                    val previous = activity!!.requestedOrientation
                    ui { activity!!.requestedOrientation = next }
                    await("Case selection after rotation") { activity!!.resources.configuration.orientation != initialOrientation && selected("Case 2") }
                    ui { activity!!.requestedOrientation = previous }
                    await("Case selection after restoring orientation") { activity!!.resources.configuration.orientation == initialOrientation && selected("Case 2") }
                }
                tap("flow_group_${group.id}")
                await("Missing direct condition-group editor") { tagged("collection_item_save") != null && tagged("flow_tabs") == null }
                tap("add_node_CONDITION")
                await("Missing condition picker search") { tagged("picker_search") != null }
                tap("picker_search")
                await("Picker search field or keyboard missing") {
                    val insets = ViewCompat.getRootWindowInsets(activity!!.window.decorView)
                    insets != null && insets.getInsets(WindowInsetsCompat.Type.ime()).bottom > insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom &&
                        nodes().any { it.config.getOrNull(SemanticsActions.SetText)?.action?.invoke(AnnotatedString("MVEL")) == true }
                }
                await("Condition search result missing") { tagged("picker_tile_builtin.condition.mvel") != null }
                tap("picker_search_cancel"); back()
                tap("flow_condition_options"); tapLabel("任一满足"); tap("collection_item_save")
                await("Wrong Case after group confirmation") { selected("Case 2") }
                val deleteTag = "delete_node_${removable.id}"
                reveal("flow_branch_editor", deleteTag); tap(deleteTag); tap("node_config_save")
                await("Outer scroll or branch lost on return") { selected("否则如果") && rowOffset(switchTag)?.let { kotlin.math.abs(it - beforeTop) <= 2f } == true }
                ui { report.put("scroll_$direct", JSONObject().put("beforePx", beforeTop.toDouble()).put("afterPx", rowOffset(switchTag)!!.toDouble())) }
                var edited: ScriptNode? = null
                ui {
                    val ownerKey = nodes().mapNotNull { it.config.getOrNull(SemanticsProperties.TestTag) }
                        .single { it.startsWith("node_editor_") }.removePrefix("node_editor_")
                    edited = NodeTree.find(requireNotNull(repo.edits.nodeEdit(ownerKey)).child.working.value.actions, switch.id)
                }
                val editedSwitch = requireNotNull(edited)
                val changedCase = FlowCapabilities.parse(editedSwitch).branches.single { it.id == caseTwo.id }
                check(changedCase.block.actions.isEmpty() && changedCase.condition.children.single().mode == ConditionMode.ANY)
                check(repo.edits.find(fixture.id)!!.working.value == original)
                capture("06-nested-return-$direct")
                back(); tap("node_discard_confirm")
                await("Command not restored after discard") { tagged("command_node_list") != null && repo.edits.find(fixture.id)?.working?.value == original }
                check(repo.getRule(fixture.id) == original)
                passed.put(if (direct) "direct_nested_return_scroll_discard_rotation_picker_ime" else "automatic_nested_return_scroll_discard_picker_ime")
                ui { activity!!.setContent {} }
                runBlocking { repo.edits.find(fixture.id)?.discard() }
            } } finally { app.unregisterActivityLifecycleCallbacks(lifecycle) }
            ui{activity!!.setContent {};activity!!.finish()};activity=null
            runBlocking {shown.discard();shownNode.discard();parent.discard()}
            if (editorOnly) {
                report.put("interrupted_session_review", FlowEditorReviewChecks.run(runner, File(dir, "editor-review")))
                passed.put("interrupted_session_editor_edge_cases")
            }
            if (!editorOnly) {
            File(dir,"runtime-benchmark.json").writeText(FlowRuntimeBenchmark.run(app).toString(2));passed.put("production_runtime_latency")
            val sample=File(app.getExternalFilesDir(null),"shortx-flow-sample.apk")
            if(sample.exists()) {
                val benchmark=FlowDispatchBenchmark.run(app,sample)
                File(dir,"dispatch-benchmark.json").writeText(benchmark.toString(2));passed.put("original_actor_dispatch_benchmark")
            }
            }
            report.put("passed",passed).put("status","passed")
            File(dir,"result.json").writeText(report.toString(2))
            val out=Bundle();out.putString("stream","HUKORI_FLOW passed=${passed.length()} evidence=${dir.absolutePath}\n")
            runner.finish(Activity.RESULT_OK,out)
        } catch(error:Throwable) {
            report.put("passed",passed).put("status","failed").put("error",android.util.Log.getStackTraceString(error));File(dir,"result.json").writeText(report.toString(2))
            runCatching { capture("failure") }
            val out=Bundle();out.putString("stream","HUKORI_FLOW FAILED ${dir.absolutePath}\n${android.util.Log.getStackTraceString(error)}")
            runner.finish(Activity.RESULT_CANCELED,out)
        } finally {activity?.let{a->ui{a.finish()}}}
    }
}
