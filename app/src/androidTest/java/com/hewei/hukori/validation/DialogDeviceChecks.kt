package com.hewei.hukori.validation

import android.app.Activity
import android.app.Instrumentation
import android.content.*
import android.graphics.Bitmap
import android.os.*
import android.view.InputDevice
import android.view.MotionEvent
import androidx.compose.runtime.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import com.hewei.hukori.HukoriApplication
import com.hewei.hukori.ui.DialogActionFields
import com.hewei.hukori.ui.HukoriViewModel
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.ui.Modifier
import com.hewei.hukori.dialog.*
import com.hewei.hukori.ipc.*
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.design.HukoriAppTheme
import top.yukonga.miuix.kmp.basic.Text
import kotlinx.serialization.json.*
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger

/** Uses only the isolated application's TYPE_APPLICATION windows, never a system process. */
object DialogDeviceChecks {
    @JvmStatic @JvmOverloads fun run(runner:Instrumentation, windowsOnly:Boolean=false, lockedFixture:Boolean=false) {
        val ctx=runner.targetContext
        check(ctx.packageName in setOf("com.hewei.hukori.dialog.editorcheck","com.hewei.hukori.runtimeui.editorcheck"))
        val directory=File(ctx.getExternalFilesDir(null),"dialog-check").apply{mkdirs()}
        val report=JSONObject().put("scope","owned application windows; no SystemUI hooks or system reload").put("windowsOnly",windowsOnly)
        var activity:ComponentActivity?=null;var host:SystemDialogHost?=null
        var bridge:com.hewei.hukori.runtime.DialogPort?=null
        var uiOwner:AutoCloseable?=null
        val handles=ConcurrentHashMap<String,AutoCloseable>()
        val leases=AtomicInteger()
        val windowThreads=ConcurrentHashMap.newKeySet<String>()
        val results=LinkedBlockingQueue<Pair<String,DialogReply>>()
        val automationFlags=runner.uiAutomation.serviceInfo.flags
        fun bridgeCall(name:String,vararg args:Any?):Any?=requireNotNull(bridge).javaClass.declaredMethods
            .single { it.name==name && it.parameterCount==args.size }.apply { isAccessible=true }.invoke(bridge,*args)
        fun tree(n:AccessibilityNodeInfo?):List<AccessibilityNodeInfo> = if(n==null)emptyList()else listOf(n)+(0 until n.childCount).flatMap{tree(n.getChild(it))}
        fun nodes():List<AccessibilityNodeInfo> {
            val roots=(runner.uiAutomation.windows.mapNotNull { it.root }+listOfNotNull(runner.uiAutomation.rootInActiveWindow))
                .filter { it.packageName?.toString()==ctx.packageName }.distinctBy { it.windowId }
            return roots.flatMap(::tree)
        }
        fun labelled(node:AccessibilityNodeInfo,text:String)=node.text?.toString()==text || node.contentDescription?.toString()==text
        fun awaitText(text:String) {
            val end=SystemClock.elapsedRealtime()+10000
            while(nodes().none{it.isVisibleToUser&&labelled(it,text)}) {
                if(SystemClock.elapsedRealtime()>=end) {
                    report.put("missingLabel",text).put("ownedLabelsAtFailure",nodes().map { "${it.text} / ${it.contentDescription} / ${it.isVisibleToUser}" }.toString())
                    runner.uiAutomation.takeScreenshot()?.let { bitmap ->
                        try { File(directory,"missing-label-before-cleanup.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG,100,it) } }
                        finally { bitmap.recycle() }
                    }
                    runCatching {
                        val dump=ParcelFileDescriptor.AutoCloseInputStream(runner.uiAutomation.executeShellCommand("dumpsys window windows")).bufferedReader().use { it.readText() }
                        val owned=dump.split(Regex("(?m)(?=^  Window #)")).filter { it.contains(ctx.packageName) }
                        File(directory,"window-state-before-cleanup.txt").writeText(owned.joinToString("\n"))
                    }
                    error("UI missing: $text")
                }
                SystemClock.sleep(50)
            }
        }
        fun click(text:String) {
            awaitText(text)
            val n=nodes().first{it.isVisibleToUser&&labelled(it,text)}
            var target:AccessibilityNodeInfo?=n
            while(target!=null&&!target.isClickable)target=target.parent
            check(target?.performAction(AccessibilityNodeInfo.ACTION_CLICK)==true){"Cannot click $text"};runner.waitForIdleSync()
        }
        fun screenshot(name:String) { runner.waitForIdleSync();SystemClock.sleep(150);val bitmap=runner.uiAutomation.takeScreenshot()!!;File(directory,"$name.png").outputStream().use{bitmap.compress(Bitmap.CompressFormat.PNG,100,it)};bitmap.recycle() }
        fun show(spec:DialogSpec):String {
            val id=UUID.randomUUID().toString()
            val completed=java.util.concurrent.atomic.AtomicBoolean()
            val handle=requireNotNull(bridge).show(spec.copy(style=spec.style.copy(windowType=2,capture=DialogCapture.NONE)),com.hewei.hukori.runtime.RunToken()) { outcome ->
                completed.set(true);handles.remove(id)
                results.offer(id to outcome.getOrElse { DialogReply("cancelled",error=it.message ?: it.toString()) })
            }
            handles[id]=handle
            if(completed.get())handles.remove(id)
            return id
        }
        fun result(id:String,expectError:Boolean=false):DialogReply {
            val value=results.poll(12,TimeUnit.SECONDS) ?: error("dialog result missing")
            check(value.first==id && value.second.error.isNotBlank()==expectError){value.toString()}
            return value.second
        }
        try {
            runner.uiAutomation.serviceInfo=runner.uiAutomation.serviceInfo.apply {
                flags=flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            }
            activity=runner.startActivitySync(ctx.packageManager.getLaunchIntentForPackage(ctx.packageName)!!.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as ComponentActivity
            runner.runOnMainSync { activity!!.setContent {HukoriAppTheme {Box(Modifier.fillMaxSize()){Text("独立对话框验证")}}} }
            ScreenshotBridgeChecks.run(ctx)
            report.put("screenshot_local_broker_and_thumbnail_transport",true)
            val uiType=Class.forName("com.hewei.hukori.hook.HukoriRuntimeUi")
            val ownedUi=uiType.getDeclaredConstructor().apply { isAccessible=true }.newInstance()
            uiOwner=ownedUi as AutoCloseable
            val handler=uiType.getMethod("getHandler").invoke(ownedUi) as Handler
            val surfaceIo=uiType.getMethod("getSurfaceIo").invoke(ownedUi) as Executor
            val factory=object:HukoriWindowFactory {
                override fun state(query:RuntimeWindowQuery,applicationAllowed:Boolean)=RuntimeWindowState(query=query,levels=listOf(DialogWindowLevel(2,"Owned Activity",0,true),DialogWindowLevel(2038,"Owned overlay",1,true)))
                override fun acquire(userId:Int,displayId:Int,type:Int):HukoriWindowLease {
                    check(type in setOf(2,2038) && Looper.myLooper()===handler.looper && Looper.myLooper()!==Looper.getMainLooper())
                    windowThreads.add(Thread.currentThread().name);leases.incrementAndGet()
                    return object:HukoriWindowLease {
                        private val released=java.util.concurrent.atomic.AtomicBoolean()
                        override val context:Context get()=requireNotNull(activity)
                        override val resources:Context get()=ctx
                        override fun close() { check(Looper.myLooper()===handler.looper);if(released.compareAndSet(false,true))leases.decrementAndGet() }
                    }
                }
            }
            host=SystemDialogHost(ctx,handler,factory,{-1},{uiType.getMethod("composeStarting").invoke(ownedUi)},surfaceIo)
            val bridgeType=Class.forName("com.hewei.hukori.hook.SystemDialogBridge")
            bridge=bridgeType.declaredConstructors.single { it.parameterCount==5 }.apply { isAccessible=true }
                .newInstance({-1},{AppearancePreferences()},host,factory,ownedUi) as com.hewei.hukori.runtime.DialogPort
            report.put("local_typed_requests",true).put("ownerLooper",handler.looper.thread.name)
            if(!windowsOnly) {
            val alert=show(DialogSpec(title="普通对话框",message="Miuix 独立系统窗口内容"));awaitText("普通对话框");screenshot("alert");click("确定");check(result(alert).status=="confirmed");report.put("alert",true)
            val menu=show(DialogSpec(kind=DialogKind.MENU,title="菜单对话框",items=listOf(DialogItem("android","Android",description="系统图标",value=JsonPrimitive("android"),icon="android-fill"),DialogItem("app","应弦",icon="app://${ctx.packageName}"))))
            awaitText("菜单对话框");screenshot("menu");click("Android");check(result(menu).indices==listOf(0));report.put("menu",true)
            val inputSpec=DialogSpec(kind=DialogKind.INPUT,title="混合表单",fields=listOf(DialogField("name","名称",required=true),DialogField("count","数量",kind=DialogFieldKind.INTEGER,initial=JsonPrimitive(16)),DialogField("enabled","启用",kind=DialogFieldKind.SWITCH,initial=JsonPrimitive(true))))
            val input=show(inputSpec);awaitText("混合表单");click("确定");awaitText("名称不能为空")
            val field=nodes().first{it.isVisibleToUser&&it.isEditable}
            check(field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT,Bundle().apply{putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,"Hukori")}))
            runner.waitForIdleSync();screenshot("input");click("确定")
            val form=DialogCapabilities.result(inputSpec,result(input));check(form.outputs("")["name"]=="Hukori" && form.outputs("")["count"]==16L);report.put("typed_form_and_required",true)
            val choice=show(DialogSpec(kind=DialogKind.CHOICE,title="单选对话框",confirm=false,items=listOf(DialogItem("a","选项 A",value=JsonPrimitive("a")),DialogItem("b","选项 B",value=JsonPrimitive("b"),selected=true))))
            awaitText("单选对话框");screenshot("choice");click("选项 A");check(result(choice).indices==listOf(0));report.put("single_choice",true)
            val list=show(DialogSpec(kind=DialogKind.LIST,title="多选列表",multiple=true,bottomConfirm=false,style=DialogStyle(bottom=true,theme="DARK"),items=listOf(DialogItem("a","Android",value=JsonPrimitive("android"),selected=true),DialogItem("b","Ubuntu",value=JsonPrimitive("ubuntu")),DialogItem("c","禁用项",enabled=false))))
            awaitText("多选列表");awaitText("已选 1 项 / 批量操作仅影响筛选项");click("Ubuntu");awaitText("已选 2 项 / 批量操作仅影响筛选项")
            val search=nodes().first{it.isVisibleToUser&&it.isEditable}
            check(search.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT,Bundle().apply{putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,"Ubuntu")}));runner.waitForIdleSync()
            val filteredDeadline=SystemClock.elapsedRealtime()+5000
            while(nodes().any{it.isVisibleToUser&&it.text?.toString()=="Android"}) {
                check(SystemClock.elapsedRealtime()<filteredDeadline) { "Search filter did not settle" };SystemClock.sleep(50)
            }
            click("清空");awaitText("已选 1 项 / 批量操作仅影响筛选项");click("确定")
            val selected=result(list);check(selected.indices==listOf(0)) { "Filtered selection: $selected" };report.put("multi_default_top_confirm_dark_bottom",true)
            val back=show(DialogSpec(title="返回取消",outsideDismiss=false));awaitText("返回取消");runner.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK);check(result(back).status=="back");report.put("back_when_outside_disabled",true)
            val outside=show(DialogSpec(title="空白关闭"));awaitText("空白关闭")
            val now=SystemClock.uptimeMillis()
            for(action in listOf(MotionEvent.ACTION_DOWN,MotionEvent.ACTION_UP)) {
                val event=MotionEvent.obtain(now,now+30,action,10f,300f,0).apply{source=InputDevice.SOURCE_TOUCHSCREEN}
                runner.uiAutomation.injectInputEvent(event,true);event.recycle()
            }
            check(result(outside).status=="outside");report.put("outside_dismiss",true)
            val timeout=show(DialogSpec(title="固定超时",timeoutMode=DialogTimeoutMode.FIXED,timeoutMs=400));check(result(timeout).status=="timeout");report.put("fixed_timeout",true)
            val idle=show(DialogSpec(title="无操作超时",timeoutMode=DialogTimeoutMode.IDLE,timeoutMs=400));check(result(idle).status=="timeout");report.put("idle_timeout",true)
            val longList=show(DialogSpec(kind=DialogKind.LIST,title="长列表",multiple=true,items=(1..1000).map{DialogItem("$it","项目 $it",value=JsonPrimitive(it))}))
            awaitText("长列表");click("全选");click("确定");check(result(longList).indices.size==1000);report.put("thousand_rows_batch_selection",true)
            val inputLarge=show(inputSpec.copy(title="大字多字段",style=DialogStyle(fontSizeSp=20f,fontScale=1.5f),fields=inputSpec.fields+listOf(DialogField("password","密码",kind=DialogFieldKind.PASSWORD))))
            awaitText("大字多字段");screenshot("large-input");click("取消");check(result(inputLarge).status=="cancelled");report.put("large_font",true)
            val manyButtons=show(DialogSpec(title="多个按钮",buttons=(1..6).map { DialogButton(id="b$it",label="操作 $it") }))
            awaitText("多个按钮");screenshot("many-buttons");click("操作 6");check(result(manyButtons).buttonId=="b6");report.put("multiple_button_rows",true)
            val cancelled=show(DialogSpec(title="后端取消"));awaitText("后端取消");handles.remove(cancelled)?.close()
            val afterCancel=show(DialogSpec(title="取消后继续"));awaitText("取消后继续");click("确定")
            check(result(afterCancel).status=="confirmed");report.put("local_cancel_and_next",true)
            val reset=show(DialogSpec(title="用户切换取消"));awaitText("用户切换取消")
            bridgeCall("reset");check(result(reset,true).error.contains("用户已切换"))
            val reconnected=show(DialogSpec(title="取消后新请求"));awaitText("取消后新请求");click("确定")
            check(result(reconnected).status=="confirmed");report.put("user_reset_and_next",true)
            }
            if(ctx.packageName=="com.hewei.hukori.runtimeui.editorcheck")
                RuntimeWindowDeviceChecks.run(runner,requireNotNull(host),handler,surfaceIo,factory,leases,::click,::awaitText,report,lockedFixture)
            (bridge as AutoCloseable).close()
            check(bridgeCall("awaitClosed",5000L)==true) { "Window/composition/reply workers not retired" }
            check(host!!.isIdle() && leases.get()==0 && windowThreads==setOf("hukori-runtime-ui"))
            report.put("no_window_or_bridge_leak",true).put("off_main_window_owner",true)
            uiOwner.close()
            check(uiType.getMethod("awaitClosed",Long::class.javaPrimitiveType).invoke(ownedUi,5000L)==true)
            report.put("window_and_surface_threads_terminated",true)
            val vm=HukoriViewModel(ctx.applicationContext as HukoriApplication)
            if(!windowsOnly)for(kind in DialogKind.entries) {
                runner.runOnMainSync {
                    activity!!.setContent {
                        var node by remember(kind) { mutableStateOf(ScriptNode(provider=DialogCapabilities.provider(kind))) }
                        HukoriAppTheme { top.yukonga.miuix.kmp.basic.Scaffold {padding->
                            Column(Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState())) {DialogActionFields(vm,node,change={node=it})}
                        } }
                    }
                }
                awaitText("数据来源");screenshot("editor-${kind.name.lowercase()}")
            }
            if(!windowsOnly)report.put("five_configuration_pages",true)
            report.put("passed",true)
        } catch(t:Throwable) {report.put("passed",false).put("error",t.stackTraceToString()).put("pendingReplies",results.toString());runCatching{screenshot("failure")}}
        finally {
            runCatching { (bridge as? AutoCloseable)?.close();bridgeCall("awaitClosed",5000L) }
            runCatching { host?.close();uiOwner?.close() }
            runner.runOnMainSync { activity?.finish() }
            runner.uiAutomation.serviceInfo=runner.uiAutomation.serviceInfo.apply { flags=automationFlags }
        }
        File(directory,"result.json").writeText(report.toString(2))
        runner.finish(if(report.optBoolean("passed"))Activity.RESULT_OK else Activity.RESULT_CANCELED,Bundle().apply{putString("stream","HUKORI_DIALOG_CHECK=$report\nFILES=${directory.path}")})
    }
}
