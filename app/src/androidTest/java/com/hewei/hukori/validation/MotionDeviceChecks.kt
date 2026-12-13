package com.hewei.hukori.validation

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.ui.semantics.SemanticsOwner
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getAllSemanticsNodes
import kotlin.math.roundToInt
import com.hewei.hukori.HukoriApplication
import com.hewei.hukori.MainActivity
import com.hewei.hukori.data.CommandClipboard
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.editor.EditorPreferencesStore
import com.hewei.hukori.ui.editor.ShortcutLayout
import io.github.rosemoe.sora.widget.CodeEditor
import io.github.rosemoe.sora.widget.schemes.EditorColorScheme
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Interaction and geometry checks in this task's ordinary app UID, using only owned fixtures. */
object MotionDeviceChecks {
    @JvmStatic fun run(runner: Instrumentation, part: String = "all") {
        check(runner.targetContext.packageName in setOf("com.hewei.hukori.motion.editorcheck", "com.hewei.hukori.picker.editorcheck"))
        val app=runner.targetContext.applicationContext as HukoriApplication
        val repo=app.repository
        val directory=File(app.getExternalFilesDir(null),"motion-${System.currentTimeMillis()}").apply {mkdirs()}
        val passed=JSONArray()
        var activity: Activity?=null
        fun ui(block:()->Unit) {var failure:Throwable?=null;runner.runOnMainSync {try{block()}catch(e:Throwable){failure=e}};failure?.let {throw it}}
        fun root():AccessibilityNodeInfo? {
            if(android.os.Build.VERSION.SDK_INT>=34)runner.uiAutomation.clearCache()
            else runner.uiAutomation.serviceInfo=runner.uiAutomation.serviceInfo
            return runner.uiAutomation.rootInActiveWindow?.takeIf {it.packageName?.toString()==app.packageName}
        }
        fun find(node:AccessibilityNodeInfo?,text:String):AccessibilityNodeInfo? {
            if(node==null)return null
            if(node.isVisibleToUser && (node.text?.toString()==text || node.contentDescription?.toString()==text || node.viewIdResourceName==text))return node
            repeat(node.childCount) {find(node.getChild(it),text)?.let {return it}};return null
        }
        fun waitFor(message:String,block:()->Boolean) {
            val until=SystemClock.uptimeMillis()+12000
            while(!block()){check(SystemClock.uptimeMillis()<until){message};SystemClock.sleep(40)}
        }
        fun await(text:String):AccessibilityNodeInfo {waitFor("Missing $text") {find(root(),text)!=null};return find(root(),text)!!}
        fun bounds(text:String)=Rect().also {await(text).getBoundsInScreen(it)}
        fun click(text:String,pause:Long=280) {
            val original=await(text);var node:AccessibilityNodeInfo?=original
            while(node!=null && !node.isClickable)node=node.parent
            if(node!=null)check(node.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            else {
                val rect=Rect().also(original::getBoundsInScreen);val start=SystemClock.uptimeMillis()
                for(action in listOf(MotionEvent.ACTION_DOWN,MotionEvent.ACTION_UP)) {
                    val event=MotionEvent.obtain(start,SystemClock.uptimeMillis(),action,rect.centerX().toFloat(),rect.centerY().toFloat(),0).apply {source=android.view.InputDevice.SOURCE_TOUCHSCREEN}
                    try {check(runner.uiAutomation.injectInputEvent(event,true))}finally {event.recycle()}
                }
            }
            if(pause>0)SystemClock.sleep(pause)
        }
        fun back(){runner.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK);SystemClock.sleep(400)}
        fun hideIme() {
            ui {(app.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
                .hideSoftInputFromWindow(activity!!.window.decorView.windowToken,0)}
            SystemClock.sleep(300)
        }
        fun capture(name:String) {runner.uiAutomation.takeScreenshot()?.let {b->File(directory,"$name.png").outputStream().use {b.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it)};b.recycle()}}
        fun field(node:AccessibilityNodeInfo?):AccessibilityNodeInfo? {if(node==null)return null;if(node.isVisibleToUser && node.isEditable)return node;repeat(node.childCount){field(node.getChild(it))?.let {return it}};return null}
        fun text(tag:String,value:String) {
            click(tag)
            val node=requireNotNull(field(await(tag))) {"No input $tag"}
            check(node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT,Bundle().apply {putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,value)}))
            SystemClock.sleep(240)
        }
        fun swipe(up:Boolean) {
            val r=Rect().also {root()!!.getBoundsInScreen(it)};val start=SystemClock.uptimeMillis()
            val y=r.height()*(if(up).7f else .35f);val delta=r.height()*(if(up)-.35f else .35f)
            fun send(action:Int,point:Float){val e=MotionEvent.obtain(start,SystemClock.uptimeMillis(),action,r.width()*.8f,point,0).apply {source=android.view.InputDevice.SOURCE_TOUCHSCREEN};try{runner.uiAutomation.injectInputEvent(e,true)}finally{e.recycle()}}
            send(MotionEvent.ACTION_DOWN,y);repeat(15){send(MotionEvent.ACTION_MOVE,y+delta*(it+1)/15);SystemClock.sleep(15)};send(MotionEvent.ACTION_UP,y+delta);SystemClock.sleep(300)
        }
        fun scrollTo(tag:String) {repeat(14){if(find(root(),tag)!=null)return;swipe(true)};error("Cannot scroll to $tag")}
        fun rotate(orientation:Int) {
            val monitor=runner.addMonitor(MainActivity::class.java.name,null,false)
            try {ui {activity!!.requestedOrientation=orientation};activity=requireNotNull(runner.waitForMonitorWithTimeout(monitor,10000));SystemClock.sleep(600)}
            finally {runner.removeMonitor(monitor)}
        }
        fun editor():CodeEditor {
            fun visit(view:android.view.View):CodeEditor? {
                if(!view.isShown)return null
                if(view is CodeEditor)return view
                if(view is android.view.ViewGroup)for(i in view.childCount-1 downTo 0)visit(view.getChildAt(i))?.let{return it}
                return null
            }
            if(android.os.Looper.myLooper()==android.os.Looper.getMainLooper())return requireNotNull(visit(activity!!.window.decorView))
            var result:CodeEditor?=null;ui {result=visit(activity!!.window.decorView)};return requireNotNull(result)
        }
        fun semantics():SemanticsOwner {
            fun owner(view:android.view.View):SemanticsOwner? {
                if(view.javaClass.name=="androidx.compose.ui.platform.AndroidComposeView")
                    return view.javaClass.getMethod("getSemanticsOwner").invoke(view) as SemanticsOwner
                if(view is android.view.ViewGroup)repeat(view.childCount) {owner(view.getChildAt(it))?.let {return it}}
                return null
            }
            return requireNotNull(owner(activity!!.window.decorView))
        }
        fun semanticNode(tag:String)=semantics().getAllSemanticsNodes(mergingEnabled=false)
            .first {it.config.getOrElse(SemanticsProperties.TestTag) {""}==tag}
        fun semanticBounds(tag:String):Rect {
            val rect=semanticNode(tag).boundsInWindow
            return Rect(rect.left.roundToInt(),rect.top.roundToInt(),rect.right.roundToInt(),rect.bottom.roundToInt())
        }
        fun gesture(cancel:Boolean,name:String) {
            val r=Rect().also {root()!!.getBoundsInScreen(it)}
            val before=runner.uiAutomation.takeScreenshot()!!
            val start=SystemClock.uptimeMillis();val end=r.width()*.38f
            fun send(action:Int,x:Float){val e=MotionEvent.obtain(start,SystemClock.uptimeMillis(),action,x,r.height()*.65f,0).apply {source=android.view.InputDevice.SOURCE_TOUCHSCREEN};try{check(runner.uiAutomation.injectInputEvent(e,true))}finally{e.recycle()}}
            send(MotionEvent.ACTION_DOWN,1f)
            try {
                repeat(18){send(MotionEvent.ACTION_MOVE,end*(it+1)/18);SystemClock.sleep(16)}
                val after=runner.uiAutomation.takeScreenshot()!!
                var changed=0;var total=0
                for(y in r.height()/10 until r.height()*9/10 step 6)for(x in r.width()/12 until r.width()*3/4 step 6){total++;if(before.getPixel(x,y)!=after.getPixel(x,y))changed++}
                File(directory,"$name-progress.png").outputStream().use {after.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it)};after.recycle()
                check(changed>total/30) {"Page did not follow predictive gesture: $changed/$total"}
            } finally {before.recycle();send(if(cancel)MotionEvent.ACTION_CANCEL else MotionEvent.ACTION_UP,end)}
            SystemClock.sleep(500)
        }
        val direct=newCommandDefinition(true).copy(id="owned-motion-direct",name="动效验证",description="描述验证",
            actions=listOf(ScriptNode(id="motion-a",source="var sample = 1 + 2;\nsample;")))
        val automatic=newCommandDefinition(false).copy(id="owned-motion-auto",name="自动动效验证",enabled=false,
            triggers=listOf(TriggerInstance(id="motion-t",spec=TriggerSpec(provider=Providers.BROADCAST,hook=null,broadcast=BroadcastSpec(actions=setOf("owned.motion.event"))))),
            conditions=listOf(ScriptNode(id="motion-c",source="true")),actions=listOf(ScriptNode(id="motion-auto-a",source="42")))
        val oldAppearance=repo.appearance.value
        fun cleanOwnedFixtures() {
            val ids=repo.allCards().map { it.id }.filter { id ->
                listOf("owned-scroll-", "owned-catalog-", "owned-surface-", "picker-owned-").any(id::startsWith)
            }.toSet()
            if(ids.isNotEmpty()) repo.deleteRules(ids)
        }
        try {
            cleanOwnedFixtures()
            repo.save(direct);repo.save(automatic)
            runBlocking {for(rule in listOf(direct,automatic))repo.edits.open(rule.id,rule,true).also {it.declineRecovery();it.discard()}}
            repo.runtime.value=EditorUiChecks.FakeRuntime(repo)
            repo.setLayout(true,ListPreferences(columns=1));repo.setLayout(false,ListPreferences(columns=1))
            repo.setAppearance {it.copy(themeMode="LIGHT",scalePercent=100)}
            ui {EditorPreferencesStore.get(app).updateLayout(ShortcutLayout())}
            activity=runner.startActivitySync(Intent(app,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            await(direct.name)
            if(part=="scroll") {
                for (command in listOf(true,false)) for (count in listOf(3,18)) for (theme in listOf("LIGHT","DARK")) {
                    val fixture = newCommandDefinition(command).copy(id="owned-scroll-$command-$count-$theme",
                        name="滚动验证 $command $count $theme", description="", enabled=false,
                        actions=List(count) { ScriptNode(id="owned-scroll-node-$it", source="true") })
                    repo.save(fixture)
                    runBlocking { repo.edits.open(fixture.id,fixture,true).also { it.declineRecovery(); it.discard() } }
                    repo.setAppearance { it.copy(themeMode=theme) }
                    click(if(command) "一键指令" else "自动指令")
                    click(fixture.name); await("command_title"); SystemClock.sleep(500)
                    for (up in listOf(false,true)) {
                        ui { check(semanticNode("command_node_list").config[SemanticsActions.ScrollBy].action?.invoke(0f,if(up) 100000f else -100000f) == true) }
                        SystemClock.sleep(500)
                        var viewport=Rect(); var row=Rect(); var menu=Rect()
                        ui {
                            viewport=semanticBounds("command_node_list")
                            val visible=semantics().getAllSemanticsNodes(mergingEnabled=false).first {
                                it.config.getOrElse(SemanticsProperties.TestTag) {""}.startsWith("node_row_owned-scroll-node-") &&
                                    it.boundsInWindow.height > 100 && it.boundsInWindow.top >= viewport.top
                            }
                            val id=visible.config[SemanticsProperties.TestTag].removePrefix("node_row_")
                            row=semanticBounds("node_row_$id"); menu=semanticBounds("node_menu_$id")
                        }
                        CommandScrollFrameChecks.check(runner,directory,"$command-$count-$theme-$up",viewport,row,menu,up)
                        SystemClock.sleep(350)
                    }
                    passed.put("${command}_${count}_${theme}_both_edges_move_with_surface")
                    back(); await(fixture.name)
                }
                File(directory,"result.json").writeText(JSONObject().put("passed",passed).put("failed",0).toString(2))
                runner.finish(Activity.RESULT_OK,Bundle().apply { putString("result",directory.absolutePath); putInt("passed",passed.length()) })
                return
            }
            if(part=="catalog") {
                val fixture=direct.copy(id="owned-catalog-insertion",name="目录新增过渡",description="",actions=emptyList())
                repo.save(fixture)
                runBlocking {repo.edits.open(fixture.id,fixture,true).also {it.declineRecovery();it.discard()}}
                click(fixture.name);await("command_title");SystemClock.sleep(500)
                val session=repo.edits.find(fixture.id)!!
                for(index in 0..2) {
                    var initial=0
                    ui {initial=semanticBounds("node_paste_area_ACTION").top}
                    if(index==0)click("add_node_ACTION") else {
                        click("node_menu_${session.working.value.actions.first {it.language==Language.JS}.id}")
                        click(if(index==1)"在上方插入" else "在下方插入")
                    }
                    val language=listOf("JavaScript","MVEL 表达式","Shell 命令")[index]
                    click(language);await("editor_thread");click("保存节点");await("command_title")
                    check(session.working.value.actions.size==index+1)
                    val id=session.working.value.actions.first {it.language==listOf(Language.JS,Language.MVEL,Language.SHELL)[index]}.id
                    click("node_row_$id");await("editor_thread")
                    val samples=mutableListOf<Int>()
                    val callback=object:android.view.Choreographer.FrameCallback {
                        override fun doFrame(time:Long) {
                            // Covered entries intentionally hide semantics until navigation finishes.
                            semantics().getAllSemanticsNodes(mergingEnabled=false).firstOrNull {
                                it.config.getOrElse(SemanticsProperties.TestTag) {""}=="node_paste_area_ACTION"
                            }?.let {samples+=it.boundsInWindow.top.roundToInt()}
                            android.view.Choreographer.getInstance().postFrameCallback(this)
                        }
                    }
                    ui {android.view.Choreographer.getInstance().postFrameCallback(callback)}
                    try {
                        runner.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                        await("command_title")
                        SystemClock.sleep(650)
                    }
                    finally {ui {android.view.Choreographer.getInstance().removeFrameCallback(callback)}}
                    await("command_title")
                    var height=0;var final=0
                    ui {height=semanticBounds("node_row_$id").height();final=semanticBounds("node_paste_area_ACTION").top}
                    File(directory,"catalog-$index.json").writeText(JSONObject().put("initial",initial).put("final",final)
                        .put("rowHeight",height).put("samples",JSONArray(samples)).toString(2))
                    check(kotlin.math.abs(final-initial-height)<=3) {"Catalog insertion wrong final height"}
                    check(samples.isNotEmpty() && samples.all { kotlin.math.abs(it-final) <= 2 }) {"Catalog insertion was deferred until return: $samples, expected $final"}
                    capture("catalog-$index-complete")
                    passed.put("catalog_${index}_to_${index+1}_is_complete_in_the_first_return_frame")
                }
                click("返回");click("放弃");await(fixture.name)
                click(direct.name);await("command_title")
                click("node_menu_motion-a");click("复制")
                check(CommandClipboard.matching(CapabilityKind.ACTION).size==1)
                click("node_menu_motion-a")
                val pasteSamples=mutableListOf<Int>()
                var pasteInitial=0
                val pasteCallback=object:android.view.Choreographer.FrameCallback {
                    override fun doFrame(time:Long) {
                        pasteSamples+=semanticBounds("node_paste_area_ACTION").top
                        android.view.Choreographer.getInstance().postFrameCallback(this)
                    }
                }
                ui { pasteInitial=semanticBounds("node_paste_area_ACTION").top;android.view.Choreographer.getInstance().postFrameCallback(pasteCallback) }
                try { click("在下方粘贴",0);SystemClock.sleep(650) }
                finally { ui { android.view.Choreographer.getInstance().removeFrameCallback(pasteCallback) } }
                val pasted=repo.edits.find(direct.id)!!.working.value.actions
                check(pasted.size==2 && pasted[0].id=="motion-a" && pasted[1].id!="motion-a")
                var pasteFinal=0
                ui { pasteFinal=semanticBounds("node_paste_area_ACTION").top }
                check(pasteSamples.count {it>pasteInitial+3 && it<pasteFinal-3}>=2) { "In-place paste lost its reveal: $pasteSamples" }
                File(directory,"inline-paste.json").writeText(JSONObject().put("initial",pasteInitial).put("final",pasteFinal).put("samples",JSONArray(pasteSamples)).toString(2))
                capture("inline-paste-complete")
                passed.put("in_place_menu_paste_adds_once_and_visibly_expands")
                click("返回");click("放弃");await(direct.name)
                val auto = newCommandDefinition(false).copy(id="owned-catalog-types",name="三类返回首帧",triggers=emptyList(),conditions=emptyList(),actions=emptyList())
                repo.save(auto)
                runBlocking { repo.edits.open(auto.id,auto,true).also { it.declineRecovery(); it.discard() } }
                click("自动指令");click(auto.name);await("command_title")
                for (kind in listOf(CapabilityKind.TRIGGER,CapabilityKind.CONDITION)) {
                    click("add_node_$kind");await("picker_search")
                    ui { semanticNode("picker_search").config[SemanticsActions.SetText].action?.invoke(androidx.compose.ui.text.AnnotatedString(if(kind==CapabilityKind.TRIGGER) "广播" else "JavaScript")) }
                    click(if(kind==CapabilityKind.TRIGGER) "picker_select_builtin.trigger.broadcast" else "picker_select_builtin.condition.js")
                    await(if(kind==CapabilityKind.TRIGGER) "node_config_save" else "editor_thread")
                    click(if(kind==CapabilityKind.TRIGGER) "node_config_save" else "保存节点")
                    await("command_title")
                    val working=repo.edits.find(auto.id)!!.working.value
                    val id=if(kind==CapabilityKind.TRIGGER) working.triggerInstances().single().id else working.conditions.single().id
                    click("node_row_$id");await(if(kind==CapabilityKind.TRIGGER) "node_config_save" else "editor_thread")
                    val samples=mutableListOf<Int>()
                    val callback=object:android.view.Choreographer.FrameCallback {
                        override fun doFrame(time:Long) {
                            semantics().getAllSemanticsNodes(mergingEnabled=false).firstOrNull { it.config.getOrElse(SemanticsProperties.TestTag) {""}=="node_row_$id" }
                                ?.let { samples += it.boundsInWindow.height.roundToInt() }
                            android.view.Choreographer.getInstance().postFrameCallback(this)
                        }
                    }
                    ui { android.view.Choreographer.getInstance().postFrameCallback(callback) }
                    try { back();await("command_title");SystemClock.sleep(350) }
                    finally { ui { android.view.Choreographer.getInstance().removeFrameCallback(callback) } }
                    var full=0
                    ui { full=semanticBounds("node_row_$id").height() }
                    check(full>0 && samples.isNotEmpty() && samples.all { kotlin.math.abs(it-full)<=2 }) { "$kind was not complete on first return frame: $samples" }
                    File(directory,"catalog-$kind.json").writeText(JSONObject().put("full",full).put("samples",JSONArray(samples)).toString(2))
                    passed.put("${kind}_complete_in_first_return_frame")
                }
                click("返回");click("放弃");await(auto.name)
                File(directory,"result.json").writeText(JSONObject().put("passed",passed).put("failed",0).toString(2))
                runner.finish(Activity.RESULT_OK,Bundle().apply {putString("result",directory.absolutePath);putInt("passed",passed.length())})
                return
            }
            if(part=="surfaces") {
                for(theme in listOf("LIGHT","DARK")) for(kind in CapabilityKind.entries) {
                    val fixture = newCommandDefinition(kind==CapabilityKind.ACTION).copy(
                        id="owned-surface-${kind.name}",name="底色验证 ${kind.name}",
                        triggers=if(kind==CapabilityKind.TRIGGER) List(2) { index ->
                            automatic.triggerInstances().single().copy(id="surface-$kind-$index")
                        } else emptyList(),
                        conditions=if(kind==CapabilityKind.CONDITION) List(2) { ScriptNode(id="surface-$kind-$it",source="true") } else emptyList(),
                        actions=if(kind==CapabilityKind.ACTION) List(2) { ScriptNode(id="surface-$kind-$it",source="42") } else emptyList())
                    repo.save(fixture)
                    runBlocking { repo.edits.open(fixture.id,fixture,true).also {it.declineRecovery();it.discard()} }
                    repo.setAppearance {it.copy(themeMode=theme)}
                    click(if(fixture.isCommand) "一键指令" else "自动指令")
                    click(fixture.name);await("command_title");SystemClock.sleep(600)
                    for(index in listOf(1,0)) {
                        val id="surface-$kind-$index"
                        var surface=Rect();var rowHeight=0;var radius=0
                        ui {
                            val top=semanticBounds("node_row_surface-$kind-0")
                            val bottom=semanticBounds("node_paste_area_$kind")
                            surface=Rect(top.left,top.top,bottom.right,bottom.bottom)
                            rowHeight=semanticBounds("node_row_$id").height()
                            radius=(16*activity!!.resources.displayMetrics.density).roundToInt()
                        }
                        NodeSurfaceFrameChecks.check(activity!!,directory,"$theme-$kind-${index+1}-to-$index",surface,rowHeight,radius) {
                            ui {
                                check(semanticNode("delete_node_$id").config[SemanticsActions.OnClick].action!!.invoke())
                                val live=repo.edits.find(fixture.id)!!.working.value
                                check(when(kind) {
                                    CapabilityKind.TRIGGER->live.triggerInstances().none {it.id==id}
                                    CapabilityKind.CONDITION->live.conditions.none {it.id==id}
                                    CapabilityKind.ACTION->live.actions.none {it.id==id}
                                }) {"Deletion was deferred until the animation ended"}
                            }
                        }
                        passed.put("${theme}_${kind}_${index+1}_to_${index}_opaque_surface_stable_corners")
                    }
                    // Reuse the same parent-owned transition for zero -> one and one -> two.
                    // Restore fixture IDs through the editor's real session, as catalog/paste do.
                    for(index in listOf(0,1)) {
                        val row = when(kind) {
                            CapabilityKind.TRIGGER -> NodeFragment(kind,trigger=fixture.triggerInstances()[index])
                            CapabilityKind.CONDITION -> NodeFragment(kind,node=fixture.conditions[index])
                            CapabilityKind.ACTION -> NodeFragment(kind,node=fixture.actions[index])
                        }
                        var surface=Rect();var rowHeight=0;var radius=0
                        ui {
                            val bottom=semanticBounds("node_paste_area_$kind")
                            val live=repo.edits.find(fixture.id)!!.working.value
                            val firstId=when(kind) {
                                CapabilityKind.TRIGGER->live.triggerInstances().firstOrNull()?.id
                                CapabilityKind.CONDITION->live.conditions.firstOrNull()?.id
                                CapabilityKind.ACTION->live.actions.firstOrNull()?.id
                            }
                            val top=if(index==0)bottom else semanticBounds("node_row_$firstId")
                            surface=Rect(top.left,top.top,bottom.right,bottom.bottom)
                            radius=(16*activity!!.resources.displayMetrics.density).roundToInt()
                        }
                        // The corresponding removal reports measured the original rendered row.
                        val removal=JSONObject(File(directory,"$theme-$kind-${index+1}-to-$index-frames.json").readText())
                        rowHeight=-removal.getInt("heightChange")
                        NodeSurfaceFrameChecks.check(activity!!,directory,"$theme-$kind-$index-to-${index+1}",surface,rowHeight,radius,inserting=true) {
                            ui {
                                val session=repo.edits.find(fixture.id)!!
                                session.update(session.working.value.insertNode(InsertionTarget(kind),row))
                                check(when(kind) {
                                    CapabilityKind.TRIGGER->session.working.value.triggerInstances().size
                                    CapabilityKind.CONDITION->session.working.value.conditions.size
                                    CapabilityKind.ACTION->session.working.value.actions.size
                                }==index+1)
                            }
                        }
                        passed.put("${theme}_${kind}_${index}_to_${index+1}_shared_transition_surface_and_corners")
                    }
                    if(kind==CapabilityKind.ACTION) {
                        val session=repo.edits.find(fixture.id)!!
                        val original=session.working.value
                        val reversing=ScriptNode(id="surface-reverse",source="42")
                        val positions=mutableListOf<Int>()
                        var frameFailure:Throwable?=null
                        val callback=object:android.view.Choreographer.FrameCallback {
                            override fun doFrame(time:Long) {
                                try {positions+=semanticBounds("node_paste_area_ACTION").top}
                                catch(failure:Throwable) {frameFailure=failure}
                                android.view.Choreographer.getInstance().postFrameCallback(this)
                            }
                        }
                        ui {
                            android.view.Choreographer.getInstance().postFrameCallback(callback)
                            session.update(original.copy(actions=original.actions+reversing))
                        }
                        try {
                            SystemClock.sleep(75)
                            ui {session.update(original)}
                            SystemClock.sleep(50)
                            ui {session.update(original.copy(actions=original.actions+reversing))}
                            SystemClock.sleep(650)
                        } finally {ui {android.view.Choreographer.getInstance().removeFrameCallback(callback)}}
                        frameFailure?.let {throw it}
                        ui {
                            check(session.working.value.actions.last().id==reversing.id)
                            val height=semanticBounds("node_row_surface-reverse").height()
                            // No stale exit may discard the restored visual, and reversals must not
                            // jump directly between zero and the full row height.
                            check(height>0)
                            check(positions.zipWithNext().all {(a,b)->kotlin.math.abs(b-a)<height*.7f})
                        }
                        File(directory,"$theme-reversing-node.json").writeText(JSONArray(positions).toString())
                        passed.put("${theme}_insertion_removal_restoration_reverses_without_jump_or_stale_cleanup")
                    }
                    click("返回");click("放弃");await(fixture.name)
                }
                File(directory,"result.json").writeText(JSONObject().put("passed",passed).put("failed",0).toString(2))
                runner.finish(Activity.RESULT_OK,Bundle().apply {putString("result",directory.absolutePath);putInt("passed",passed.length())})
                return
            }
            if(part!="editor") {
            click(direct.name)
            await("command_title");SystemClock.sleep(600)
            gesture(true,"01-clean-command-cancel");await("command_title")
            gesture(false,"02-clean-command-back");await(direct.name)
            check(repo.edits.find(direct.id)==null)
            passed.put("clean_command_predictive_preview_cancel_complete_and_session_cleanup")

            click(direct.name);val shortHeight=bounds("command_title").height()
            text("command_title","自动换行标题很长中文混合English标题".repeat(5));hideIme()
            check(bounds("command_title").height()>shortHeight*2)
            text("command_description",(1..9).joinToString("\n"){"第 $it 行描述自适应高度"});hideIme()
            val description=bounds("command_description")
            check(description.height()>shortHeight*3)
            capture("03-wrapping-fields")
            back();await("保存更改？");click("放弃");await(direct.name)
            check(repo.getRule(direct.id)==direct)
            passed.put("title_wrap_description_beyond_six_lines_discard_preserves_saved_rule")

            click(direct.name);click("command_description_toggle");waitFor("Description did not collapse"){find(root(),"command_description")==null}
            click("command_description_toggle");await("command_description");back();await(direct.name)
            passed.put("direct_description_can_collapse_and_toggle_is_not_a_document_edit")

            click("自动指令");await(automatic.name);click("command_enabled_filter")
            waitFor("Disabled command remained in enabled filter"){find(root(),automatic.name)==null}
            click("command_enabled_filter");click(automatic.name)
            check(find(root(),"command_description")==null)
            val gap=bounds("node_row_motion-t").top-bounds("section_title_TRIGGER").bottom
            click("command_description_toggle",0)
            val frames=JSONArray()
            repeat(8){SystemClock.sleep(20);val tree=root();val heading=find(tree,"section_title_TRIGGER");val node=find(tree,"node_row_motion-t");if(heading!=null && node!=null){val h=Rect().also(heading::getBoundsInScreen);val n=Rect().also(node::getBoundsInScreen);frames.put(n.top-h.bottom)}}
            SystemClock.sleep(300)
            check(kotlin.math.abs(bounds("node_row_motion-t").top-bounds("section_title_TRIGGER").bottom-gap)<=2)
            capture("04-description-expanded");File(directory,"description-gaps.json").writeText(frames.toString())
            click("command_description_toggle");back();await(automatic.name)
            passed.put("enabled_filter_and_description_sections_move_as_one_block")

            click(automatic.name);await("command_title")
            val removalSamples=JSONObject()
            for ((kind,id) in listOf(CapabilityKind.TRIGGER to "motion-t", CapabilityKind.CONDITION to "motion-c", CapabilityKind.ACTION to "motion-auto-a")) {
                val tag="add_node_$kind"
                var initial=Rect();var final=Rect();var nodeHeight=0
                val samples=mutableListOf<Int>()
                var frameFailure:Throwable?=null
                lateinit var callback:android.view.Choreographer.FrameCallback
                ui {
                    initial=semanticBounds(tag);nodeHeight=semanticBounds("node_row_$id").height()
                    callback=android.view.Choreographer.FrameCallback {
                        try {samples+=semanticBounds(tag).top;android.view.Choreographer.getInstance().postFrameCallback(callback)}
                        catch(failure:Throwable) {frameFailure=failure}
                    }
                    android.view.Choreographer.getInstance().postFrameCallback(callback)
                    check(semanticNode("delete_node_$id").config[SemanticsActions.OnClick].action!!.invoke())
                    val live=repo.edits.find(automatic.id)!!.working.value
                    check(when(kind) { CapabilityKind.TRIGGER -> live.triggerInstances().isEmpty(); CapabilityKind.CONDITION -> live.conditions.isEmpty(); CapabilityKind.ACTION -> live.actions.isEmpty() })
                }
                try {SystemClock.sleep(600)} finally {ui {android.view.Choreographer.getInstance().removeFrameCallback(callback);final=semanticBounds(tag)}}
                frameFailure?.let {throw it}
                removalSamples.put(kind.name,JSONObject().put("before",initial.toShortString()).put("after",final.toShortString()).put("tops",JSONArray(samples)))
                File(directory,"removal-motion.json").writeText(removalSamples.toString(2))
                check(initial.left==final.left && initial.width()==final.width() && initial.height()==final.height())
                check(kotlin.math.abs(initial.top-final.top-nodeHeight)<=3) {"Removal changed the wrong amount: $kind $initial -> $final, row=$nodeHeight"}
                check(samples.count {it>final.top+3 && it<initial.top-3}>=2) {"No intermediate removal positions: $kind $samples"}
                check(samples.zipWithNext().all {(a,b)->b<=a+2}) {"Removal bounced: $kind $samples"}
                removalSamples.put(kind.name,JSONObject().put("before",initial.toShortString()).put("after",final.toShortString()).put("tops",JSONArray(samples)))
            }
            capture("15-all-node-types-removed")
            File(directory,"removal-motion.json").writeText(removalSamples.toString(2))
            // Several removals while earlier exits are active must not restore a stale working copy.
            val rapid=List(3) {ScriptNode(id="motion-rapid-$it",source="$it")}
            ui {val session=repo.edits.find(automatic.id)!!;session.update(session.working.value.copy(actions=rapid))}
            await("delete_node_motion-rapid-2");SystemClock.sleep(400)
            click("delete_node_motion-rapid-0",0);click("delete_node_motion-rapid-1",0);click("delete_node_motion-rapid-2",0)
            waitFor("Rapid deletions not applied") {repo.edits.find(automatic.id)!!.working.value.actions.isEmpty()}
            SystemClock.sleep(650)
            check(find(root(),"node_row_motion-rapid-0")==null && find(root(),"node_row_motion-rapid-1")==null && find(root(),"node_row_motion-rapid-2")==null)
            back();click("放弃");await(automatic.name)
            check(repo.getRule(automatic.id)==automatic)
            passed.put("all_three_node_types_remove_immediately_animate_without_bounce_and_rapid_removal_preserves_draft")

            click("一键指令");click(direct.name+" 菜单");await("删除")
            val menu=bounds("command_popup");val screen=Rect().also {root()!!.getBoundsInScreen(it)}
            check(menu.height()<=screen.height()*.8+2)
            val density=app.resources.displayMetrics.density
            check(menu.width()<250*density) {"Command popup is wider than its content: $menu"}
            File(directory,"menu-bounds.json").writeText(JSONObject().put("bounds",menu.toShortString()).put("density",density).toString())
            capture("05-home-menu");back();click(direct.name)
            click("node_menu_motion-a")
            await("禁用");capture("06-node-menu");click("复制")
            check(CommandClipboard.matching(CapabilityKind.ACTION).size==1)
            click("node_menu_motion-a");click("在下方粘贴",0)
            waitFor("Paste did not update working session"){repo.edits.find(direct.id)?.working?.value?.actions?.size==2}
            SystemClock.sleep(300);val two=repo.edits.find(direct.id)!!.working.value.actions
            check(two[0].id=="motion-a" && two[1].id!="motion-a")
            capture("07-pasted-row")
            ui {CommandClipboard.copy(NodeFragment(CapabilityKind.ACTION,node=ScriptNode(source="43")))}
            click("node_menu_motion-a");click("在上方粘贴");await("粘贴动作")
            val clipboardId=CommandClipboard.matching(CapabilityKind.ACTION).first().id
            click("clipboard_entry_$clipboardId");await("command_title")
            waitFor("Clipboard result missing"){repo.edits.find(direct.id)?.working?.value?.actions?.size==3}
            text("command_title","粘贴后编辑标题");hideIme()
            check(repo.edits.find(direct.id)!!.working.value.actions.size==3)
            back();click("放弃");await(direct.name)
            passed.put("menus_natural_height_paste_both_paths_and_shared_session_not_overwritten")
            }

            click(direct.name);click("node_row_motion-a");await("保存节点");SystemClock.sleep(500)
            gesture(true,"08-clean-code-cancel");await("保存节点")
            gesture(false,"09-clean-code-back");await("command_title")
            check(find(root(),"保存更改？")==null)
            passed.put("existing_unchanged_code_predictive_preview_cancel_complete")

            click("node_row_motion-a");await("保存节点");click("editor_shortcut_SEARCH")
            text("editor_search_query","sample");SystemClock.sleep(450)
            val previous=bounds("editor_search_previous");val next=bounds("editor_search_next");val replace=bounds("editor_replace_toggle")
            val mode=bounds("editor_search_mode");val aa=bounds("editor_search_case")
            // Accessibility includes 48dp touch slop; the first cell's slop is clipped at the row edge.
            // Both visual frames are 40dp; compare height and allow only that edge clipping in hit bounds.
            check(mode.height()==aa.height() && kotlin.math.abs(mode.width()-aa.width())<=aa.height()/6) {"Mode bounds=$mode, Aa=$aa"}
            check(aa.right+2<=bounds("editor_search_count").left) {"Aa hit area overlaps the match count"}
            click("editor_search_case");check(bounds("editor_search_count").left>=aa.right+2)
            capture("16-Aa-selected-gap");click("editor_search_case")
            File(directory,"search-hit-bounds.json").writeText(JSONObject().put("mode",mode.toShortString()).put("Aa",aa.toShortString()).toString())
            repo.executions.notice.value="键盘上方提示验证"
            await("键盘上方提示验证");SystemClock.sleep(250)
            // The panel's accessibility bounds may be clipped by an overlapping snackbar.
            // Require the first action to remain visible and compare the complete notice container.
            val noticeBounds=bounds("hukori_notice_content")
            val firstShortcut=bounds("editor_shortcut_UNDO")
            check(noticeBounds.bottom<=firstShortcut.top) {"Notice $noticeBounds overlaps first shortcut $firstShortcut"}
            File(directory,"notice-bounds.json").writeText(JSONObject().put("notice",noticeBounds.toShortString()).put("firstShortcut",firstShortcut.toShortString()).toString())
            capture("10-notice-above-keyboard-toolbar")
            repo.executions.notice.value=""
            click("editor_replace_toggle")
            fun sameHorizontal(a:Rect,b:Rect)=a.left==b.left && a.right==b.right && a.height()==b.height()
            check(sameHorizontal(previous,bounds("editor_search_previous")) && sameHorizontal(next,bounds("editor_search_next")) && sameHorizontal(replace,bounds("editor_replace_toggle")))
            ui {
                check(!editor().colorScheme.isDark) {"Light editor marked as dark"}
                check(editor().colorScheme.getColor(EditorColorScheme.MATCHED_TEXT_BACKGROUND)==android.graphics.Color.YELLOW)
                check(editor().colorScheme.getColor(EditorColorScheme.SELECTED_TEXT_BACKGROUND)==android.graphics.Color.YELLOW)
                check(editor().colorScheme.getColor(EditorColorScheme.TEXT_SELECTED)==android.graphics.Color.BLACK)
            }
            ui {
                val scheme=editor().colorScheme
                File(directory,"search-colors-light.json").writeText(JSONObject().put("dark",scheme.isDark)
                    .put("match",String.format("#%08X",scheme.getColor(EditorColorScheme.MATCHED_TEXT_BACKGROUND)))
                    .put("selection",String.format("#%08X",scheme.getColor(EditorColorScheme.SELECTED_TEXT_BACKGROUND)))
                    .put("selectedText",String.format("#%08X",scheme.getColor(EditorColorScheme.TEXT_SELECTED))).toString(2))
            }
            click("editor_search_next")
            ui {check(editor().colorScheme.getColor(EditorColorScheme.SELECTED_TEXT_BACKGROUND)==android.graphics.Color.YELLOW)}
            capture("10-search-reserved-slots-yellow")
            click("editor_search_cancel");hideIme();click("返回");await("command_title")
            passed.put("search_controls_stationary_Aa_geometry_native_yellow_and_notice_above_ime_toolbar")

            repeat(3) { attempt ->
                click("node_row_motion-a");await("保存节点")
                ui {editor().commitText("// quick edit\n")};back();await("保存更改？")
                click("继续编辑");ui {editor().undo()};SystemClock.sleep(400)
                gesture(false,"11-undo-clean-back-$attempt");await("command_title")
                check(find(root(),"保存更改？")==null)
            }
            passed.put("immediate_native_edit_exit_protected_and_undo_restores_predictive_back")

            repo.setAppearance {it.copy(themeMode="DARK")};SystemClock.sleep(400);capture("12-dark-command")
            click("node_row_motion-a");await("保存节点");click("editor_shortcut_SEARCH");text("editor_search_query","sample");SystemClock.sleep(400)
            ui {
                check(editor().colorScheme.isDark)
                check(editor().colorScheme.getColor(EditorColorScheme.MATCHED_TEXT_BACKGROUND)==android.graphics.Color.YELLOW)
                check(editor().colorScheme.getColor(EditorColorScheme.SELECTED_TEXT_BACKGROUND)==android.graphics.Color.YELLOW)
                check(editor().colorScheme.getColor(EditorColorScheme.TEXT_SELECTED)==android.graphics.Color.BLACK)
            }
            ui {
                val scheme=editor().colorScheme
                File(directory,"search-colors-dark.json").writeText(JSONObject().put("dark",scheme.isDark)
                    .put("match",String.format("#%08X",scheme.getColor(EditorColorScheme.MATCHED_TEXT_BACKGROUND)))
                    .put("selection",String.format("#%08X",scheme.getColor(EditorColorScheme.SELECTED_TEXT_BACKGROUND)))
                    .put("selectedText",String.format("#%08X",scheme.getColor(EditorColorScheme.TEXT_SELECTED))).toString(2))
            }
            capture("13-dark-search-yellow");click("editor_search_cancel");hideIme();click("返回");await("command_title")
            passed.put("dark_theme_high_contrast_buttons_and_yellow_search")

            click("返回");await("command_sort")
            rotate(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE)
            click(direct.name+" 菜单")
            val landscapeMenu=await("command_popup")
            val viewport=Rect().also(landscapeMenu::getBoundsInScreen)
            val window=Rect().also {root()!!.getBoundsInScreen(it)}
            check(viewport.height()<=window.height()*.8+2)
            check(landscapeMenu.isScrollable) {"Oversized menu has no scroll action"}
            capture("14-landscape-menu-scrollbar")
            check(landscapeMenu.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD));await("删除")
            back();rotate(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT)
            passed.put("landscape_menu_capped_at_eighty_percent_with_scrollable_remaining_actions")

            File(directory,"result.json").writeText(JSONObject().put("passed",passed).put("failed",0).toString(2))
            runner.finish(Activity.RESULT_OK,Bundle().apply {putString("result",directory.absolutePath);putInt("passed",passed.length())})
        } catch(failure:Throwable) {
            capture("failure")
            fun dump(node:AccessibilityNodeInfo?,depth:Int=0):String=if(node==null)"" else " ".repeat(depth)+"${node.text} ${node.contentDescription} ${node.viewIdResourceName} visible=${node.isVisibleToUser}\n"+(0 until node.childCount).joinToString(""){dump(node.getChild(it),depth+1)}
            File(directory,"failure-ui.txt").writeText(dump(root()))
            val trace=android.util.Log.getStackTraceString(failure)
            File(directory,"result.json").writeText(JSONObject().put("passed",passed).put("failed",trace).toString(2))
            runner.finish(Activity.RESULT_CANCELED,Bundle().apply {putString("result",directory.absolutePath);putString("error",trace)})
        } finally {repo.setAppearance {oldAppearance};activity?.let {ui {it.finish()}};cleanOwnedFixtures()}
    }
}
