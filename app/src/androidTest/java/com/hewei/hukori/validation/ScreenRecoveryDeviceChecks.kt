package com.hewei.hukori.validation

import android.content.Context
import android.graphics.Rect
import android.graphics.Region
import android.os.Binder
import android.util.Pair as AndroidPair
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*
import kotlinx.serialization.json.*
import java.io.File
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.concurrent.CancellationException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** Runs the production traversal against owned objects only. No Activity, service injection or Hook. */
object ScreenRecoveryDeviceChecks {
    private const val hook = "com.hewei.hukori.hook."
    private fun field(target: Any, name: String) = target.javaClass.getDeclaredField(name).apply { isAccessible=true }
    private fun set(target: Any, name: String, value: Any?) { field(target,name).set(target,value) }
    private fun get(target: Any, name: String): Any? = field(target,name).get(target)
    private fun invoke(method: Method, target: Any?, vararg args: Any?): Any? = try { method.invoke(target,*args) }
        catch(error:java.lang.reflect.InvocationTargetException) { throw error.targetException }

    @JvmStatic fun run(context: Context, directory: File) {
        check(context.packageName=="com.hewei.hukori.screenrecovery.editorcheck")
        org.lsposed.hiddenapibypass.HiddenApiBypass.addHiddenApiExemptions(
            "Landroid/view/accessibility/", "Landroid/view/MagnificationSpec;", "Landroid/util/LongArray;", "Lsun/misc/Unsafe;")
        val passed=ArrayList<String>()
        fun scenario(name:String, block:(Fixture)->Unit) {
            Fixture(context).use(block)
            passed+=name
            File(directory,"recovery-passed.txt").writeText(passed.joinToString("\n"))
        }
        scenario("four successive invalidations reuse the stable window and return fresh text") { f ->
            val a=f.window(1);val b=f.window(2)
            var changes=0
            f.beforeReply={w,id->if(w===a && id==f.root && changes<4) {
                changes++;a.nodes[f.root]=Node("latest-$changes");f.change(a)
            }}
            val result=f.capture()
            check(result.complete && result.nodes.first().text=="latest-4") {result.issues.toString()}
            check(f.requests.count{it.first==a.id}==5 && f.requests.count{it.first==b.id}==1)
            check(f.counters().getValue("screenRecoveryPasses")==4L)
            check(f.counters().getValue("screenRecoveryReusedNodes")==4L)
            val before=f.requests.size
            check(f.capture().complete && f.requests.size==before+2) {"Request cache escaped into the next read"}
        }
        scenario("final checkpoint catches an early window changed by a later window read") { f ->
            val a=f.window(1);val b=f.window(2);var changed=false
            f.beforeReply={w,_->if(w===b && !changed) {changed=true;a.nodes[f.root]=Node("fresh");f.change(a)}}
            val result=f.capture()
            check(result.complete && result.nodes.first().text=="fresh")
            check(f.requests.count{it.first==a.id}==2 && f.requests.count{it.first==b.id}==1)
        }
        scenario("replacement fits exactly beside later cached nodes") { f ->
            val a=f.window(1,2);val b=f.window(2,2);var changed=false
            f.beforeReply={w,_->if(w===b && !changed) {changed=true;a.nodes[f.root]=a.nodes.getValue(f.root).copy(text="fresh");f.change(a)}}
            val result=f.capture(ScreenQuery(maxNodes=4))
            check(result.complete && result.nodes.size==4 && result.nodes.first().text=="fresh") {result.issues.toString()}
            check(f.requests.count{it.first==b.id}==2)
        }
        scenario("replacement reserves later cached nodes and reports overflow without another pass") { f ->
            val a=f.window(1);val b=f.window(2,2);var changed=false
            f.beforeReply={w,_->if(w===b && !changed) {changed=true;f.tree(a,3);f.change(a)}}
            val result=f.capture(ScreenQuery(maxNodes=4))
            check(!result.complete && result.issues.any{it.code=="NODE_BUDGET"})
            check(result.nodes.size<=4 && result.nodes.count{it.windowId==b.id}==2)
            check(f.requests.count{it.first==b.id}==2 && f.counters().getValue("screenRecoveryPasses")==1L)
        }
        scenario("replacement reserves later cached bytes within the original 16 MiB budget") { f ->
            val a=f.window(1);val b=f.window(2);var changed=false
            val large="x".repeat(4*1024*1024)
            b.nodes[f.root]=Node(large)
            f.beforeReply={w,_->if(w===b && !changed) {changed=true;a.nodes[f.root]=Node(large);f.change(a)}}
            val result=f.capture()
            check(!result.complete && result.issues.any{it.code=="MEMORY_BUDGET"}) {result.issues.toString()}
            check(result.nodes.sumOf(ScreenContentBudget::estimate)<=ScreenContentBudget.MAX_RETAINED_BYTES)
            check(result.nodes.any{it.windowId==b.id} && f.requests.count{it.first==b.id}==1)
            check(f.counters().getValue("screenRecoveryPasses")==1L)
        }
        for(kind in listOf("user","source","manager","closed","token")) {
            scenario("$kind change during a reply cancels the actual traversal") { f ->
                f.window(1);val token=RunToken()
                f.beforeReply={_,_->when(kind) {
                    "user"->f.owner=10
                    "source"->(get(f.source,"captureEpoch") as AtomicLong).incrementAndGet()
                    "manager"->set(f.source,"manager",Manager())
                    "closed"->set(f.source,"closed",true)
                    else->token.cancelled=true
                }}
                var cancelled=false
                try {f.capture(token=token)} catch(_:CancellationException) {cancelled=true}
                check(cancelled && f.requests.size==1)
            }
        }
        scenario("source change during final window validation cannot publish a complete result") { f ->
            f.window(1)
            f.manager.windows.onList={if(f.manager.windows.lists==2)f.owner=10}
            var cancelled=false
            try {f.capture()} catch(_:CancellationException) {cancelled=true}
            check(cancelled && f.requests.size==1)
        }
        scenario("action recovery preserves subscription dirtiness and display invalidation forces full read") { f ->
            val a=f.window(1,2)
            check(f.captureChanged().complete)
            a.nodes[100L]=Node("child-new");f.change(a,100L)
            check(f.capture().complete && f.dirtyCount()==1)
            val before=f.requests.size
            check(f.captureChanged(ScreenChange(0,a.id,sourceId="100",eventType=2048)).complete)
            check(f.requests.drop(before)==listOf(a.id to 100L)) {"Action cleared subscription dirtiness"}
            a.nodes[f.root]=a.nodes.getValue(f.root).copy(text="new-root")
            f.event(ScreenChange(0,-1));f.change(a,100L)
            val fullStart=f.requests.size
            val result=f.captureChanged(ScreenChange(0,a.id,sourceId="100",eventType=2048))
            check(result.complete && result.nodes.first().text=="new-root")
            check(f.requests.drop(fullStart).first()==(a.id to f.root))
        }
        scenario("event sampling does not enter action recovery on an invalidation") { f ->
            val a=f.window(1)
            f.beforeReply={_,_->f.change(a)}
            val result=f.captureChanged()
            check(!result.complete && result.issues.any{it.code=="WINDOW_CHANGED"})
            check(f.requests.size==1 && f.counters().getValue("screenRecoveryPasses")==0L)
        }
        scenario("bounded reading stops the actual node requests at the selected endpoint") { f ->
            f.window(1,600)
            val query=ScreenQuery(readScope=ScreenReadScope(ScreenReadMode.RANGE,end=200))
            val result=f.capture(query)
            check(result.completeFor(query) && !result.complete && result.nodes.size==200) {result.issues.toString()}
            check(f.requests.size==200 && f.counters().getValue("screenCopiedNodes")==200L)
            check(result.coverage!!.visitedNodes==200 && result.coverage!!.end==ScreenReadEnd.RANGE_END)
        }
        scenario("first matching node and target output avoid the unneeded tail") { f ->
            f.window(1,600)
            val exists=ScreenQuery(text=TextMatchSpec(listOf("window-1")),decisionOnly=true,projection=ScreenProjection.MATCH)
            val first=f.capture(exists)
            check(ScreenSelector(exists).match(first).matched && f.requests.size==1)
            val target=ScreenQuery(readScope=ScreenReadScope(mode=ScreenReadMode.UNTIL_TARGET,target="node-101"))
            val result=f.capture(target)
            check(result.completeFor(target) && result.nodes.single().text=="node-101")
            check(f.requests.size==4) {"Target traversal did not stop at node 3"}
        }
        scenario("range completion recovers a changed window under the original deadline") { f ->
            val a=f.window(1,2);val b=f.window(2,600);var changed=false
            f.beforeReply={w,_->if(w===b && !changed){changed=true;f.change(b)}}
            val query=ScreenQuery(readScope=ScreenReadScope(ScreenReadMode.RANGE,end=5))
            val result=f.capture(query)
            check(result.completeFor(query) && result.nodes.size==5) {result.issues.toString()}
            check(f.requests.count {it.first==a.id}==2 && f.requests.count {it.first==b.id}==6)
            check(f.counters().getValue("screenRecoveryPasses")==1L)
        }
        scenario("a partial or projected event cache cannot replace a full input snapshot") { f ->
            f.window(1,8)
            val query=ScreenQuery(readScope=ScreenReadScope(ScreenReadMode.RANGE,end=2))
            check(f.captureChanged(query=query).completeFor(query))
            val before=f.requests.size
            check(f.captureChanged().nodes.size==8 && f.requests.size==before+8)
            val projected=ScreenQuery(projection=ScreenProjection.TEXT)
            f.event(ScreenChange(0,-1))
            check(f.captureChanged(query=projected).completeFor(projected))
            val fullStart=f.requests.size
            check(f.captureChanged().nodes.size==8 && f.requests.size==fullStart+8)
        }
        scenario("a known window list with no matching package returns an empty complete query") { f ->
            f.window(1)
            val result=f.capture(ScreenQuery(packages=setOf("absent")))
            check(result.complete && result.nodes.isEmpty() && f.requests.isEmpty())
        }
        scenario("a text event refreshes a cached prefix leaf without rereading its siblings") { f ->
            val window=f.window(1,600)
            val query=ScreenQuery(readScope=ScreenReadScope(ScreenReadMode.RANGE,end=200))
            check(f.captureChanged(query=query).completeFor(query))
            val before=f.requests.size
            window.nodes[100L]=Node("updated");f.change(window,100L)
            val result=f.captureChanged(ScreenChange(0,1,"100",eventType=2048),query)
            check(result.completeFor(query) && result.nodes[1].text=="updated") {result.issues.toString()}
            check(f.requests.drop(before)==listOf(1 to 100L)) {"Scoped event discarded reusable nodes"}
            check(f.captureChanged(query=query).completeFor(query) && f.requests.size==before+1)
        }
        benchmark(context,directory)
    }

