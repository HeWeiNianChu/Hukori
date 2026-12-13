package com.hewei.hukori.validation

import android.app.Activity
import android.content.Intent
import android.os.*
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.runtime.*
import com.hewei.hukori.HukoriApplication
import com.hewei.hukori.MainActivity
import kotlinx.coroutines.runBlocking
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.RuntimeSession
import com.hewei.hukori.ui.*
import com.hewei.hukori.ui.design.HukoriAppTheme
import kotlinx.serialization.json.*
import androidx.compose.foundation.layout.Column
import java.io.File

object TimeToastUiChecks {
    @JvmStatic fun run(runner: HukoriInstrumentation) {
        check(runner.targetContext.packageName == "com.hewei.hukori.time.editorcheck") { "Only isolated time fixture is allowed" }
        val dir=File(runner.targetContext.getExternalFilesDir(null),"time-toast-ui").apply { mkdirs() }
        Thread.setDefaultUncaughtExceptionHandler { _, e -> File(dir,"uncaught.txt").writeText(e.stackTraceToString());kotlin.system.exitProcess(2) }
        var activity: MainActivity?=null
        var spec by mutableStateOf(TriggerSpec(TimeTriggers.AT))
        var toast by mutableStateOf<ScriptNode?>(null)
        fun ui(block:()->Unit)=runner.runOnMainSync(block)
        fun root():AccessibilityNodeInfo? { if(Build.VERSION.SDK_INT>=34)runner.uiAutomation.clearCache();return runner.uiAutomation.rootInActiveWindow?.takeIf { it.packageName?.toString() == runner.targetContext.packageName } }
        fun find(node:AccessibilityNodeInfo?,text:String):AccessibilityNodeInfo? {
            if(node==null)return null
            if(node.isVisibleToUser && (node.text?.toString()==text || node.contentDescription?.toString()==text || node.viewIdResourceName==text))return node
            for(i in 0 until node.childCount)find(node.getChild(i),text)?.let{return it}
            return null
        }
        fun await(text:String):AccessibilityNodeInfo {
            val until=SystemClock.elapsedRealtime()+10000
            while(SystemClock.elapsedRealtime()<until) {find(root(),text)?.let{return it};SystemClock.sleep(80)}
            error("Missing UI: $text")
        }
        fun click(text:String) {
            val target=await(text);var n:AccessibilityNodeInfo?=target
            while(n!=null && !n.isClickable)n=n.parent
            if(n!=null) check(n.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            else {
                // Some Miuix menu items expose text but handle touch through pointerInput.
                check(root()!=null) { "Owned fixture lost foreground" }
                val rect=android.graphics.Rect();target.getBoundsInScreen(rect);check(!rect.isEmpty)
                val t=SystemClock.uptimeMillis()
                for(action in listOf(MotionEvent.ACTION_DOWN,MotionEvent.ACTION_UP)) {
                    val event=MotionEvent.obtain(t,t+40,action,rect.exactCenterX(),rect.exactCenterY(),0)
                    check(runner.uiAutomation.injectInputEvent(event,true));event.recycle()
                }
            }
            SystemClock.sleep(300)
        }
        fun inputs(n:AccessibilityNodeInfo?):List<AccessibilityNodeInfo> = if(n==null)emptyList() else
            (if(n.isVisibleToUser&&n.isEditable)listOf(n)else emptyList())+(0 until n.childCount).flatMap{inputs(n.getChild(it))}
        fun edit(node:AccessibilityNodeInfo,text:String) {check(node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT,Bundle().apply{putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,text)}));SystemClock.sleep(150)}
        fun capture(name:String) {runner.uiAutomation.takeScreenshot()?.let { b->File(dir,"$name.png").outputStream().use{b.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it)};b.recycle()}}
        val checks=ArrayList<String>()
        try {
            activity=runner.startActivitySync(Intent(runner.targetContext,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            val app=runner.targetContext.applicationContext as HukoriApplication
            val repo=app.repository
            repo.runtime.value=EditorUiChecks.FakeRuntime(repo).apply { protocol=15 }
            val parent=runBlocking { repo.edits.open("new-rule",newCommandDefinition(false),false).also { it.declineRecovery() } }
            val viewModel=HukoriViewModel(app)
            ui {activity!!.setContent {HukoriApp(vm=viewModel,initialRoute=Route.Editor("",false))}}
            await("添加触发器")
            for(definition in TimeTriggers.definitions) {
                val provider=requireNotNull(definition.trigger).provider
                click("添加触发器");edit(await("picker_search"),definition.name)
                await("picker_select_${definition.id}");capture("entry-${provider}")
                click("picker_select_${definition.id}");await("星期");capture("entry-form-${provider}")
                if(provider==TimeTriggers.AT)click("取消") else click("返回")
                await("选择触发器");click("返回");await("添加触发器")
                check(parent.working.value.triggerInstances().isEmpty()) { "Opening/cancelling a trigger changed the parent" }
                checks+="picker to configuration ${provider}"
            }
            fun scrollable(node:AccessibilityNodeInfo?):AccessibilityNodeInfo? {
                if(node==null)return null
                if(node.isScrollable)return node
                for(i in 0 until node.childCount)scrollable(node.getChild(i))?.let{return it}
                return null
            }
            repeat(3) { if(find(root(),"添加动作")==null) {scrollable(root())?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD);SystemClock.sleep(250)} }
            click("添加动作");edit(await("picker_search"),"吐司");await("picker_select_${ToastCapability.definition.id}");capture("entry-toast")
            click("picker_select_${ToastCapability.definition.id}");await("来源");await("时长");capture("entry-form-toast");click("取消")
            check(parent.working.value.actions.isEmpty()) { "Opening/cancelling toast changed the parent" }
            checks+="picker to toast configuration and cancel"
            runBlocking {parent.discard()}
            ui {activity!!.setContent {HukoriAppTheme {PageList(if(toast==null)spec.title() else "显示吐司",{}) {item {Column {
                if(toast==null)TriggerFields(spec){spec=it} else ToastFields(toast!!){toast=it}
            }}}}}}
            await("定时点");click("星期");click("周一");runner.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK);SystemClock.sleep(250)
            ui {check("1" !in TimeTriggers.text(spec,"weekdays").split(','))};checks+="weekday selection"
            click("时间");click("设置方式");click("输入")
            val fields=inputs(root());check(fields.size==2);edit(fields[0],"23");edit(fields[1],"17")
            click("取消");ui{check(TimeTriggers.text(spec,"time","09:00")=="09:00")};checks+="picker cancel preserves parent"
            click("时间");val again=inputs(root());check(again.size==2);edit(again[0],"23");edit(again[1],"17")
            click("设置方式");click("滚轮");await("23 时");await("17 分");capture("wheel")
            val bounds=android.graphics.Rect();await("17 分").getBoundsInScreen(bounds)
            val x=bounds.exactCenterX();val center=bounds.exactCenterY();val t=SystemClock.uptimeMillis()
            for(i in 0..8) {
                val action=when(i){0->MotionEvent.ACTION_DOWN;8->MotionEvent.ACTION_UP;else->MotionEvent.ACTION_MOVE}
                val event=MotionEvent.obtain(t,t+i*30L,action,x,center-i*12f,0)
                check(runner.uiAutomation.injectInputEvent(event,true));event.recycle();SystemClock.sleep(30)
            }
            SystemClock.sleep(1200);click("确定")
            ui {val chosen=TimeTriggers.minute(TimeTriggers.text(spec,"time"));check(chosen/60==23);check(chosen%60!=17)}
            checks+="input to wheel keeps value and wheel scroll updates minute"
            for(provider in listOf(TimeTriggers.RANDOM,TimeTriggers.PERIOD)) {
                ui {spec=TriggerSpec(provider,configuration=mapOf("start" to JsonPrimitive("23:00"),"end" to JsonPrimitive("01:00"),"count" to JsonPrimitive("2")))}
                await(TimeTriggers.title(provider));await("触发次数")
                ui {check(TimeTriggers.parse(spec).durationMinutes==120);check(TimeTriggers.summary(spec).contains("次日"))}
                if(provider==TimeTriggers.PERIOD) {click("排程方式");click("固定时间间隔");await("时间间隔");click("间隔单位");click("小时");ui{check(TimeTriggers.parse(spec).intervalMinutes==60)}}
                capture(provider.substringAfterLast('.'));checks+=provider
            }
            ui {toast=ScriptNode(provider=ToastCapability.SHOW,configuration=mapOf("message" to JsonPrimitive("应弦测试")))}
            await("显示吐司");click("来源");click("软件吐司（应弦）");click("时长");click("长吐司")
            ui {check(ToastCapability.parse(toast!!)==ToastConfiguration("APP","应弦测试","LONG"))};capture("toast");checks+="toast editor"
            RuntimeSession(runner.targetContext).use { session ->
                for(duration in listOf("SHORT","LONG")) {
                    val rule=RuleDefinition(id="toast-$duration",hook=null,actions=listOf(ScriptNode(provider=ToastCapability.SHOW,configuration=mapOf("source" to JsonPrimitive("APP"),"duration" to JsonPrimitive(duration),"message" to JsonPrimitive("应弦${if(duration=="SHORT")"短" else "长"}吐司测试")))))
                    val id=session.execute(Wire.json.encodeToString(RuleDefinition.serializer(),rule))
                    val until=SystemClock.elapsedRealtime()+10000
                    var records=emptyList<ExecutionRecord>()
                    do {SystemClock.sleep(50);records=Wire.json.decodeFromString(session.recordsJson())} while(records.none{it.id==id&&it.status!=RunStatus.RUNNING}&&SystemClock.elapsedRealtime()<until)
                    check(records.single{it.id==id}.status==RunStatus.SUCCESS);checks+="app toast $duration submitted"
                }
            }
            File(dir,"result.json").writeText(buildJsonObject{put("status","passed");put("checks",JsonArray(checks.map(::JsonPrimitive)));put("scope","owned app only; system alarms and system toast not executed")}.toString())
            runner.finish(Activity.RESULT_OK,Bundle().apply{putString("stream","HUKORI_TIME_TOAST_UI passed=${checks.size}\n")})
        } catch(e:Throwable) {
            capture("failure");File(dir,"failure.txt").writeText(e.stackTraceToString())
            runner.finish(Activity.RESULT_CANCELED,Bundle().apply{putString("stream","HUKORI_TIME_TOAST_UI failed\n${e.stackTraceToString()}")})
        } finally {activity?.let{ui{it.finish()}}}
    }
}
