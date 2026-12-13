package com.hewei.hukori.validation

import android.app.Instrumentation
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.SystemClock
import android.view.Choreographer
import android.view.ViewConfiguration
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.hewei.hukori.*
import com.hewei.hukori.data.*
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.design.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/** Actual MainActivity/navigation, isolated package/data, no action execution or system control. */
internal object HukoriDomainNavigationChecks {
    fun run(runner: Instrumentation, directory: File): JSONObject {
        val app=runner.targetContext.applicationContext as HukoriApplication
        check(app.packageName==HukoriDomainDeviceChecks.PACKAGE)
        val repo=app.repository;val savedRuntime=repo.runtime.value
        val evidence=JSONObject();val passed=JSONArray();val imeEvidence=JSONArray();val pressEvidence=JSONArray()
        val backInput=JSONArray();evidence.put("backInput",backInput)
        val immediateBack=JSONArray();evidence.put("immediateBack",immediateBack)
        val reopenedPickers=JSONArray();evidence.put("reopenedPickers",reopenedPickers)
        val savedAppearance=repo.appearance.value
        var activity:MainActivity?=null
        val owned=mutableListOf<String>()
        val ownedDrafts=linkedSetOf<NodeEditSession>()
        fun ui(block:()->Unit) {var error:Throwable?=null;runner.runOnMainSync {try{block()}catch(t:Throwable){error=t}};error?.let{throw it}}
        data class Entry(val root:View,val node:SemanticsNode)
        fun nodes():List<Entry> {
            fun owner(v:View):Pair<View,SemanticsOwner>? {
                if(v.javaClass.name=="androidx.compose.ui.platform.AndroidComposeView")return v to (v.javaClass.getMethod("getSemanticsOwner").invoke(v) as SemanticsOwner)
                if(v is ViewGroup)for(i in v.childCount-1 downTo 0)owner(v.getChildAt(i))?.let{return it}
                return null
            }
            val windows=if(android.os.Build.VERSION.SDK_INT>=29)android.view.inspector.WindowInspector.getGlobalWindowViews() else listOf(requireNotNull(activity).window.decorView)
            return windows.filter{it.isShown}.mapNotNull(::owner).flatMap{(root,owner)->
                owner.getAllSemanticsNodes(mergingEnabled=false).filter{n->generateSequence(n.parent){it.parent}.none{it.config.isClearingSemantics}}.map{Entry(root,it)}
            }
        }
        fun find(value:String)=nodes().lastOrNull{e->e.node.config.let{c->c.getOrNull(SemanticsProperties.TestTag)==value || c.getOrNull(SemanticsProperties.Text)?.any{it.text==value}==true || c.getOrNull(SemanticsProperties.ContentDescription)?.contains(value)==true}}
        fun field(value:String)=nodes().lastOrNull{it.node.config.getOrNull(SemanticsProperties.EditableText)?.text==value && it.node.config.contains(SemanticsActions.SetText)}
        fun await(message:String,test:()->Boolean) {
            val deadline=SystemClock.uptimeMillis()+12_000
            do {var ok=false;ui{ok=test()};if(ok)return;runner.waitForIdleSync();SystemClock.sleep(40)}while(SystemClock.uptimeMillis()<deadline)
            error(message)
        }
        fun tap(value:String) {
            await("Missing $value"){find(value)!=null}
            ui{var n=find(value)!!.node;while(!n.config.contains(SemanticsActions.OnClick))n=requireNotNull(n.parent);check(n.config[SemanticsActions.OnClick].action?.invoke()==true)}
            runner.waitForIdleSync();SystemClock.sleep(300)
        }
        fun setText(before:String,after:String) {
            await("Missing editable value $before"){field(before)!=null}
            ui{check(field(before)!!.node.config[SemanticsActions.SetText].action?.invoke(AnnotatedString(after))==true)}
            await("Input not retained"){field(after)!=null}
        }
        fun shot(name:String):Bitmap {
            val bitmap=requireNotNull(runner.uiAutomation.takeScreenshot())
            File(directory,"navigation-$name.png").outputStream().use{bitmap.compress(Bitmap.CompressFormat.PNG,100,it)}
            return bitmap
        }
        fun bounds(entry:Entry):Rect {
            val origin=IntArray(2);entry.root.getLocationOnScreen(origin);val b=entry.node.boundsInRoot
            return Rect((b.left+origin[0]).roundToInt(),(b.top+origin[1]).roundToInt(),(b.right+origin[0]).roundToInt(),(b.bottom+origin[1]).roundToInt())
        }
        fun touch(action:Int,down:Long,x:Float,y:Float) {
            val event=MotionEvent.obtain(down,SystemClock.uptimeMillis(),action,x,y,0).apply{source=android.view.InputDevice.SOURCE_TOUCHSCREEN}
            try{check(runner.uiAutomation.injectInputEvent(event,true))}finally{event.recycle()}
        }
        fun pressFrames(down:Long):Long {
            // BasicComponent uses Compose clickable. Inside the scrollable form,
            // its press interaction waits for the platform tap timeout first.
            val earliest=down+ViewConfiguration.getTapTimeout()+120L
            val ready=CountDownLatch(1)
            val callback=object:Choreographer.FrameCallback {
                override fun doFrame(frameTimeNanos:Long) {
                    if(SystemClock.uptimeMillis()>=earliest)ready.countDown()
                    else Choreographer.getInstance().postFrameCallback(this)
                }
            }
            ui{Choreographer.getInstance().postFrameCallback(callback)}
            try {check(ready.await(5,TimeUnit.SECONDS)){"Press frame deadline"}}
            finally {ui{Choreographer.getInstance().removeFrameCallback(callback)}}
            runner.waitForIdleSync()
            return SystemClock.uptimeMillis()-down
        }
        data class ImeFrame(val inset:Int,val input:Rect,val confirm:Rect,val screenHeight:Int)
        fun imeFrame(value:String,height:Int):ImeFrame? {
            val current=field(value)?:return null
            val insets=ViewCompat.getRootWindowInsets(current.root)?:return null
            val inset=insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            val density=app.resources.displayMetrics.density
            if(!insets.isVisible(WindowInsetsCompat.Type.ime()) || inset<=100*density)return null
            val input=bounds(current);val confirm=bounds(find("node_config_save")?:return null)
            if(input.height()<47*density || input.top<0 || input.bottom>height-inset || confirm.height()<=0 || confirm.bottom>height-inset)return null
            return ImeFrame(inset,input,confirm,height)
        }
        fun dockedImeShot(value:String,provider:String) {
            // Root insets can already expose the target IME height while the surface
            // and dialog still animate. Sample the laid-out geometry on real frames,
            // then require the same geometry on both sides of the full screenshot.
            val screenHeight=requireNotNull(runner.uiAutomation.takeScreenshot()).let { try{it.height}finally{it.recycle()} }
            val ready=CountDownLatch(1)
            var previous:ImeFrame?=null;var stableSince=0L;var stableFrames=0;var stableFor=0L
            var failure:Throwable?=null
            val callback=object:Choreographer.FrameCallback {
                override fun doFrame(frameTimeNanos:Long) {
                    try {
                        val current=imeFrame(value,screenHeight);val now=SystemClock.uptimeMillis()
                        if(current==null || current!=previous){previous=current;stableSince=now;stableFrames=0}
                        else stableFrames++
                        stableFor=now-stableSince
                        if(current!=null && stableFrames>=3 && stableFor>=120)ready.countDown()
                        else Choreographer.getInstance().postFrameCallback(this)
                    }catch(error:Throwable){failure=error;ready.countDown()}
                }
            }
            ui{Choreographer.getInstance().postFrameCallback(callback)}
            try {check(ready.await(12,TimeUnit.SECONDS)){"Docked IME layout did not settle"};failure?.let{throw it}}
            finally {ui{Choreographer.getInstance().removeFrameCallback(callback)}}
            runner.waitForIdleSync()
            var before:ImeFrame?=null;ui{before=requireNotNull(imeFrame(value,screenHeight))}
            val screen=shot("$provider-ime")
            try {
                var after:ImeFrame?=null;ui{after=requireNotNull(imeFrame(value,screenHeight))}
                val frame=requireNotNull(before)
                check(frame==after){"IME layout changed during screenshot"}
                check(screen.height==frame.screenHeight){"Screenshot/display geometry mismatch"}
                imeEvidence.put(JSONObject().put("provider",provider).put("bottomInsetPx",frame.inset)
                    .put("input",frame.input.toShortString()).put("confirm",frame.confirm.toShortString())
                    .put("screenHeightPx",screen.height).put("density",app.resources.displayMetrics.density)
                    .put("imeVisible",true).put("stableFrames",stableFrames).put("stableForMs",stableFor)
                    .put("screenshotBracketStable",true))
            }finally {screen.recycle()}
        }
        fun pressCancel(value:String,label:String) {
            var rect=Rect();ui{var e=find(value)!!;var n=e.node;while(!n.config.contains(SemanticsActions.OnClick))n=requireNotNull(n.parent);rect=bounds(Entry(e.root,n))}
            val before=shot("$label-before");val down=SystemClock.uptimeMillis()
            try {
                touch(MotionEvent.ACTION_DOWN,down,rect.centerX().toFloat(),rect.centerY().toFloat())
                val elapsed=pressFrames(down)
                val pressed=shot("$label-pressed")
                try {
                    var changed=0
                    for(y in rect.top.coerceAtLeast(0) until rect.bottom.coerceAtMost(before.height) step 3)
                        for(x in rect.left.coerceAtLeast(0) until rect.right.coerceAtMost(before.width) step 3)
                            if(before.getPixel(x,y)!=pressed.getPixel(x,y))changed++
                    pressEvidence.put(JSONObject().put("case",label).put("bounds",rect.toShortString())
                        .put("tapTimeoutMs",ViewConfiguration.getTapTimeout()).put("sampleAfterDownMs",elapsed)
                        .put("changedPixels",changed))
                    check(changed>0){"No visible press feedback for $value after ${elapsed}ms at $rect"}
                } finally {pressed.recycle()}
            } finally {touch(MotionEvent.ACTION_CANCEL,down,rect.centerX().toFloat(),rect.centerY().toFloat());before.recycle()}
            SystemClock.sleep(350);shot("$label-cancelled").recycle()
            ui{check((find("application_capability_save") ?: find("application_action_picker_save"))==null){"Cancelled press opened picker"}}
            val upDown=SystemClock.uptimeMillis();touch(MotionEvent.ACTION_DOWN,upDown,rect.centerX().toFloat(),rect.centerY().toFloat())
            touch(MotionEvent.ACTION_UP,upDown,rect.centerX().toFloat(),rect.centerY().toFloat())
            await("Pointer release did not open picker"){(find("application_capability_save") ?: find("application_action_picker_save"))!=null}
        }
        fun awaitNavigationWindow() {
            // The new page can already expose semantics while its previous native Dialog
            // still owns focus during exit. Inject Back only after Activity ownership returns.
            await("Navigation Activity did not regain window focus") {activity?.window?.decorView?.hasWindowFocus()==true}
        }
        fun hideIme(inSheet:Boolean=false) {
            if(inSheet)await("Node sheet did not own window focus") {find("node_config_save")?.root?.hasWindowFocus()==true}
            else awaitNavigationWindow()
            ui{nodes().map{it.root}.distinct().forEach{root->(app.getSystemService(InputMethodManager::class.java)).hideSoftInputFromWindow(root.windowToken,0)}}
            await("IME did not hide"){nodes().none{ViewCompat.getRootWindowInsets(it.root)?.isVisible(WindowInsetsCompat.Type.ime())==true}}
        }
        fun back() {
            awaitNavigationWindow()
            check(runner.uiAutomation.rootInActiveWindow?.packageName?.toString()==app.packageName){"Owned UI lost foreground"}
            ui {backInput.put(JSONObject().put("activityWindowFocused",activity!!.window.decorView.hasWindowFocus())
                .put("pickerVisible",(find("application_capability_save") ?: find("application_action_picker_save"))!=null)
                .put("imeVisible",nodes().any {ViewCompat.getRootWindowInsets(it.root)?.isVisible(WindowInsetsCompat.Type.ime())==true}))}
            runner.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK);runner.waitForIdleSync();SystemClock.sleep(300)
        }
        fun changeAndBackImmediately(before:String,after:String,provider:String,component:Boolean,
                                     child:NodeEditSession,parent:CommandEditSession,rule:RuleDefinition) {
            hideIme()
            await("Missing editable value $before"){field(before)!=null}
            // Same main-thread input turn: no idle, frame, or recomposition can
            // enable a stale composition-only dirty guard before this real dispatcher.
            ui {
                check(field(before)!!.node.config[SemanticsActions.SetText].action?.invoke(AnnotatedString(after))==true)
                activity!!.onBackPressedDispatcher.onBackPressed()
            }
            await("Immediate dirty input lost its discard dialog"){find("node_discard_confirm")!=null}
            check(!child.closed && parent.working.value==rule)
            immediateBack.put(JSONObject().put("provider",provider).put("component",component)
                .put("sameMainTurn",true).put("discardShown",true).put("draftOpen",!child.closed)
                .put("parentUnchanged",parent.working.value==rule))
        }
        fun reopenPicker() {
            await("Missing application picker entry"){find("选择应用")!=null}
            ui {
                var n=find("选择应用")!!.node
                while(!n.config.contains(SemanticsActions.OnClick))n=requireNotNull(n.parent)
                val click=requireNotNull(n.config[SemanticsActions.OnClick].action)
                // Two callbacks in one event must push only one new visit.
                check(click());check(click())
            }
            runner.waitForIdleSync()
        }
        fun checkReopenedPicker(original:String,provider:String,component:Boolean) {
            await("Reopened picker retained discarded input or dialog") {
                (find("application_capability_save") ?: find("application_action_picker_save"))!=null && field(original)!=null && find("node_discard_confirm")==null
            }
            reopenedPickers.put(JSONObject().put("provider",provider).put("component",component)
                .put("originalSelection",true).put("discardDialogAbsent",true))
        }
        fun rotate(orientation:Int) {
            val monitor=runner.addMonitor(MainActivity::class.java.name,null,false)
            try {ui{activity!!.requestedOrientation=orientation};activity=runner.waitForMonitorWithTimeout(monitor,10_000) as? MainActivity ?: error("No actual activity recreation")}
            finally {runner.removeMonitor(monitor)}
            runner.waitForIdleSync();SystemClock.sleep(500)
        }
        fun openedNode():NodeEditSession {
            var result:NodeEditSession?=null
            await("No active node draft") {
                result=nodes().mapNotNull{it.node.config.getOrNull(SemanticsProperties.TestTag)}
                    .filter{it.startsWith("node_editor_")}.mapNotNull{repo.edits.nodeEdit(it.removePrefix("node_editor_"))}.lastOrNull()
                result!=null
            }
            return requireNotNull(result).also { ownedDrafts += it }
        }
        fun start(rule:RuleDefinition) {
            check(!rule.enabled && rule == rule.commandContent()) { "Navigation fixture must match persisted command semantics" }
            owned+=rule.id;repo.save(rule)
            val persistedRule=repo.getRule(rule.id)
            check(persistedRule==rule) { "Fixture differs before UI opens: expected=${Wire.json.encodeToString(RuleDefinition.serializer(),rule)}, stored=${Wire.json.encodeToString(RuleDefinition.serializer(),persistedRule)}" }
            runBlocking{repo.edits.open(rule.id,persistedRule,true).declineRecovery()}
            activity=runner.startActivitySync(Intent(app,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            ui{activity!!.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)}
            if(activity!!.resources.configuration.orientation!=android.content.res.Configuration.ORIENTATION_PORTRAIT)rotate(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT)
            tap(if(rule.isCommand)"一键指令" else "自动指令");tap(rule.name)
        }
        try {
            repo.runtime.value=EditorUiChecks.FakeRuntime(repo).apply { protocol=ApplicationCapabilities.MIN_RUNTIME_VERSION }
            // These are visible test themes, not configuration commits. Async persistence
            // races the rule CAS and would test our fixture instead of navigation.
            repo.previewAppearance{savedAppearance.copy(themeMode="LIGHT",scalePercent=100)}
            for(definition in ApplicationCapabilities.definitions) {
                val original=app.packageName;val changed="$original.selected"
                val node=definition.script!!.copy(configuration=mapOf("packageName" to JsonPrimitive(original)))
                val rule=RuleDefinition(name="应用导航验证 ${definition.name} ${SystemClock.uptimeMillis()}",hook=null,
                    automatic=definition.kind==CapabilityKind.CONDITION,triggers=emptyList(),
                    conditions=if(definition.kind==CapabilityKind.CONDITION)listOf(node)else emptyList(),
                    actions=if(definition.kind==CapabilityKind.ACTION)listOf(node)else listOf(ScriptNode(language=Language.MVEL,source="42")))
                start(rule);tap("node_row_${node.id}");await("No application sheet"){find("node_config_cancel")!=null}
                val parent=requireNotNull(repo.edits.find(rule.id));val child=openedNode()
                for(theme in listOf("LIGHT","DARK","MONET_LIGHT","MONET_DARK")) {
                    repo.previewAppearance{it.copy(themeMode=theme)};runner.waitForIdleSync();SystemClock.sleep(600)
                    pressCancel("选择应用","${node.provider}-$theme");hideIme();back()
                    await("Unchanged picker did not return"){find("node_config_cancel")!=null}
                }
                repo.previewAppearance{it.copy(themeMode="LIGHT")};SystemClock.sleep(400);tap("选择应用")
                changeAndBackImmediately(original,changed,node.provider,false,child,parent,rule)
                check(child.value.node!!.configuration["packageName"]==JsonPrimitive(original));tap("继续编辑")
                await("Continue lost selection"){field(changed)!=null}
                rotate(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE);await("Rotation lost picker draft"){field(changed)!=null}
                rotate(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);await("Return rotation lost picker draft"){field(changed)!=null}
                check(!child.closed && child.value.node!!.configuration["packageName"]==JsonPrimitive(original));check(parent.working.value==rule)
                hideIme();back();tap("node_discard_confirm");await("Picker discard did not return to sheet"){find("node_config_cancel")!=null}
                check(child.value.node!!.configuration["packageName"]==JsonPrimitive(original))
                reopenPicker();checkReopenedPicker(original,node.provider,false)
                setText(original,changed);hideIme();tap(if(node.provider in ApplicationPackageTargets.providers) "application_action_picker_save" else "application_capability_save")
                await("Picker save did not return"){find("node_config_cancel")!=null}
                check(child.value.node!!.configuration["packageName"]==JsonPrimitive(changed));check(parent.working.value==rule)
                // Measure an actual docked IME in the WindowDialog before cancelling the parent node.
                await("Missing saved package input"){field(changed)!=null}
                var input:Entry?=null;ui{input=field(changed);check(input!!.node.config.getOrNull(SemanticsActions.RequestFocus)?.action?.invoke()==true);app.getSystemService(InputMethodManager::class.java).showSoftInput(input!!.root,InputMethodManager.SHOW_IMPLICIT)}
                dockedImeShot(changed,node.provider)
                hideIme(inSheet=true);tap("node_config_cancel")
                await("Parent node not discarded"){child.closed};check(parent.working.value==rule) { "Cancelling child changed parent draft" };check(repo.getRule(rule.id)==rule) { "Cancelling child changed committed rule" }
                tap("node_row_${node.id}");val fresh=openedNode();check(fresh.key!=child.key);tap("选择应用")
                setText(original,changed);hideIme();tap(if(node.provider in ApplicationPackageTargets.providers) "application_action_picker_save" else "application_capability_save");tap("node_config_save")
                await("Node confirmation missing"){fresh.closed};check(parent.working.value.fragment(definition.kind,node.id)?.node?.configuration?.get("packageName")==JsonPrimitive(changed));check(repo.getRule(rule.id)==rule)
                back();tap("放弃");check(repo.getRule(rule.id)==rule)
                passed.put("${node.provider}: actual_navigation_continue_discard_rotate_ime_press_cancel_release_and_parent_boundary")
                ui{activity!!.finish()};activity=null
            }
            // Component instances share the picker but apply bound arguments only on confirm.
            for(definition in ApplicationCapabilities.definitions) {
                val provider=definition.script!!.provider;val original=app.packageName;val changed="$original.component"
                val node=ScriptNode(component=CapabilityRef(definition.id,definition.version,mapOf("packageName" to JsonPrimitive(original))))
                val rule=RuleDefinition(name="应用组件返回验证 $provider ${SystemClock.uptimeMillis()}",hook=null,
                    automatic=definition.kind==CapabilityKind.CONDITION,triggers=emptyList(),
                    conditions=if(definition.kind==CapabilityKind.CONDITION)listOf(node)else emptyList(),
                    actions=if(definition.kind==CapabilityKind.ACTION)listOf(node)else listOf(ScriptNode(language=Language.MVEL,source="42")))
                start(rule);tap("node_row_${node.id}");await("No component application sheet"){find("node_config_cancel")!=null}
                val parent=requireNotNull(repo.edits.find(rule.id));val child=openedNode()
                tap("选择应用");changeAndBackImmediately(original,changed,provider,true,child,parent,rule)
                tap("继续编辑");await("Component continue lost selection"){field(changed)!=null}
                hideIme();back();tap("node_discard_confirm")
                await("Component discard did not return to sheet"){find("node_config_cancel")!=null}
                check(child.value.node!!.component!!.arguments["packageName"]==JsonPrimitive(original))
                reopenPicker();checkReopenedPicker(original,provider,true);hideIme();back()
                await("Reopened component picker did not return"){find("node_config_cancel")!=null}
                tap("node_config_cancel");check(child.closed && parent.working.value==rule) { "Cancelling component changed parent draft" };check(repo.getRule(rule.id)==rule) { "Cancelling component changed committed rule" }
                ui{activity!!.finish()};activity=null
            }
            for(provider in listOf(ExecutionDomains.ACTION,ExecutionDomains.CONDITION)) {
                val leaf=ScriptNode(language=Language.MVEL,source="true")
                val node=ScriptNode(provider=provider,configuration=ExecutionDomains.config(ExecutionDomainSpec(
                    actions=if(provider==ExecutionDomains.ACTION)listOf(leaf)else emptyList(),
                    condition=if(provider==ExecutionDomains.CONDITION)FlowCondition(children=listOf(FlowCondition(node=leaf)))else FlowCondition())))
                val kind=ExecutionDomains.kind(node)
                val rule=RuleDefinition(name="执行域旋转验证 $provider ${SystemClock.uptimeMillis()}",hook=null,
                    automatic=kind==CapabilityKind.CONDITION,triggers=emptyList(),
                    conditions=if(kind==CapabilityKind.CONDITION)listOf(node)else emptyList(),
                    actions=if(kind==CapabilityKind.ACTION)listOf(node)else listOf(ScriptNode(language=Language.MVEL,source="42")))
                start(rule);tap("node_row_${node.id}");await("No domain page"){find("execution_domain_editor")!=null}
                val child=openedNode();val parent=requireNotNull(repo.edits.find(rule.id))
                tap("执行策略");tap("顺序");check(ExecutionDomains.parse(child.value.node!!).execution==FlowExecution.SEQUENTIAL)
                rotate(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE);await("Domain not restored"){find("execution_domain_editor")!=null}
                check(openedNode().key==child.key && !child.closed && ExecutionDomains.parse(child.value.node!!).execution==FlowExecution.SEQUENTIAL)
                rotate(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);await("Portrait domain not restored"){find("execution_domain_editor")!=null}
                check(parent.working.value==rule);tap("node_config_save");await("Domain not confirmed"){child.closed}
                check(ExecutionDomains.parse(parent.working.value.fragment(kind,node.id)!!.node!!).execution==FlowExecution.SEQUENTIAL)
                check(repo.getRule(rule.id)==rule);back();tap("放弃");check(repo.getRule(rule.id)==rule)
                passed.put("$provider: actual_navigation_rotation_strategy_and_parent_discard")
                ui{activity!!.finish()};activity=null
            }
            evidence.put("status","passed")
        } catch(t:Throwable) {
            evidence.put("status","failed").put("error",android.util.Log.getStackTraceString(t))
            // Capture the actual failed route before cleanup removes its window/draft.
            // A returned key event is not evidence that navigation or IME completed.
            try {
                shot("failure").recycle()
                ui {
                    val snapshot=JSONArray()
                    nodes().forEach { entry ->
                        val config=entry.node.config
                        val tag=config.getOrNull(SemanticsProperties.TestTag)
                        val text=config.getOrNull(SemanticsProperties.Text)?.joinToString(" | "){it.text}
                        val editable=config.getOrNull(SemanticsProperties.EditableText)?.text
                        val description=config.getOrNull(SemanticsProperties.ContentDescription)?.joinToString(" | ")
                        if(tag!=null || text!=null || editable!=null || description!=null) snapshot.put(JSONObject()
                            .put("tag",tag).put("text",text).put("editable",editable).put("description",description)
                            .put("clickable",config.contains(SemanticsActions.OnClick)).put("bounds",bounds(entry).toShortString()))
                    }
                    evidence.put("failureSemantics",snapshot)
                    evidence.put("failureDrafts",JSONArray().apply {ownedDrafts.forEach {put(JSONObject()
                        .put("key",it.key).put("closed",it.closed).put("modified",it.modified))}})
                    evidence.put("failureWindowFocus",activity?.window?.decorView?.hasWindowFocus())
                }
            } catch(recording:Throwable) { evidence.put("failureCaptureError",android.util.Log.getStackTraceString(recording)) }
            throw t
        }
        finally {
            val cleanup=JSONArray()
            fun release(label:String,block:()->Unit) {try{block()}catch(t:Throwable){cleanup.put("$label: ${android.util.Log.getStackTraceString(t)}")}}
            release("activity") {ui{activity?.finish()}}
            ownedDrafts.toList().asReversed().forEach {draft -> release("draft ${draft.key}") {runBlocking{draft.discard()}}}
            owned.forEach {id ->
                release("parent $id") {runBlocking{repo.edits.find(id)?.discard()}}
                release("fixture $id") {repo.delete(id)}
            }
            release("runtime") {repo.runtime.value=savedRuntime}
            release("appearance") {repo.previewAppearance{savedAppearance}}
            evidence.put("passed",passed).put("ime",imeEvidence).put("press",pressEvidence)
                .put("cleanupComplete",cleanup.length()==0)
            if(cleanup.length()>0)evidence.put("status","failed").put("cleanupErrors",cleanup)
            // Evidence storage may fail. Complete every owned cleanup attempt before
            // writing so a full/unavailable filesystem cannot skip the releases above.
            File(directory,"navigation.json").writeText(evidence.toString(2))
            if(cleanup.length()>0)error("Owned navigation fixture cleanup failed: $cleanup")
        }
        return evidence
    }
}
