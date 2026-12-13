package com.hewei.hukori.validation

import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.compose.setContent
import androidx.compose.runtime.*
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.draw.drawWithContent
import android.view.Choreographer
import com.hewei.hukori.HukoriApplication
import com.hewei.hukori.data.*
import com.hewei.hukori.runtime.RunToken
import kotlinx.coroutines.runBlocking
import com.hewei.hukori.MainActivity
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.AndroidScreenNodes
import com.hewei.hukori.ui.*
import com.hewei.hukori.ui.design.HukoriAppTheme
import com.hewei.hukori.ui.design.HukoriThemeMode
import kotlinx.serialization.json.*
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Own app views only: no automation connection, target-app hooks, account data, or system-private calls. */
object ScreenContentDeviceChecks {
    // A test assertion/ABI error must return to the owned runner, not crash the app main thread.
    private fun HukoriInstrumentation.onMainChecked(block: () -> Unit) {
        val failure = java.util.concurrent.atomic.AtomicReference<Throwable?>()
        runOnMainSync { try { block() } catch(error: Throwable) { failure.set(error) } }
        failure.get()?.let { throw it }
    }
    @JvmStatic fun run(runner: HukoriInstrumentation) {
        check(runner.targetContext.packageName=="com.hewei.hukori.screencontent.editorcheck")
        val dir=File(runner.targetContext.getExternalFilesDir(null),"screen-content/run-${System.currentTimeMillis()}").apply{mkdirs()}
        Thread.setDefaultUncaughtExceptionHandler {_,e->File(dir,"uncaught.txt").writeText(e.stackTraceToString());kotlin.system.exitProcess(2)}
        var activity:MainActivity?=null
        try {
            activity=runner.startActivitySync(Intent(runner.targetContext,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            runner.waitForIdleSync()
            lateinit var text:TextView
            val laidOut=CountDownLatch(1)
            runner.onMainChecked {
                activity!!.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                if(android.os.Build.VERSION.SDK_INT>=27) {activity!!.setTurnScreenOn(true);activity!!.setShowWhenLocked(true)}
                val layout=LinearLayout(activity).apply{orientation=LinearLayout.VERTICAL;setPadding(20,40,20,20)}
                text=TextView(activity).apply{this.text="应弦屏幕测试：你好 world";contentDescription="节点描述";isClickable=true;textSize=22f}
                layout.addView(text);layout.addView(TextView(activity).apply{this.text="第二个文本"})
                layout.viewTreeObserver.addOnGlobalLayoutListener{if(text.width>0)laidOut.countDown()}
                activity!!.setContentView(layout)
                if(text.width>0)laidOut.countDown()
            }
            check(laidOut.await(10,TimeUnit.SECONDS))
            runner.onMainChecked {
                val info=text.createAccessibilityNodeInfo()
                try {
                    val location=IntArray(2);text.getLocationOnScreen(location)
                    val width=activity!!.window.decorView.width;val height=activity!!.window.decorView.height
                    val window=ScreenWindow(1,0,1,runner.targetContext.packageName,bounds=ScreenRect(0,0,width,height))
                    val node=AndroidScreenNodes.copy(info,window,Long.MAX_VALUE,null,emptyList(),0,0)
                    check(node.text=="应弦屏幕测试：你好 world" && node.contentDescription=="节点描述")
                    check(node.clickable && node.boundsInScreen!!.left==location[0] && node.boundsInScreen!!.top==location[1])
                    check(node.boundsInScreen!!.width==text.width && node.boundsInScreen!!.height==text.height)
                    val snapshot=ScreenSnapshot(capturedAt=1,capturedNanos=1,durationNanos=1,userId=0,displayId=0,generation=1,windows=listOf(window),nodes=listOf(node))
                    val json=snapshot.json();check(json["nodes"]!!.jsonArray.single().jsonObject["id"]!!.jsonPrimitive.content==Long.MAX_VALUE.toString())
                    File(dir,"native-node.json").writeText(json.toString())
                } finally {@Suppress("DEPRECATION") info.recycle()}
            }
            checkOwnedConnection()
            ScreenContent.definitions.forEach {definition->
                val drawn=CountDownLatch(1)
                runner.onMainChecked {
                    activity!!.setContent { HukoriAppTheme { PageList(definition.name,{}) {
                        item { ScreenContentFields(definition.trigger?.provider ?: definition.script!!.provider,emptyMap()){} }
                    } } }
                    activity!!.window.decorView.viewTreeObserver.addOnDrawListener{drawn.countDown()}
                }
                check(drawn.await(10,TimeUnit.SECONDS))
                val copied=CountDownLatch(1);var status=-1
                lateinit var bitmap:Bitmap
                runner.onMainChecked {
                    bitmap=Bitmap.createBitmap(activity!!.window.decorView.width,activity!!.window.decorView.height,Bitmap.Config.ARGB_8888)
                    PixelCopy.request(activity!!.window,bitmap,{result->status=result;copied.countDown()},Handler(Looper.getMainLooper()))
                }
                check(copied.await(10,TimeUnit.SECONDS)&&status==PixelCopy.SUCCESS)
                File(dir,"${definition.kind}.png").outputStream().use{bitmap.compress(Bitmap.CompressFormat.PNG,100,it)};bitmap.recycle()
            }
            checkEditors(runner,requireNotNull(activity),dir)
            File(dir,"result.json").writeText("{\"nativeNodeGeometry\":true,\"jsonLongId\":true,\"renderedComponents\":3,\"editorOptionsAndDrafts\":true,\"ownedBinderCallback\":true,\"systemHooksTested\":false}")
            runner.finish(0,Bundle().apply{putString("stream","screen-content owned-view checks PASS: ${dir.absolutePath}\n")})
        } catch(e:Throwable) {
            File(dir,"failure.txt").writeText(e.stackTraceToString())
            runner.finish(1,Bundle().apply{putString("stream",e.stackTraceToString())})
        } finally {activity?.let{runner.onMainChecked{it.finish()}}}
    }
    @JvmStatic fun connectionOnly(runner:HukoriInstrumentation) {
        check(runner.targetContext.packageName in setOf("com.hewei.hukori.screencontent.editorcheck","com.hewei.hukori.screenrecovery.editorcheck"))
        val dir=File(runner.targetContext.getExternalFilesDir(null),"screen-connection/run-${System.currentTimeMillis()}").apply{mkdirs()}
        Thread.setDefaultUncaughtExceptionHandler {_,e->File(dir,"uncaught.txt").writeText(e.stackTraceToString());kotlin.system.exitProcess(2)}
        try { checkOwnedConnection()
            if(runner.targetContext.packageName=="com.hewei.hukori.screenrecovery.editorcheck")
                ScreenRecoveryDeviceChecks.run(runner.targetContext,dir)
            File(dir,"passed.txt").writeText("production Binder/local callbacks, timeout, late callback, cancellation and owned window recovery passed; no system Hooks")
            runner.finish(0,Bundle().apply{putString("stream","screen-connection PASS: ${dir.absolutePath}\n")})
        } catch(t:Throwable) {File(dir,"failure.txt").writeText(t.stackTraceToString());runner.finish(1,Bundle().apply{putString("stream",t.stackTraceToString())})}
    }
    private fun checkOwnedConnection() {
        // These hidden declarations are used only with an in-process fake connection and our nodes.
        org.lsposed.hiddenapibypass.HiddenApiBypass.addHiddenApiExemptions("Landroid/view/accessibility/")
        val loader=ScreenContentDeviceChecks::class.java.classLoader!!
        val type=Class.forName("com.hewei.hukori.hook.SystemScreenConnection",true,loader)
        val adapter=type.getDeclaredConstructor(ClassLoader::class.java).apply {isAccessible=true}.newInstance(loader)
        val read=type.declaredMethods.single {it.name=="read"}.apply {isAccessible=true}
        val root=type.getDeclaredMethod("getRootId").apply {isAccessible=true}.invoke(adapter) as Long
        val iface=Class.forName("android.view.accessibility.IAccessibilityInteractionConnection")
        val callbackType=Class.forName("android.view.accessibility.IAccessibilityInteractionConnectionCallback")
        val callbackStub=Class.forName("android.view.accessibility.IAccessibilityInteractionConnectionCallback\$Stub")
        val code=callbackStub.getDeclaredField("TRANSACTION_setFindAccessibilityNodeInfosResult").apply {isAccessible=true}.getInt(null)
        var respond=true
        var calls=0
        var late:(()->Unit)?=null
        val fake=java.lang.reflect.Proxy.newProxyInstance(iface.classLoader,arrayOf(iface)) { _,method,args ->
            if(method.name=="findAccessibilityNodeInfoByAccessibilityId") {
                calls++
                check(args!!.size==iface.getMethod(method.name,*method.parameterTypes).parameterCount && args.size in 9..10 && args[0]==root)
                val callback=args[3]!!;val id=args[2] as Int
                val send={
                    @Suppress("DEPRECATION") val node=android.view.accessibility.AccessibilityNodeInfo.obtain().apply {text="owned Binder result"}
                    val binder=callbackType.getMethod("asBinder").invoke(callback) as android.os.IBinder
                    val parcel=android.os.Parcel.obtain()
                    try {
                        parcel.writeInterfaceToken("android.view.accessibility.IAccessibilityInteractionConnectionCallback")
                        parcel.writeTypedList(listOf(node));parcel.writeInt(id)
                        check(binder.transact(code,parcel,null,android.os.IBinder.FLAG_ONEWAY))
                    } finally {parcel.recycle();@Suppress("DEPRECATION") node.recycle()}
                }
                if(respond)send()else late=send
            }
            null
        }
        @Suppress("UNCHECKED_CAST") val received=read.invoke(adapter,fake,root,null,null,null,System.nanoTime()+TimeUnit.SECONDS.toNanos(1),RunToken(),null) as List<android.view.accessibility.AccessibilityNodeInfo>
        check(received.single().text.toString()=="owned Binder result")
        received.forEach {@Suppress("DEPRECATION")it.recycle()}
        val beforeExpired=calls
        repeat(25) {
            for(extra in listOf<Bundle?>(null,Bundle().apply {putString("android.view.accessibility.AccessibilityNodeInfo.extra_data_requested","character locations")})) {
                try {
                    read.invoke(adapter,fake,root,null,null,null,System.nanoTime()-1,RunToken(),extra)
                    error("Expired read issued a connection request")
                } catch(e:java.lang.reflect.InvocationTargetException) {check(e.cause is java.util.concurrent.TimeoutException)}
            }
        }
        check(calls==beforeExpired) {"Expired primary/character reads reached the connection"}
        repeat(100) {
            @Suppress("UNCHECKED_CAST") val values=read.invoke(adapter,fake,root,null,null,null,System.nanoTime()+TimeUnit.SECONDS.toNanos(1),RunToken(),null) as List<android.view.accessibility.AccessibilityNodeInfo>
            check(values.single().text.toString()=="owned Binder result")
            values.forEach {@Suppress("DEPRECATION")it.recycle()}
        }
        respond=false
        try {
            read.invoke(adapter,fake,root,null,null,null,System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(30),RunToken(),null)
            error("Missing owned Binder timeout")
        } catch(e:java.lang.reflect.InvocationTargetException) {check(e.cause is java.util.concurrent.TimeoutException)}
        requireNotNull(late).invoke()
        // A borrowed local node remains valid after the adapter returns its independent copy.
        @Suppress("DEPRECATION") val borrowed=android.view.accessibility.AccessibilityNodeInfo.obtain().apply{text="borrowed local result"}
        val local=java.lang.reflect.Proxy.newProxyInstance(iface.classLoader,arrayOf(iface)) { _,method,args ->
            if(method.name=="findAccessibilityNodeInfoByAccessibilityId") {
                callbackType.getMethod("setFindAccessibilityNodeInfoResult",android.view.accessibility.AccessibilityNodeInfo::class.java,Integer.TYPE)
                    .invoke(args!![3],borrowed,args[2])
            };null
        }
        try {
            @Suppress("UNCHECKED_CAST") val copy=read.invoke(adapter,local,root,null,null,null,System.nanoTime()+TimeUnit.SECONDS.toNanos(1),RunToken(),null) as List<android.view.accessibility.AccessibilityNodeInfo>
            check(copy.single()!==borrowed && copy.single().text.toString()=="borrowed local result")
            copy.forEach{@Suppress("DEPRECATION") it.recycle()};check(borrowed.text.toString()=="borrowed local result")
        }finally{@Suppress("DEPRECATION")borrowed.recycle()}
        val token=RunToken();val pending=CountDownLatch(1);val worker=java.util.concurrent.Executors.newSingleThreadExecutor()
        val held=java.lang.reflect.Proxy.newProxyInstance(iface.classLoader,arrayOf(iface)){_,method,_->
            if(method.name=="findAccessibilityNodeInfoByAccessibilityId")pending.countDown();null
        }
        try {
            val cancelled=worker.submit<Boolean>{
                try {read.invoke(adapter,held,root,null,null,null,System.nanoTime()+TimeUnit.SECONDS.toNanos(5),token,null);false}
                catch(e:java.lang.reflect.InvocationTargetException){e.cause is java.util.concurrent.CancellationException}
            }
            check(pending.await(1,TimeUnit.SECONDS));token.cancelled=true;check(cancelled.get(1,TimeUnit.SECONDS))
        }finally{token.cancelled=true;worker.shutdownNow();check(worker.awaitTermination(2,TimeUnit.SECONDS))}
    }

    private fun checkEditors(runner:HukoriInstrumentation,activity:MainActivity,dir:File) {
        val repo=(runner.targetContext.applicationContext as HukoriApplication).repository
        val evidence=ArrayList<JsonElement>()
        val geometry=ArrayList<JsonElement>()
        var drawTick by mutableIntStateOf(0)
        var afterDraw:(()->Unit)?=null
        fun settle() {
            val done=CountDownLatch(1)
            Handler(Looper.getMainLooper()).postDelayed({done.countDown()},450)
            check(done.await(3,TimeUnit.SECONDS));runner.waitForIdleSync()
        }
        fun capture(name:String) {
            lateinit var bitmap:Bitmap;val ready=CountDownLatch(1);var status=-1
            runner.onMainChecked {
                bitmap=Bitmap.createBitmap(activity.window.decorView.width,activity.window.decorView.height,Bitmap.Config.ARGB_8888)
                PixelCopy.request(activity.window,bitmap,{status=it;ready.countDown()},Handler(Looper.getMainLooper()))
            }
            check(ready.await(5,TimeUnit.SECONDS) && status==PixelCopy.SUCCESS)
            File(dir,"$name.png").outputStream().use {bitmap.compress(Bitmap.CompressFormat.PNG,100,it)};bitmap.recycle()
        }
        fun nodes():List<SemanticsNode> {
            fun owner(view:View):SemanticsOwner? {
                if(view.javaClass.name=="androidx.compose.ui.platform.AndroidComposeView")return view.javaClass.getMethod("getSemanticsOwner").invoke(view) as SemanticsOwner
                if(view is android.view.ViewGroup)repeat(view.childCount){owner(view.getChildAt(it))?.let{return it}}
                return null
            }
            val roots=if(android.os.Build.VERSION.SDK_INT>=29)android.view.inspector.WindowInspector.getGlobalWindowViews()else listOf(activity.window.decorView)
            return roots.filter {it.isShown}.flatMap {owner(it)?.getAllSemanticsNodes(mergingEnabled=false).orEmpty()}.filter {node->
                generateSequence(node.parent){it.parent}.none {it.config.isClearingSemantics}
            }
        }
        fun clickable(text:String):SemanticsNode? {
            val label=nodes().lastOrNull {it.config.getOrElse(SemanticsProperties.Text){emptyList()}.any {value->value.text==text}} ?: return null
            return generateSequence(label){it.parent}.firstOrNull {it.config.contains(SemanticsActions.OnClick)}
        }
        fun tagged(tag:String)=nodes().lastOrNull {it.config.getOrElse(SemanticsProperties.TestTag){""}==tag}
        fun editable(label:String):SemanticsNode? {
            val text=nodes().lastOrNull {it.config.getOrElse(SemanticsProperties.Text){emptyList()}.any {it.text==label}} ?: return null
            fun descendant(node:SemanticsNode):SemanticsNode? = if(node.config.contains(SemanticsActions.SetText)) node
                else node.children.firstNotNullOfOrNull(::descendant)
            return generateSequence(text){it.parent}.firstNotNullOfOrNull(::descendant)
        }
        fun fieldBox(label:String):SemanticsNode {
            val text=nodes().last {it.config.getOrElse(SemanticsProperties.Text){emptyList()}.any {it.text==label}}
            return generateSequence(text){it.parent}.first {it.config.getOrElse(FormGeometryKey){""}=="field"}
        }
        // layoutInfo.coordinates belongs to the inner Row, inside Miuix's padding.
        // The semantics coordinator spans the actual control, including its click area.
        // positionInWindow + size also stays meaningful outside the scroll viewport.
        fun controlBounds(node:SemanticsNode):androidx.compose.ui.geometry.Rect {
            val position=node.positionInWindow
            return androidx.compose.ui.geometry.Rect(position.x,position.y,
                position.x+node.size.width,position.y+node.size.height)
        }
        fun gap(case:String,first:()->SemanticsNode,last:()->SemanticsNode,expected:Float) {
            runner.onMainChecked {
                val a=controlBounds(first())
                val b=controlBounds(last())
                val density=activity.resources.displayMetrics.density
                val actual=(b.top-a.bottom)/density
                check(kotlin.math.abs(actual-expected)<.6f) {"$case: expected $expected dp, actual $actual dp ($a -> $b)"}
                geometry+=buildJsonObject {
                    put("case",case);put("expectedGapDp",expected);put("gapDp",actual)
                    put("firstBounds",a.toString());put("lastBounds",b.toString())
                }
            }
            File(dir,"editor-geometry.json").writeText(JsonArray(geometry).toString())
        }
        fun frames(name:String,mutate:()->Unit) {
            val values=ArrayList<Pair<Long,Int>>();val finished=CountDownLatch(1)
            val failure=java.util.concurrent.atomic.AtomicReference<Throwable?>()
            var frameTime=0L;var began=0L
            lateinit var clock:Choreographer
            lateinit var callback:Choreographer.FrameCallback
            fun height()=tagged("screen_content_read_scope")?.layoutInfo?.coordinates?.size?.height ?: 0
            runner.onMainChecked {
                values+=0L to height()
                clock=Choreographer.getInstance()
                callback=object:Choreographer.FrameCallback {
                    override fun doFrame(time:Long) {
                        if(began==0L)began=time
                        frameTime=time;drawTick++
                        if(finished.count>0)clock.postFrameCallback(this)
                    }
                }
                afterDraw={
                    try {
                        if(frameTime!=0L) {
                            val elapsed=frameTime-began
                            values+=elapsed to height()
                            if(elapsed>=900_000_000L) {
                                afterDraw=null;clock.removeFrameCallback(callback);finished.countDown()
                            }
                        }
                    } catch(t:Throwable) {failure.set(t);afterDraw=null;clock.removeFrameCallback(callback);finished.countDown()}
                }
                clock.postFrameCallback(callback);mutate()
            }
            try {check(finished.await(4,TimeUnit.SECONDS)) {"Missing drawn frames: $name"}}
            finally {runner.onMainChecked {afterDraw=null;clock.removeFrameCallback(callback)}}
            failure.get()?.let {throw it}
            File(dir,"$name-frames.json").writeText(JsonArray(values.map {(time,height)->buildJsonObject {
                put("elapsedNanos",time);put("heightPx",height)
            }}).toString())
            val first=values.first().second;val last=values.last().second
            check(kotlin.math.abs(last-first)>1) {"No size change: $name"}
            check(values.any {it.second in (minOf(first,last)+1) until maxOf(first,last)}) {"Abrupt size change: $name"}
            check(values.takeLast(5).all {kotlin.math.abs(it.second-last)<=1}) {"Size did not settle: $name"}
        }
        fun show(description:String,find:()->SemanticsNode?):SemanticsNode {
            repeat(20) {
                var result:SemanticsNode?=null
                runner.onMainChecked {
                    val node=find() ?: error("Missing $description")
                    val rect=controlBounds(node)
                    val scroll=generateSequence(node.parent){it.parent}.firstOrNull {it.config.contains(SemanticsActions.ScrollBy)}
                    val viewport=scroll?.boundsInWindow
                    val top=viewport?.top ?: 0f
                    val bottom=viewport?.bottom ?: activity.window.decorView.height.toFloat()
                    if(rect.height>0 && rect.top>=top && rect.bottom<=bottom) result=node
                    else {
                        val distance=if(rect.top<top) rect.top-top-8f else rect.bottom-bottom+8f
                        check(scroll?.config?.getOrNull(SemanticsActions.ScrollBy)?.action?.invoke(0f,distance)==true) {"Offscreen $description: $rect / $viewport"}
                    }
                }
                result?.let {return it};settle()
            }
            error("Could not bring $description into view")
        }
        fun await(description:String,condition:()->Boolean) {
            val until=android.os.SystemClock.uptimeMillis()+8000
            while(true) {
                var ready=false;runner.onMainChecked {ready=condition()}
                if(ready)return
                check(android.os.SystemClock.uptimeMillis()<until){description}
                android.os.SystemClock.sleep(50)
            }
        }
        fun click(text:String) {
            await("Missing option: $text"){clickable(text)!=null}
            val target=show(text){clickable(text)}
            runner.onMainChecked {check(target.config[SemanticsActions.OnClick].action?.invoke()==true)};settle()
        }
        fun input(label:String,value:String) {
            await("Missing input: $label"){editable(label)!=null}
            val target=show(label){editable(label)}
            runner.onMainChecked {check(target.config[SemanticsActions.SetText].action?.invoke(AnnotatedString(value))==true)}
            settle()
        }
        ScreenContent.definitions.forEach {definition->
            val rule=RuleDefinition(id="screen-owned-${java.util.UUID.randomUUID()}",name="屏幕配置自有测试",enabled=false,automatic=true,hook=null,actions=emptyList())
            repo.save(rule)
            val parent=repo.edits.open(rule.id,repo.getRule(rule.id),true)
            val original=if(definition.kind==CapabilityKind.TRIGGER)NodeFragment(definition.kind,trigger=TriggerInstance(spec=definition.trigger!!)) else NodeFragment(definition.kind,node=definition.script!!.copy(id=java.util.UUID.randomUUID().toString()))
            var draft:NodeEditSession?=null
            try {
                draft=repo.edits.beginNode(rule.id,original,InsertionTarget(original.kind))
                var values by mutableStateOf(original.trigger?.spec?.configuration ?: original.node!!.configuration)
                var theme by mutableStateOf(HukoriThemeMode.LIGHT)
                var fontScale by mutableStateOf(1f)
                fun changed(next:Map<String,JsonElement>) {
                    values=next
                    val edited=if(original.trigger!=null)original.copy(trigger=original.trigger!!.copy(spec=original.trigger!!.spec.copy(configuration=next))) else original.copy(node=original.node!!.copy(configuration=next))
                    draft!!.update(edited)
                }
                runner.onMainChecked {activity.setContent {
                    val density=LocalDensity.current
                    CompositionLocalProvider(LocalDensity provides Density(density.density,fontScale)) {
                        HukoriAppTheme(themeMode=theme) {Box(Modifier.testTag(definition.id).drawWithContent {drawTick;drawContent();afterDraw?.invoke()}) {PageList(definition.name,{}) {
                            item {key(definition.id) {FormBlocks {ScreenContentFields(definition.trigger?.provider ?: definition.script!!.provider,values,change=::changed)}}}
                        }}}
                    }
                }}
                await("Missing editor composition"){nodes().any {it.config.getOrElse(SemanticsProperties.TestTag){""}==definition.id}}
                await("Missing text editor"){nodes().any {it.config.contains(SemanticsActions.SetText)}}
                runner.waitForIdleSync()
                runner.onMainChecked {check(nodes().first {node->node.config.contains(SemanticsActions.SetText) && generateSequence(node){it.parent}.any {it.config.getOrElse(SemanticsProperties.TestTag){""}=="screen_content_patterns"}}.config[SemanticsActions.SetText].action?.invoke(AnnotatedString("你好\nworld"))==true)}
                await("${definition.kind} text draft was not updated"){ScreenContent.text(values,"patterns")=="你好\nworld"}
                click("同时匹配内容描述")
                await("Description switch did not update"){ScreenContent.text(values,"includeDescriptions")=="false"}
                if(definition.kind==CapabilityKind.TRIGGER) {
                    check(ScreenContent.text(values,"mode")=="EVERY_CHANGE" && ScreenContent.text(values,"occurrence")=="APPEARED_OR_CHANGED")
                    click("捕获模式");click("及时捕获")
                    await("Capture mode did not update"){ScreenContent.text(values,"mode")=="EVERY_CHANGE"}
                    click("触发时机");click("消失时")
                    await("Occurrence did not update"){ScreenContent.text(values,"occurrence")=="DISAPPEARED"}
                    click("触发时机");click("出现或命中内容变化时")
                    await("Combined occurrence did not update"){ScreenContent.text(values,"occurrence")=="APPEARED_OR_CHANGED"}
                }
                for(mode in listOf(HukoriThemeMode.LIGHT,HukoriThemeMode.DARK,HukoriThemeMode.MONET_LIGHT,HukoriThemeMode.MONET_DARK)) {
                    runner.onMainChecked {theme=mode;fontScale=if(mode==HukoriThemeMode.MONET_DARK)1.4f else 1f};settle()
                    click("读取方式");click("指定节点范围")
                    input("起始节点（从 1 开始）","10");input("结束节点（含此节点）","200")
                    click("节点计数");click("通过筛选的节点")
                    check(ScreenContent.query(values).readScope==ScreenReadScope(ScreenReadMode.RANGE,10,200,ScreenNodeCountMode.FILTERED))
                    gap("${definition.kind}-$mode-range-fields",{fieldBox("起始节点（从 1 开始）")},{fieldBox("结束节点（含此节点）")},6f)
                    gap("${definition.kind}-$mode-range-start",{requireNotNull(clickable("读取方式"))},{fieldBox("起始节点（从 1 开始）")},6f)
                    gap("${definition.kind}-$mode-range-count",{fieldBox("结束节点（含此节点）")},{requireNotNull(clickable("节点计数"))},6f)
                    show("读取方式"){clickable("读取方式")};capture("${definition.kind}-$mode-range")
                    click("读取方式");click("读到目标节点")
                    click("停止目标");click("文本")
                    input("目标内容","你好")
                    click("目标文本匹配");click("正则包含")
                    click("读取内容");click("截至目标的节点（含目标）")
                    check(ScreenContent.query(values).readScope.targetOutput==ScreenTargetOutput.PREFIX)
                    gap("${definition.kind}-$mode-target-options",{requireNotNull(clickable("停止目标"))},{requireNotNull(clickable("目标文本匹配"))},0f)
                    gap("${definition.kind}-$mode-target-groups",{requireNotNull(clickable("读取方式"))},{requireNotNull(clickable("停止目标"))},12f)
                    show("读取方式"){clickable("读取方式")};capture("${definition.kind}-$mode-target-text")
                    click("停止目标");click("控件 ID")
                    await("Hidden text matcher remained interactive"){clickable("目标文本匹配")==null}
                    input("目标内容","owned:id/content")
                    check(ScreenContent.query(values).readScope.targetField==ScreenTargetField.VIEW_ID)
                    click("停止目标");click("控件类名")
                    input("目标内容","android.widget.TextView")
                    click("读取内容");click("仅目标节点")
                    gap("${definition.kind}-$mode-hidden-text-matcher",{requireNotNull(clickable("停止目标"))},{fieldBox("目标内容")},6f)
                    show("读取方式"){clickable("读取方式")};capture("${definition.kind}-$mode-target-class")
                    click("读取方式");click("全部节点")
                    check(ScreenContent.query(values).readScope.mode==ScreenReadMode.ALL)
                    click("读取方式");click("指定节点范围")
                    check(ScreenContent.query(values).readScope.start==10 && ScreenContent.query(values).readScope.end==200)
                    show("读取方式"){clickable("读取方式")}
                    frames("${definition.kind}-$mode-collapse") {changed(values+("readMode" to JsonPrimitive("ALL")))}
                    frames("${definition.kind}-$mode-expand") {changed(values+("readMode" to JsonPrimitive("RANGE")))}
                    settle()
                    evidence+=buildJsonObject {put("kind",definition.kind.name);put("theme",mode.name);put("fontScale",fontScale);put("rangeAndTargetBranches",true)}
                    File(dir,"editor-scenarios.json").writeText(JsonArray(evidence).toString())
                }
                input("起始节点（从 1 开始）","201")
                check(runCatching {draft!!.validate()}.isFailure)
                input("起始节点（从 1 开始）","10")
                val selected=show("range input"){editable("结束节点（含此节点）")}
                runner.onMainChecked {check(selected.config[SemanticsActions.SetSelection].action?.invoke(0,3,false)==true)}
                val edited=draft!!.value
                draft!!.validate()
                check(parent.working.value.fragment(original.kind,original.instanceId)==null)
                runBlocking {draft!!.discard()}
                runner.onMainChecked {activity.setContent {HukoriAppTheme {Box {}}}};settle()
                check(draft!!.value==edited) {"Selection cleanup wrote to a discarded draft"}
                check(parent.working.value.fragment(original.kind,original.instanceId)==null)
                draft=repo.edits.beginNode(rule.id,original,InsertionTarget(original.kind))
                draft!!.update(edited)
                runBlocking {draft!!.confirm()}
                val inserted=when(original.kind) {
                    CapabilityKind.TRIGGER->NodeFragment(original.kind,trigger=parent.working.value.triggerInstances().single())
                    CapabilityKind.CONDITION->NodeFragment(original.kind,node=parent.working.value.conditions.single())
                    CapabilityKind.ACTION->NodeFragment(original.kind,node=parent.working.value.actions.single())
                }
                val expected=if(edited.trigger!=null)edited.copy(trigger=edited.trigger!!.copy(id=inserted.instanceId))else edited.copy(node=edited.node!!.copy(id=inserted.instanceId))
                check(inserted==expected)
                check(repo.getRule(rule.id).fragment(original.kind,inserted.instanceId)==null)
                runBlocking {parent.commit()}
                check(repo.getRule(rule.id).fragment(original.kind,inserted.instanceId)==expected)
            } finally {
                runBlocking {draft?.takeUnless {it.closed}?.discard();if(!parent.closed)parent.discard()}
                repo.deleteRules(setOf(rule.id))
            }
        }
    }

}