    /** Equal output on an owned 600-node tree; this does not measure real app/Hook latency. */
    private fun benchmark(context:Context,directory:File) {
        val range=ScreenQuery(readScope=ScreenReadScope(ScreenReadMode.RANGE,end=200))
        val rows=ArrayList<JsonElement>()
        fun summary(values:List<Long>)=buildJsonObject {
            val sorted=values.sorted()
            fun p(fraction:Double)=sorted[(kotlin.math.ceil(sorted.size*fraction).toInt()-1).coerceAtLeast(0)]
            put("p50Nanos",p(.5));put("p95Nanos",p(.95));put("p99Nanos",p(.99))
            put("samplesNanos",JsonArray(values.map(::JsonPrimitive)))
        }
        Fixture(context).use { f ->
            f.window(1,600)
            repeat(3) { round ->
                val baseline=ArrayList<Long>();val bounded=ArrayList<Long>()
                repeat(100) { trial ->
                    fun measure(early:Boolean):ScreenSnapshot {
                        f.requests.clear();val start=System.nanoTime()
                        val result=if(early)f.capture(range) else f.capture().withReadScope(range)
                        (if(early)bounded else baseline)+=System.nanoTime()-start
                        check(result.completeFor(range) && result.nodes.size==200)
                        check(f.requests.size==if(early)200 else 600)
                        return result
                    }
                    val a=measure(trial%2==0);val b=measure(trial%2!=0)
                    check(a.nodes==b.nodes) {"Scoped output differs from full traversal + selection"}
                }
                rows+=buildJsonObject {put("round",round+1);put("samplesPerPath",100);put("fullThenRange",summary(baseline));put("streamedRange",summary(bounded))}
            }
        }
        File(directory,"scoped-benchmark.json").writeText(buildJsonObject {
            put("scope","owned production traversal; synthetic nodes and local Binder callbacks; no source preparation, target app or system hooks")
            put("nodes",600);put("selected",200);put("baselineRequests",600);put("boundedRequests",200);put("rounds",JsonArray(rows))
        }.toString())
    }

