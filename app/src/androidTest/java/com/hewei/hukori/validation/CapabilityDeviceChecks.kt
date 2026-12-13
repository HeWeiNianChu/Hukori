package com.hewei.hukori.validation

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import com.hewei.hukori.HukoriApplication
import com.hewei.hukori.model.*
import kotlinx.serialization.json.JsonPrimitive
import org.json.JSONObject
import java.io.File
import java.util.UUID

object CapabilityDeviceChecks {
    @JvmStatic fun run(runner:Instrumentation) {
        val context=runner.targetContext
        check(context.packageName=="com.hewei.hukori.capabilitycheck")
        val directory=File(context.getExternalFilesDir(null),"capabilities-${System.currentTimeMillis()}").apply{mkdirs()}
        Thread.setDefaultUncaughtExceptionHandler{_,e->File(directory,"uncaught.txt").writeText(e.stackTraceToString());kotlin.system.exitProcess(2)}
        val repo=(context.applicationContext as HukoriApplication).repository
        val result=JSONObject().put("scope","isolated application package; no framework connection")
        var activity:Activity?=null
        fun tree(node:AccessibilityNodeInfo?):List<AccessibilityNodeInfo> = if(node==null)emptyList()else listOf(node)+(0 until node.childCount).flatMap{tree(node.getChild(it))}
        fun find(text:String)=tree(runner.uiAutomation.rootInActiveWindow).firstOrNull{it.isVisibleToUser&&(it.text?.toString()==text||it.contentDescription?.toString()==text)}
        fun click(text:String) {
            val end=SystemClock.elapsedRealtime()+10000
            while(SystemClock.elapsedRealtime()<end){var n=find(text);while(n!=null&&!n.isClickable)n=n.parent
                if(n!=null&&n.performAction(AccessibilityNodeInfo.ACTION_CLICK)){runner.waitForIdleSync();SystemClock.sleep(400);return}
                SystemClock.sleep(100)}
            error("UI missing: $text")
        }
        fun waitFor(text:String) {
            val end=SystemClock.elapsedRealtime()+10000
            while(find(text)==null){check(SystemClock.elapsedRealtime()<end){"UI missing: $text"};SystemClock.sleep(100)}
        }
        fun capture(name:String){runner.waitForIdleSync();SystemClock.sleep(1000);val image=requireNotNull(runner.uiAutomation.takeScreenshot());File(directory,"$name.png").outputStream().use{image.compress(Bitmap.CompressFormat.PNG,100,it)};image.recycle()}
        try{
            val deadline=SystemClock.elapsedRealtime()+10000
            while(!repo.publish()){check(SystemClock.elapsedRealtime()<deadline);SystemClock.sleep(30)}
            val id="ui.${UUID.randomUUID()}"
            val d=CapabilityDefinition(id=id,name="验证组件",description="参数化组件与固定版本",category="验证",parameters=listOf(ParameterField("message","消息",required=true)),script=ScriptNode(source="hukori.params.message"))
            repo.publishCapability(d)
            val rule=RuleDefinition(id="ui-rule-${UUID.randomUUID()}",name="版本引用验证",hook=null,actions=listOf(ScriptNode(component=CapabilityRef(id,1,mapOf("message" to JsonPrimitive("hello"))))))
            repo.save(rule);check(repo.capabilityUsage(CapabilityRef(id,1)).single().ruleId==rule.id)
            val next=d.copy(version=2,description="第二版")
            repo.publishCapability(next);check(repo.getRule(rule.id).actions.single().component!!.version==1)
            repo.upgradeCapability(CapabilityRef(id,1),next,setOf(rule.id));check(repo.getRule(rule.id).actions.single().component!!.version==2)
            repo.archiveCapability(id,true);check(repo.capabilityQuery(CapabilityQuery(origin="CUSTOM",ids=setOf(id))).items.isEmpty())
            check(repo.capability(CapabilityRef(id,1))==d);repo.archiveCapability(id,false)
            val encoded=CommandTransfer.export(listOf(repo.getRule(rule.id)),components=repo.componentDependencies(listOf(repo.getRule(rule.id))))
            val preview=CommandTransfer.materialize(CommandTransfer.parse(encoded));repo.importRules(preview.rules,preview.collections,preview.components)
            check(preview.rules.none{it.enabled})
            result.put("repository_roundtrip",true)
            activity=runner.startActivitySync(context.packageManager.getLaunchIntentForPackage(context.packageName)!!.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            click("设置");click("组件库");waitFor("JavaScript");capture("catalog")
            val search=tree(runner.uiAutomation.rootInActiveWindow).first{it.isVisibleToUser&&it.isEditable}
            check(search.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT,Bundle().apply{putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,"广播")}))
            waitFor("广播发送");capture("catalog-search")
            click("创建组件");waitFor("组件类型");capture("component-editor")
            click("图标");waitFor("选择图标");capture("icon-picker")
            runner.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
            waitFor("组件类型")
            result.put("ui_navigation",true).put("catalog_search",true).put("icon_picker",true).put("passed",true)
        }catch(e:Throwable){result.put("passed",false).put("error",e.stackTraceToString());runCatching{capture("failure")}}
        finally{activity?.let{runner.runOnMainSync{it.finish()}}}
        File(directory,"result.json").writeText(result.toString(2))
        runner.finish(if(result.optBoolean("passed"))Activity.RESULT_OK else Activity.RESULT_CANCELED,Bundle().apply{putString("stream","HUKORI_CAPABILITY_UI=$result\nFILES=${directory.path}")})
    }
}
