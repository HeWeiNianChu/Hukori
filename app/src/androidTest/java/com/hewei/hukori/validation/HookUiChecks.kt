package com.hewei.hukori.validation

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import com.hewei.hukori.HukoriApplication
import com.hewei.hukori.model.*
import java.io.File

object HookUiChecks {
    @JvmStatic fun run(runner:Instrumentation) {
        check(runner.targetContext.packageName=="com.hewei.hukori.backendtest"){"owned package required"}
        val repo=(runner.targetContext.applicationContext as HukoriApplication).repository
        val id="owned-hook-editor-review";var failed:Throwable?=null
        val output=File(runner.targetContext.getExternalFilesDir(null),"hook-ui-${System.currentTimeMillis()}").apply{mkdirs()}
        try {
            repo.save(RuleDefinition(id=id,name="Hook UI review",enabled=false,hook=HookSpec(),actions=emptyList()))
            runner.startActivitySync(runner.targetContext.packageManager.getLaunchIntentForPackage(runner.targetContext.packageName)!!.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            fun nodes(node:AccessibilityNodeInfo?):List<AccessibilityNodeInfo> = if(node==null||!node.refresh())emptyList() else listOf(node)+(0 until node.childCount).flatMap{nodes(node.getChild(it))}
            fun root():AccessibilityNodeInfo? {
                runCatching{runner.uiAutomation.javaClass.getMethod("clearCache").invoke(runner.uiAutomation)}
                return runner.uiAutomation.rootInActiveWindow?.also{check(it.packageName==runner.targetContext.packageName){"foreground_changed"}}
            }
            fun find(text:String):AccessibilityNodeInfo?=nodes(root()).firstOrNull{it.text?.toString()==text||it.contentDescription?.toString()==text||it.hintText?.toString()==text}
            fun click(text:String){val until=System.currentTimeMillis()+8000;var n:AccessibilityNodeInfo?=null
                var tries=0
                while(System.currentTimeMillis()<until){n=find(text);if(n!=null)break;if(tries++%4==3)nodes(runner.uiAutomation.rootInActiveWindow).firstOrNull{it.isScrollable}?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD);Thread.sleep(150)}
                var target=checkNotNull(n){"UI missing $text"};while(!target.isClickable&&target.parent!=null)target=target.parent
                check(target.performAction(AccessibilityNodeInfo.ACTION_CLICK)){"click failed $text"};Thread.sleep(350)
            }
            click("自动指令");click("Hook UI review");click("Method Hook")
            click("同步表达式与方法修改");click("添加同步表达式")
            val until=System.currentTimeMillis()+5000
            while(find("上下文变量")==null&&System.currentTimeMillis()<until){nodes(runner.uiAutomation.rootInActiveWindow).firstOrNull{it.isScrollable}?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD);Thread.sleep(150)}
            File(output,"before-assert-tree.txt").writeText(nodes(runner.uiAutomation.rootInActiveWindow).joinToString("\n"){"${it.className}: text=${it.text} desc=${it.contentDescription} hint=${it.hintText} editable=${it.isEditable}"})
            check(find("MVEL 表达式 1")!=null){"expression field missing from accessibility tree"};check(find("上下文变量")!=null){"context field missing from accessibility tree"}
            fun edit(label:String,value:String){var container:AccessibilityNodeInfo?=checkNotNull(find(label));var target:AccessibilityNodeInfo?=null
                repeat(6){if(target==null&&container!=null){target=nodes(container).firstOrNull{it.isEditable};container=container?.parent}}
                checkNotNull(target){"not editable: $label"}
                check(target!!.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT,Bundle().apply{putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,value)}));Thread.sleep(300)}
            edit("MVEL 表达式 1","param.returnAndSkip(7)");edit("上下文变量","captured")
            val saved=requireNotNull(repo.edits.find(id)).working.value
            check(saved.hook?.expressions?.single()==HookExpression("param.returnAndSkip(7)","captured"))
            runner.uiAutomation.takeScreenshot().let{bitmap->File(output,"hook-editor.png").outputStream().use{bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it)};bitmap.recycle()}
            File(output,"tree.txt").writeText(nodes(runner.uiAutomation.rootInActiveWindow).joinToString("\n"){"${it.className}: ${it.text} / ${it.contentDescription}"})
        }catch(e:Throwable){failed=e;File(output,"failure.txt").writeText(android.util.Log.getStackTraceString(e))
            runCatching{runner.uiAutomation.takeScreenshot().let{bitmap->File(output,"failure.png").outputStream().use{bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it)};bitmap.recycle()}}}
        finally{runCatching{repo.delete(id);repo.clearDraft(id)}.onFailure{if(failed==null)failed=it}}
        runner.finish(if(failed==null)Activity.RESULT_OK else Activity.RESULT_CANCELED,Bundle().apply{putString("directory",output.path);putString("stream","HUKORI_HOOK_UI passed=${failed==null}");failed?.let{putString("stack",android.util.Log.getStackTraceString(it))}})
    }
}