    private data class Node(val text:String,val children:List<Long> = emptyList())
    private class Window(val id:Int,val info:AccessibilityWindowInfo) {
        val token=Binder()
        val nodes=LinkedHashMap<Long,Node>()
        lateinit var remote:Remote
    }
    class Remote(@JvmField val mConnection:Any,@JvmField val mPackageName:String="owned")
    class Windows {
        private val rows=LinkedHashMap<Int,Window>()
        var lists=0
        var onList:()->Unit={}
        fun getWindowListLocked(display:Int):List<AccessibilityWindowInfo> {
            check(display==0);lists++;onList();return rows.values.map{it.info}
        }
        fun getConnectionLocked(user:Int,id:Int):Remote? {check(user>=0);return rows[id]?.remote}
        fun getWindowTokenForUserAndWindowIdLocked(user:Int,id:Int):Binder? {check(user>=0);return rows[id]?.token}
        fun computePartialInteractiveRegionForWindowLocked(id:Int,region:Region):Boolean {check(id in rows && !region.isEmpty);return true}
        internal fun addOwned(row:Any) {val value=row as Window;check(rows.put(value.id,value)==null)}
        internal fun releaseOwned() {rows.values.forEach{@Suppress("DEPRECATION")it.info.recycle()};rows.clear()}
    }
    class Manager {
        @JvmField val mLock=Any()
        @JvmField val mA11yWindowManager=Windows()
        val windows get()=mA11yWindowManager
        fun getWindowTransformationMatrixAndMagnificationSpec(id:Int):AndroidPair<FloatArray,Any?> {
            check(id>=0);return AndroidPair(floatArrayOf(1f,0f,0f,0f,1f,0f,0f,0f,1f),null)
        }
    }
    private class Fixture(context:Context):AutoCloseable {
        var owner=0
        val manager=Manager()
        val requests=ArrayList<Pair<Int,Long>>()
        var beforeReply:(Window,Long)->Unit={_,_->}
        private val loader=ScreenRecoveryDeviceChecks::class.java.classLoader!!
        private val sourceType=Class.forName(hook+"SystemScreenContent",true,loader)
        private val enhancementsType=Class.forName(hook+"ScreenEnhancementBroker",true,loader)
        private val ownerFunction:()->Int={owner}
        private val enhancements=enhancementsType.getDeclaredConstructor(kotlin.jvm.functions.Function0::class.java)
            .apply{isAccessible=true}.newInstance(ownerFunction)
        val source:Any
        private val port:ScreenContentPort
        private val eventMethod=sourceType.getDeclaredMethod("recordChange",ScreenChange::class.java,java.lang.Long.TYPE).apply{isAccessible=true}
        private val callbackType=Class.forName("android.view.accessibility.IAccessibilityInteractionConnectionCallback")
        private val connectionType=Class.forName("android.view.accessibility.IAccessibilityInteractionConnection")
        private val reply=callbackType.getMethod("setFindAccessibilityNodeInfoResult",AccessibilityNodeInfo::class.java,Integer.TYPE)
        private val sourceId=AccessibilityNodeInfo::class.java.getDeclaredField("mSourceNodeId").apply{isAccessible=true}
        private val parentId=AccessibilityNodeInfo::class.java.getDeclaredField("mParentNodeId").apply{isAccessible=true}
        private val children=AccessibilityNodeInfo::class.java.getDeclaredField("mChildNodeIds").apply{isAccessible=true}
        private val longArray=Class.forName("android.util.LongArray")
        private val addChild=longArray.getMethod("add",java.lang.Long.TYPE)
        val root=AccessibilityNodeInfo::class.java.getDeclaredField("ROOT_NODE_ID").apply{isAccessible=true}.getLong(null)
        init {
            // Only this test bypasses preparation, installing a bounded fixture table. Production
            // continues to validate real declarations/DEX before installing its existing hooks.
            val bindingsType=Class.forName(hook+"SystemScreenBindings",true,loader)
            val unsafeType=Class.forName("sun.misc.Unsafe")
            val unsafe=unsafeType.getDeclaredMethod("getUnsafe").invoke(null)
            val bindings=unsafeType.getMethod("allocateInstance",Class::class.java).invoke(unsafe,bindingsType)
            val fields=HashMap<String,java.lang.reflect.Field>()
            listOf(Manager::class.java to listOf("mLock","mA11yWindowManager"),Remote::class.java to listOf("mConnection","mPackageName"))
                .forEach{(type,names)->names.forEach{name->fields[name]=type.getDeclaredField(name).apply{isAccessible=true}}}
            val calls=HashMap<String,Method>()
            listOf(Manager::class.java to listOf("getWindowTransformationMatrixAndMagnificationSpec"),
                Windows::class.java to listOf("getWindowListLocked","getConnectionLocked","getWindowTokenForUserAndWindowIdLocked","computePartialInteractiveRegionForWindowLocked"))
                .forEach{(type,names)->names.forEach{name->calls[name]=type.declaredMethods.single{it.name==name}.apply{isAccessible=true}}}
            val magnificationType=Class.forName(hook+"ScreenMagnificationFields",true,loader)
            val magnification=magnificationType.getDeclaredConstructor(Class::class.java).apply{isAccessible=true}
                .newInstance(Class.forName("android.view.MagnificationSpec"))
            set(bindings,"fields",fields);set(bindings,"calls",calls);set(bindings,"magnification",magnification)
            val forbidden:(Any,String,Any)->AutoCloseable={_,_,_->error("Owned fixture must never install a Hook")}
            source=sourceType.getDeclaredConstructor(Context::class.java,ClassLoader::class.java,kotlin.jvm.functions.Function0::class.java,
                enhancementsType,kotlin.jvm.functions.Function3::class.java).apply{isAccessible=true}.newInstance(context,loader,ownerFunction,enhancements,forbidden)
            set(source,"bindings\$delegate",lazyOf(bindings));set(source,"manager",manager)
            set(source,"queries",listOf(ScreenQuery()));set(source,"sourceReady",true);set(source,"interactive",true)
            port=source as ScreenContentPort
        }
        fun tree(window:Window,count:Int) {
            window.nodes.clear()
            val ids=(0 until count-1).map{100L+it}
            window.nodes[root]=Node("window-${window.id}",ids)
            ids.forEach{window.nodes[it]=Node("node-$it")}
        }
        fun window(id:Int,count:Int=1):Window {
            @Suppress("DEPRECATION") val info=AccessibilityWindowInfo.obtain()
            AccessibilityWindowInfo::class.java.getDeclaredMethod("setId",Integer.TYPE).invoke(info,id)
            AccessibilityWindowInfo::class.java.getDeclaredMethod("setRegionInScreen",Region::class.java).invoke(info,Region(0,0,100,100))
            val window=Window(id,info);tree(window,count)
            val connection=Proxy.newProxyInstance(connectionType.classLoader,arrayOf(connectionType)) { self,method,args ->
                when(method.name) {
                    "findAccessibilityNodeInfoByAccessibilityId"->{
                        val requested=args!![0] as Long;requests+=id to requested
                        val value=window.nodes[requested]
                        val node=value?.let {data->
                            @Suppress("DEPRECATION") val copy=AccessibilityNodeInfo.obtain()
                            copy.text=data.text;copy.setBoundsInScreen(Rect(0,0,100,100));copy.isVisibleToUser=true
                            sourceId.setLong(copy,requested)
                            window.nodes.entries.firstOrNull {requested in it.value.children}?.key?.let {parentId.setLong(copy,it)}
                            val childIds=longArray.getDeclaredConstructor().newInstance()
                            data.children.forEach{addChild.invoke(childIds,it)};children.set(copy,childIds)
                            copy
                        }
                        try {beforeReply(window,requested);invoke(reply,args[3],node,args[2])}
                        finally {node?.let{@Suppress("DEPRECATION")it.recycle()}}
                        null
                    }
                    "hashCode"->System.identityHashCode(self)
                    "equals"->args?.get(0)===self
                    "toString"->"HukoriOwnedWindowConnection"
                    else->error("Unexpected owned connection call: ${method.name}")
                }
            }
            window.remote=Remote(connection);manager.windows.addOwned(window);return window
        }
        fun event(change:ScreenChange) {
            val epoch=requireNotNull(get(source,"sourceEpoch"))
            val current=epoch.javaClass.getDeclaredMethod("get").apply{isAccessible=true}.invoke(epoch)
            invoke(eventMethod,source,change,current)
        }
        fun change(window:Window,root:Long?=null)=event(ScreenChange(0,window.id,sourceId=root?.toString(),eventType=2048))
        fun capture(query:ScreenQuery=ScreenQuery(),token:RunToken=RunToken())=port.capture(query,token)
        fun captureChanged(change:ScreenChange=ScreenChange(0,1),query:ScreenQuery=ScreenQuery())=port.captureChanged(query,RunToken(),change)
        fun counters()=port.diagnostics()
        fun dirtyCount()=(get(source,"dirtyWindows") as Map<*,*>).size
        override fun close() {
            // setInterests would touch real client state; this fixture owns no installed source.
            set(source,"closed",true);set(source,"sourceReady",false);set(source,"queries",emptyList<ScreenQuery>())
            (get(source,"cache") as MutableMap<*,*>).clear()
            listOf("windowChanges","displayChanges","dirtyWindows").forEach{(get(source,it) as MutableMap<*,*>).clear()}
            val delivery=get(source,"delivery") as ThreadPoolExecutor
            delivery.shutdown();check(delivery.awaitTermination(2,TimeUnit.SECONDS))
            (enhancements as AutoCloseable).close()
            listOf("commands").forEach {name->
                check((get(enhancements,name) as ThreadPoolExecutor).awaitTermination(2,TimeUnit.SECONDS))
            }
            listOf("reads").forEach{name->
                val reads=requireNotNull(get(enhancements,name))
                check((get(reads,"executor") as ThreadPoolExecutor).awaitTermination(2,TimeUnit.SECONDS))
            }
            check(enhancementsType.getDeclaredMethod("awaitInputClosed",java.lang.Long.TYPE).apply{isAccessible=true}.invoke(enhancements,2000L)==true)
            set(source,"manager",null);manager.windows.releaseOwned()
        }
    }
}
