package com.hewei.hukori.validation

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import android.view.MotionEvent
import android.graphics.Rect
import androidx.activity.compose.setContent
import androidx.compose.runtime.*
import com.hewei.hukori.MainActivity
import com.hewei.hukori.model.*
import com.hewei.hukori.model.ApplicationTriggers as A
import com.hewei.hukori.ui.*
import com.hewei.hukori.ui.design.HukoriAppTheme
import kotlinx.serialization.json.*
import top.yukonga.miuix.kmp.basic.Card
import java.io.File

/** Only the isolated form is exercised. No system rule is saved, enabled, or executed. */
object ApplicationTriggerUiChecks {
    @JvmStatic fun run(runner:Instrumentation) {
        check(runner.targetContext.packageName=="com.hewei.hukori.appevents.editorcheck")
        val directory=File(runner.targetContext.getExternalFilesDir(null),"application-triggers-${System.currentTimeMillis()}").apply {mkdirs()}
        var activity:MainActivity?=null
        var spec by mutableStateOf(TriggerSpec(A.ACTIVITY))
        var passed=0
        fun ui(block:()->Unit) {var failure:Throwable?=null;runner.runOnMainSync {try {block()}catch(t:Throwable){failure=t}};failure?.let {throw it}}
        fun nodes(node:AccessibilityNodeInfo?):List<AccessibilityNodeInfo> = if(node==null)emptyList() else listOf(node)+(0 until node.childCount).flatMap {nodes(node.getChild(it))}
        fun root():AccessibilityNodeInfo? {
            if(android.os.Build.VERSION.SDK_INT>=34)runner.uiAutomation.clearCache()
            else runner.uiAutomation.serviceInfo=runner.uiAutomation.serviceInfo
            return runner.uiAutomation.rootInActiveWindow
        }
        fun scroll(up:Boolean):Boolean {
            val bounds=Rect();root()?.getBoundsInScreen(bounds) ?: return false
            val x=bounds.left+bounds.width()*.025f
            val from=bounds.top+bounds.height()*(if(up).35f else .70f)
            val to=from+bounds.height()*(if(up).20f else -.20f)
            val start=SystemClock.uptimeMillis()
            fun touch(action:Int,y:Float,time:Long) {MotionEvent.obtain(start,time,action,x,y,0).also {it.source=android.view.InputDevice.SOURCE_TOUCHSCREEN;runner.uiAutomation.injectInputEvent(it,true);it.recycle()}}
            touch(MotionEvent.ACTION_DOWN,from,start)
            repeat(5) {i->SystemClock.sleep(35);touch(MotionEvent.ACTION_MOVE,from+(to-from)*(i+1)/5,SystemClock.uptimeMillis())}
            touch(MotionEvent.ACTION_UP,to,SystemClock.uptimeMillis());SystemClock.sleep(200)
            return true
        }
        fun top(){repeat(8){scroll(true)}}
        fun await(text:String):AccessibilityNodeInfo {
            val deadline=SystemClock.elapsedRealtime()+12000
            while(SystemClock.elapsedRealtime()<deadline) {
                nodes(root()).firstOrNull {it.isVisibleToUser && (it.text?.toString()==text || it.contentDescription?.toString()==text)}?.let {return it}
                scroll(false);SystemClock.sleep(120)
            }
            error("Missing UI: $text")
        }
        fun click(text:String) {
            var node=await(text)
            node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SHOW_ON_SCREEN.id)
            runner.waitForIdleSync();SystemClock.sleep(350)
            node=await(text)
            val bounds=Rect();node.getBoundsInScreen(bounds)
            check(bounds.width()>0 && bounds.height()>0) {"Empty click bounds: $text"}
            val time=SystemClock.uptimeMillis()
            MotionEvent.obtain(time,time,MotionEvent.ACTION_DOWN,bounds.exactCenterX(),bounds.exactCenterY(),0).also {it.source=android.view.InputDevice.SOURCE_TOUCHSCREEN;runner.uiAutomation.injectInputEvent(it,true);it.recycle()}
            SystemClock.sleep(70)
            MotionEvent.obtain(time,SystemClock.uptimeMillis(),MotionEvent.ACTION_UP,bounds.exactCenterX(),bounds.exactCenterY(),0).also {it.source=android.view.InputDevice.SOURCE_TOUCHSCREEN;runner.uiAutomation.injectInputEvent(it,true);it.recycle()}
            runner.waitForIdleSync();SystemClock.sleep(400)
        }
        fun input(label:String,text:String) {
            var container:AccessibilityNodeInfo?=await(label)
            var field:AccessibilityNodeInfo?=null
            repeat(6) {
                if(field==null) {field=nodes(container).firstOrNull {it.isEditable && it.isVisibleToUser};container=container?.parent}
            }
            checkNotNull(field) {"Missing input: $label"}
            check(field!!.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT,Bundle().apply {putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,text)}));SystemClock.sleep(250)
        }
        fun capture(name:String) {runner.uiAutomation.takeScreenshot()?.let {bitmap->File(directory,"$name.png").outputStream().use {bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it)};bitmap.recycle()}}
        try {
            activity=runner.startActivitySync(Intent(runner.targetContext,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            ui {activity!!.setContent {HukoriAppTheme {key(spec.provider) {PageList(A.title(spec.provider),{}) {item {Card {ApplicationTriggerFields(spec){spec=it}}}}}}}}
            A.definitions.forEach {definition->
                ui {spec=requireNotNull(definition.trigger)};runner.waitForIdleSync();SystemClock.sleep(300);top();await(definition.name)
                if(spec.provider!=A.TASK) {val first=A.events(spec.provider).entries.first();click(first.value);ui {check(first.key !in A.selectedEvents(spec))}}
                click("监听应用");capture("${spec.provider}-after-app-selector")
                File(directory,"${spec.provider}-after-app-selector.txt").writeText(nodes(root()).joinToString("\n") {"${it.className} click=${it.isClickable} visible=${it.isVisibleToUser} text=${it.text}"})
                input("手动填写包名","com.hewei.hukori.uninstalledfixture");click("添加包名")
                ui {check(A.strings(spec,"apps")==setOf("com.hewei.hukori.uninstalledfixture"))}
                click("完成应用选择")
                if(spec.provider in A.displayProviders) {click("显示器范围");click("全部显示器");ui {check(A.text(spec,"display")=="ALL")}}
                if(spec.provider==A.PROCESS) {click("名称匹配方式");click("正则匹配");top();input("进程名称（可选）","com\\.hewei\\..*")}
                if(spec.provider==A.NOTIFICATION) {click("移除原因");click("用户操作");ui {check(A.text(spec,"reason")=="USER")}}
                ui {
                    CapabilityRules.validateTrigger(spec)
                    val encoded=Wire.json.encodeToString(TriggerSpec.serializer(),spec)
                    check(Wire.json.decodeFromString<TriggerSpec>(encoded)==spec)
                    check(A.summary(spec).contains("com.hewei.hukori.uninstalledfixture"))
                }
                top();capture(spec.provider.replace('.','-'));passed++
            }
            File(directory,"result.txt").writeText("HUKORI_APPLICATION_TRIGGER_UI passed=$passed failed=0\n")
            runner.finish(Activity.RESULT_OK,Bundle().apply {putString("stream","HUKORI_APPLICATION_TRIGGER_UI passed=$passed failed=0");putString("directory",directory.absolutePath)})
        }catch(t:Throwable) {
            File(directory,"accessibility.txt").writeText(nodes(root()).joinToString("\n") { "${it.className} editable=${it.isEditable} text=${it.text} hint=${it.hintText}" });capture("failure");File(directory,"failure.txt").writeText(android.util.Log.getStackTraceString(t))
            runner.finish(Activity.RESULT_CANCELED,Bundle().apply {putString("stream","HUKORI_APPLICATION_TRIGGER_UI passed=$passed failed=1\n${android.util.Log.getStackTraceString(t)}");putString("directory",directory.absolutePath)})
        }finally {activity?.let {ui {it.finish()}}}
    }
}
