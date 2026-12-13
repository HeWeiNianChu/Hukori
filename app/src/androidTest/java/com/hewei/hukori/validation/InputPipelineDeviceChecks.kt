@file:Suppress("INVISIBLE_REFERENCE", "INVISIBLE_MEMBER")
package com.hewei.hukori.validation

import android.app.*
import android.content.*
import android.os.*
import android.view.*
import android.view.inputmethod.*
import android.widget.EditText
import com.hewei.hukori.MainActivity
import com.hewei.hukori.hook.*
import com.hewei.hukori.ipc.*
import com.hewei.hukori.model.*
import com.hewei.hukori.model.InputMethod
import com.hewei.hukori.runtime.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import java.io.File
import java.util.concurrent.*
import kotlin.math.ceil

object InputPipelineDeviceChecks {
    @Volatile private var blackhole=0.0
    @JvmStatic fun run(runner:HukoriInstrumentation,gestureTimingOnly:Boolean=false) {
        check(runner.targetContext.packageName=="com.hewei.hukori.inputpipeline.editorcheck")
        val directory=File(runner.targetContext.getExternalFilesDir(null),"input-pipeline/${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            directory.resolve("benchmark.jsonl").bufferedWriter().use { writer ->
                fun log(text:String) { writer.appendLine(text);writer.flush() }
                if(gestureTimingOnly)gestures(::log,timings=true) else {
                    motionAndPaths(::log)
                    gestures(::log)
                    binder(runner,::log)
                    editor(runner,::log)
                }
                captureLifecycle(runner,::log)
                log(buildJsonObject { put("check","owned-input-thread-exit");put("threadCount",inputThreads().size);put("passed",inputThreads().isEmpty()) }.toString())
                check(inputThreads().isEmpty()) { "Input workers did not terminate: ${inputThreads().map { it.name }}" }
            }
            directory.resolve("result.json").writeText("{\"status\":\"passed\",\"scope\":\"owned-processes-only\"}")
            runner.finish(Activity.RESULT_OK,Bundle().apply { putString("stream","HUKORI_INPUT_PIPELINE PASS ${directory.absolutePath}\n") })
        } catch(t:Throwable) {
            directory.resolve("failure.txt").writeText(android.util.Log.getStackTraceString(t))
            runner.finish(Activity.RESULT_CANCELED,Bundle().apply { putString("stream","HUKORI_INPUT_PIPELINE FAIL ${directory.absolutePath}: ${t.message}\n") })
        }
    }
    private fun inputThreads()=Thread.getAllStackTraces().keys.filter { it.isAlive && (it.name=="hukori-input" || it.name.startsWith("hukori-input-") || it.name=="hukori-app-input-deadline") }
    private fun captureLifecycle(runner:HukoriInstrumentation,log:(String)->Unit) {
        val app=runner.targetContext.applicationContext as Application
        org.lsposed.hiddenapibypass.HiddenApiBypass.addHiddenApiExemptions("Landroid/view/")
        fun capture()=ApplicationScreenCapture(app,javaClass.classLoader!!,{ _,_,_ -> error("No hook is allowed in this fixture") }) { _,_,_,_ -> }
        val method=ApplicationScreenCapture::class.java.getDeclaredMethod("inputConnection").apply { isAccessible=true }
        val closed=capture();closed.close()
        check(runCatching { method.invoke(closed) }.isFailure);check(closed.awaitInputClosed(0))
        val pending=capture();val creation=CompletableFuture<ApplicationInputConnection>()
        ApplicationScreenCapture::class.java.getDeclaredField("inputCreation").apply { isAccessible=true }.set(pending,creation)
        val drained=CompletableFuture<Unit>();pending.close();pending.whenInputDrained { drained.complete(Unit) }
        check(!pending.isInputIdle() && !pending.awaitInputClosed(1) && !drained.isDone)
        val input=ApplicationInputConnection(app) { check(Binder.getCallingUid()==Process.myUid()) }
        creation.complete(input)
        drained.get(2,TimeUnit.SECONDS);check(pending.awaitInputClosed(2000))
        val result=CompletableFuture<String>()
        input.endpoint.execute("closed-after-creation","{}",object:IHukoriInputResult.Stub() {
            override fun complete(id:String,payload:String) { result.complete(payload) }
            override fun retired(id:String) {}
            override fun finished(id:String,payload:String) { result.complete(payload) }
        })
        check(Wire.json.parseToJsonElement(result.get(2,TimeUnit.SECONDS)).jsonObject["error"]!=null)
        check(pending.awaitInputClosed(0))
        log("{\"check\":\"screen-input-close-before-and-during-initialization\",\"passed\":true}")
    }
    private fun measure(name:String,version:String,round:Int,count:Int,log:(String)->Unit,work:()->Unit) {
        val values=LongArray(count)
        val allocation=Debug.getRuntimeStat("art.gc.bytes-allocated")?.toLongOrNull() ?: 0
        val cpu=Debug.threadCpuTimeNanos()
        val processCpu=Process.getElapsedCpuTime()
        repeat(count) { val start=System.nanoTime();work();values[it]=System.nanoTime()-start }
        val spent=Debug.threadCpuTimeNanos()-cpu
        val processSpent=Process.getElapsedCpuTime()-processCpu
        val allocated=(Debug.getRuntimeStat("art.gc.bytes-allocated")?.toLongOrNull() ?: 0)-allocation
        val sorted=values.sorted()
        fun p(q:Double)=sorted[(ceil(count*q).toInt()-1).coerceIn(0,count-1)]
        log(buildJsonObject {
            put("path",name);put("version",version);put("round",round);put("n",count)
            put("p50Ns",p(.5));put("p95Ns",p(.95));put("p99Ns",p(.99));put("callerCpuNs",spent);put("processCpuMs",processSpent);put("allocatedBytes",allocated)
            put("rawNs",JsonArray(values.map(::JsonPrimitive)))
        }.toString())
    }
    private fun event(value:InputMotion,buffer:MotionScratch):MotionEvent {
        buffer.set(value,value.phase=="DOWN" || value.phase=="MOVE")
        val action=when(value.phase) { "DOWN"->MotionEvent.ACTION_DOWN;"UP"->MotionEvent.ACTION_UP;"SCROLL"->MotionEvent.ACTION_SCROLL;else->MotionEvent.ACTION_MOVE }
        return MotionEvent.obtain(1,1,action,1,buffer.properties,buffer.coordinates,0,0,1f,1f,0,0,
            if(value.mouse)InputDevice.SOURCE_MOUSE else InputDevice.SOURCE_TOUCHSCREEN,0)
    }
    // Constructor body from 837ca5d SystemInputEvents.motion, without an extra InputMotion or
    // MotionScratch wrapper in the baseline. Neither variant invokes the system input service.
    private fun oldEvent(phase:String,point:InputPoint,mouse:Boolean,horizontal:Double,vertical:Double):MotionEvent {
        val pressed=phase in setOf("DOWN","MOVE")
        val properties=MotionEvent.PointerProperties().apply { id=0;toolType=if(mouse)MotionEvent.TOOL_TYPE_MOUSE else MotionEvent.TOOL_TYPE_FINGER }
        val coordinates=MotionEvent.PointerCoords().apply {
            x=point.x.toFloat();y=point.y.toFloat();pressure=if(pressed)1f else 0f;size=1f
            setAxisValue(MotionEvent.AXIS_HSCROLL,horizontal.toFloat());setAxisValue(MotionEvent.AXIS_VSCROLL,vertical.toFloat())
        }
        val action=when(phase) { "DOWN"->MotionEvent.ACTION_DOWN;"UP"->MotionEvent.ACTION_UP;"SCROLL"->MotionEvent.ACTION_SCROLL;else->MotionEvent.ACTION_MOVE }
        return MotionEvent.obtain(1,1,action,1,arrayOf(properties),arrayOf(coordinates),0,0,1f,1f,0,0,
            if(mouse)InputDevice.SOURCE_MOUSE else InputDevice.SOURCE_TOUCHSCREEN,0)
    }
    private fun motionAndPaths(log:(String)->Unit) {
        val scratch=MotionScratch();val p=scratch.properties;val c=scratch.coordinates
        val wheel=InputMotion("SCROLL",InputPoint(30.0,50.0),true,horizontal=3.0,vertical=-2.0)
        event(wheel,scratch).recycle()
        val touch=InputMotion("DOWN",InputPoint(4.0,7.0))
        event(touch,scratch).also { e ->
            check(e.getAxisValue(MotionEvent.AXIS_HSCROLL)==0f && e.getAxisValue(MotionEvent.AXIS_VSCROLL)==0f)
            check(e.getToolType(0)==MotionEvent.TOOL_TYPE_FINGER && e.pressure==1f);e.recycle()
        }
        check(scratch.properties===p && scratch.coordinates===c)
        val old={ oldEvent(wheel.phase,wheel.point,wheel.mouse,wheel.horizontal,wheel.vertical).recycle() };val next={ event(wheel,scratch).recycle() }
        repeat(200) { old();next() }
        repeat(5) { round ->
            if(round%2==0) { measure("motion","baseline",round,1000,log,old);measure("motion","optimized",round,1000,log,next) }
            else { measure("motion","optimized",round,1000,log,next);measure("motion","baseline",round,1000,log,old) }
        }
        for(size in listOf(2,64)) {
            val points=List(size) { InputPoint(it*3.0,(it%7)*7.0) };val path=PreparedInputPath(points)
            val a={ blackhole=BaselineInputPaths.at(points,.371,InputCurve.EASE_IN_OUT).x }
            val b={ blackhole=path.at(.371,InputCurve.EASE_IN_OUT).x }
            repeat(200) { a();b() }
            repeat(5) { round ->
                val variants=if(round%2==0)listOf("baseline" to a,"optimized" to b)else listOf("optimized" to b,"baseline" to a)
                variants.forEach { (name,work) -> measure("path-$size",name,round,1000,log,work) }
            }
        }
        log("{\"check\":\"pointer-array-identity-and-axis-reset\",\"passed\":true}")
    }
    private fun gestures(log:(String)->Unit,timings:Boolean=false) {
        val scratch=MotionScratch()
        var down=0L;var up=0L
        fun stamp(phase:String) { if(timings)when(phase) { "DOWN"->down=System.nanoTime();"UP"->up=System.nanoTime() } }
        fun node()=ScreenNode("1",1,1)
        val newPort=object:InputPort {
            override fun open(spec:InputActionSpec,token:RunToken)=object:InputSession {
                override val target:InputNodeReference?=null
                override val bounds=ScreenRect(0,0,1000,2000)
                override val node:ScreenNode?=null
                override suspend fun available(method:InputMethod)=true
                override fun refresh()=node()
                override fun nodeAction(action:Int,arguments:Map<String,Any>)=true
                override suspend fun text(method:InputMethod,text:String,operation:InputTextOperation,cursor:InputCursor,editorAction:String,restoreClipboard:Boolean,selectionLength:Int)=true
                override fun canType(text:String)=true
                override fun motion(action:InputMotion):Boolean { stamp(action.phase);event(action,scratch).recycle();return true }
                override suspend fun scrollChanged(timeoutMs:Long)=true
                override fun armScroll() {}
                override fun close() {}
            }
        }
        val oldPort=object:BaselineInputPort {
            override fun open(spec:InputActionSpec,token:RunToken)=object:BaselineInputSession {
                override val target:InputNodeReference?=null
                override val bounds=ScreenRect(0,0,1000,2000)
                override val node:ScreenNode?=null
                override fun available(method:InputMethod)=true
                override fun refresh()=node()
                override fun nodeAction(action:Int,arguments:Map<String,Any>)=true
                override fun text(method:InputMethod,text:String,operation:InputTextOperation,cursor:InputCursor,editorAction:String,restoreClipboard:Boolean,selectionLength:Int)=true
                override fun canType(text:String)=true
                override fun motion(action:BaselineInputMotion):Boolean { stamp(action.phase);oldEvent(action.phase,action.point,action.mouse,action.horizontal,action.vertical).recycle();return true }
                override suspend fun scrollChanged(timeoutMs:Long)=true
                override fun armScroll() {}
                override fun close() {}
            }
        }
        BaselineInputRuntime(oldPort).use { old -> InputRuntime(newPort).use { next ->
            for(provider in if(timings)listOf(InputActions.LONG_PRESS)else listOf(InputActions.CLICK,InputActions.SWIPE,InputActions.LONG_PRESS)) {
                val spec=InputActionSpec(provider,InputMethod.TOUCH,InputTargetSpec(point=InputPoint(500.0,1000.0),space=InputCoordinateSpace.PIXEL),
                    pressMs=1,durationMs=30,intervalMinMs=0,intervalMaxMs=0,sampleHz=120,
                    points=if(provider==InputActions.SWIPE)List(64) { InputPoint(100.0+it*8,100.0+(it%7)*20) } else emptyList())
                val a={ old.execute(spec,RunToken()).future.get(3,TimeUnit.SECONDS);Unit }
                val b={ next.execute(spec,RunToken()).future.get(3,TimeUnit.SECONDS);Unit }
                repeat(5) { a();b() }
                if(timings) {
                    val phases=linkedMapOf("baseline" to ArrayList<List<Long>>(),"optimized" to ArrayList<List<Long>>())
                    repeat(500) { n ->
                        val variants=if(n%2==0)listOf("baseline" to a,"optimized" to b)else listOf("optimized" to b,"baseline" to a)
                        variants.forEach { (name,work) ->
                            val start=System.nanoTime();work();val end=System.nanoTime()
                            phases.getValue(name).add(listOf(down-start,up-down,end-up,end-start))
                        }
                    }
                    phases.forEach { (name,samples) -> log(buildJsonObject {
                        put("timingPath",provider);put("version",name);put("n",samples.size)
                        put("columns",JsonArray(listOf("beforeDownNs","holdNs","afterUpNs","totalNs").map(::JsonPrimitive)))
                        put("samples",JsonArray(samples.map { JsonArray(it.map(::JsonPrimitive)) }))
                    }.toString()) }
                    continue
                }
                repeat(5) { round ->
                    val variants=if(round%2==0)listOf("baseline" to a,"optimized" to b)else listOf("optimized" to b,"baseline" to a)
                    variants.forEach { (name,work) -> measure(provider,name,round,30,log,work) }
                }
            }
            next.close();check(next.awaitClosed(3000))
        } }
    }
    private fun binder(runner:HukoriInstrumentation,log:(String)->Unit) {
        val connections=ArrayList<ServiceConnection>()
        val responses=ConcurrentHashMap<String,CompletableFuture<String>>()
        val requestIds=InputRequestIds()
        val responseEndpoint=object:IHukoriInputResult.Stub() {
            private fun caller()=check(Binder.getCallingUid()==Process.myUid())
            override fun complete(id:String,payload:String) { caller();responses[id]?.complete(payload) }
            override fun retired(id:String) { caller() }
            override fun finished(id:String,payload:String) { caller();responses.remove(id)?.complete(payload) }
        }
        fun bind(type:String):IHukoriScreenPeer {
            val result=CompletableFuture<IBinder>()
            val connection=object:ServiceConnection {
                override fun onServiceConnected(name:ComponentName,binder:IBinder) { result.complete(binder) }
                override fun onServiceDisconnected(name:ComponentName) {}
            }
            connections+=connection
            check(runner.targetContext.bindService(Intent().setComponent(ComponentName(runner.targetContext.packageName,type)),connection,Context.BIND_AUTO_CREATE))
            return IHukoriScreenPeer.Stub.asInterface(result.get(8,TimeUnit.SECONDS))
        }
        fun submit(peer:IHukoriInputPeer,payload:String):Pair<String,CompletableFuture<String>> {
            val id=requestIds.next();val result=CompletableFuture<String>()
            responses[id]=result
            peer.execute(id,payload,responseEndpoint)
            return id to result
        }
        try {
            var negotiations=0
            val oldBinder=object:Binder() {
                override fun onTransact(code:Int,data:Parcel,reply:Parcel?,flags:Int):Boolean {
                    data.enforceInterface(IHukoriScreenPeer.DESCRIPTOR)
                    check(code==IBinder.FIRST_CALL_TRANSACTION+5 && flags==0);negotiations++;return false
                }
            }
            check(InputPeerProtocol.resolve(IHukoriScreenPeer.Stub.asInterface(oldBinder))==null && negotiations==1)
            val first=bind("com.hewei.hukori.validation.InputPeerFixtureOne");val second=bind("com.hewei.hukori.validation.InputPeerFixtureTwo")
            val firstInput=requireNotNull(InputPeerProtocol.resolve(first));val peer=requireNotNull(InputPeerProtocol.resolve(second))
            val held=submit(firstInput,"hold")
            check(submit(peer,"text").second.get(1,TimeUnit.SECONDS)=="edited")
            check(!held.second.isDone) { "Independent peer did not finish before blocked peer" }
            firstInput.cancel(held.first)
            check(held.second.get(3,TimeUnit.SECONDS).startsWith("error:"))
            log("{\"check\":\"two-owned-process-binder-isolation\",\"passed\":true}")
            val old={ check(second.input("probe")=="probe");check(second.input("text")=="edited") }
            val next={ check(submit(peer,"text").second.get(3,TimeUnit.SECONDS)=="edited") }
            repeat(200) { old();next() }
            repeat(5) { round ->
                val variants=if(round%2==0)listOf("baseline-contract" to old,"async-bound" to next)else listOf("async-bound" to next,"baseline-contract" to old)
                variants.forEach { (name,work) -> measure("owned-binder-text",name,round,1000,log,work) }
            }
            val broker=ScreenEnhancementBroker { Process.myUid()/100000 }
            val owner=InputRequestScope()
            val target=InputNodeReference(Process.myUid()/100000,0,1,1,"two",runner.targetContext.packageName)
            val request=buildJsonObject { put("command","text");put("text","应弦👩🏽‍💻") }
            try {
                val identity=HookPeerIdentity(Process.myUid(),second.capture("pid").toInt(),target.userId,"owned",setOf(target.packageName))
                broker.attach(identity,second)
                val binding=runBlocking { requireNotNull(broker.prepareInput(target,owner,RunToken())) }
                BaselineInputBroker(listOf(second)).use { baseline ->
                    val a={ check(baseline.text(target,request,RunToken())["accepted"]!!.jsonPrimitive.boolean) }
                    val b={ runBlocking { check(broker.input(binding,request,owner,RunToken())["accepted"]!!.jsonPrimitive.boolean) } }
                    repeat(200) { a();b() }
                    repeat(5) { round ->
                        val variants=if(round%2==0)listOf("baseline-broker" to a,"optimized-broker" to b)else listOf("optimized-broker" to b,"baseline-broker" to a)
                        variants.forEach { (name,work) ->
                            val before=second.capture("resources")
                            measure("owned-production-broker",name,round,1000,log,work)
                            log(buildJsonObject { put("pathResources","owned-production-broker");put("version",name);put("round",round);put("before",before);put("after",second.capture("resources")) }.toString())
                        }
                    }
                }
            } finally { owner.close();runBlocking { owner.awaitRetired() };broker.close();check(broker.awaitInputClosed(3000)) }
        } finally { connections.forEach { runCatching { runner.targetContext.unbindService(it) } } }
    }
    private fun editor(runner:HukoriInstrumentation,log:(String)->Unit) {
        var activity:MainActivity?=null;var adapter:ApplicationInputConnection?=null
        fun ui(work:()->Unit) { var error:Throwable?=null;runner.runOnMainSync { try { work() } catch(t:Throwable) { error=t } };error?.let { throw it } }
        try {
            activity=runner.startActivitySync(Intent(runner.targetContext,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            ui { activity!!.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);activity!!.setTurnScreenOn(true);activity!!.setShowWhenLocked(true) }
            val created=CountDownLatch(1);lateinit var editor:EditText
            ui {
                editor=object:EditText(activity) {
                    override fun onWindowFocusChanged(hasWindowFocus:Boolean) { super.onWindowFocusChanged(hasWindowFocus);if(hasWindowFocus) { requestFocus();context.getSystemService(InputMethodManager::class.java).showSoftInput(this,InputMethodManager.SHOW_IMPLICIT) } }
                    override fun onCreateInputConnection(info:EditorInfo):InputConnection?=super.onCreateInputConnection(info).also { post { created.countDown() } }
                }
                activity!!.setContentView(editor);editor.setText("甲乙");editor.setSelection(1);editor.requestFocus()
                activity!!.getSystemService(InputMethodManager::class.java).showSoftInput(editor,InputMethodManager.SHOW_IMPLICIT)
            }
            check(created.await(10,TimeUnit.SECONDS));runner.waitForIdleSync()
            org.lsposed.hiddenapibypass.HiddenApiBypass.addHiddenApiExemptions("Landroid/view/","Lcom/android/internal/inputmethod/","Lcom/android/internal/view/")
            lateinit var target:InputNodeReference
            ui {
                val info=editor.createAccessibilityNodeInfo()
                try { val id=info.javaClass.getDeclaredMethod("getSourceNodeId").apply { isAccessible=true }.invoke(info) as Long
                    target=InputNodeReference(Process.myUid()/100000,editor.display.displayId,info.windowId,1,id.toString(),runner.targetContext.packageName)
                } finally { @Suppress("DEPRECATION") info.recycle() }
            }
            adapter=ApplicationInputConnection(runner.targetContext.applicationContext as Application) { check(Binder.getCallingUid()==Process.myUid()) }
            fun edit(text:String,operation:String="INSERT",cursor:String="AFTER") {
                val result=CompletableFuture<String>();val id=java.util.UUID.randomUUID().toString();var output=""
                val request=buildJsonObject { put("command","text");put("target",Wire.json.encodeToJsonElement(target));put("text",text);put("operation",operation);put("cursor",cursor) }
                adapter!!.endpoint.execute(id,request.toString(),object:IHukoriInputResult.Stub() {
                    override fun complete(requestId:String,payload:String) { check(requestId==id);output=payload }
                    override fun retired(requestId:String) { check(requestId==id);result.complete(output) }
                    override fun finished(requestId:String,payload:String) { check(requestId==id);result.complete(payload) }
                })
                check(Wire.json.parseToJsonElement(result.get(3,TimeUnit.SECONDS)).jsonObject["accepted"]!!.jsonPrimitive.boolean) { output }
            }
            edit("a👩🏽‍💻");ui { check(editor.text.toString()=="甲a👩🏽‍💻乙") }
            edit("末","APPEND","SELECT");ui { check(editor.selectionEnd-editor.selectionStart==1) }
            edit("完整","REPLACE");ui { check(editor.text.toString()=="完整") }
            InputTextSegments.split("á👩🏽‍💻🇨🇳",InputTextChunks.GRAPHEME,1).forEach { edit(it) }
            ui { check(editor.text.toString()=="完整á👩🏽‍💻🇨🇳") }
            log("{\"check\":\"real-served-connection-async-unicode-selection\",\"passed\":true}")
        } finally { adapter?.let { it.close();check(it.awaitClosed(3000)) };ui { activity?.finish() } }
    }
}
