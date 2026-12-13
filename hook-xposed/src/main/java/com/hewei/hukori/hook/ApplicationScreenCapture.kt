package com.hewei.hukori.hook

import android.app.Application
import android.graphics.Rect
import android.os.*
import android.view.*
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView
import com.hewei.hukori.ipc.IHukoriScreenPeer
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.AndroidScreenNodes
import com.hewei.hukori.runtime.ScreenContentBudget
import io.github.libxposed.api.XposedInterface
import kotlinx.serialization.json.*
import java.lang.reflect.Method
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicLong

/** Runs only in a specifically scoped application. UI work yields between bounded batches. */
internal class ApplicationScreenCapture(private val app: Application, private val loader:ClassLoader,
    private val install:(Method,String,XposedInterface.Hooker)->AutoCloseable,
    private val changed:(Int,Int,String?,String?)->Unit) : IHukoriScreenPeer.Stub(),AutoCloseable {
    private val inputLock=Any()
    private var inputCreation:CompletableFuture<ApplicationInputConnection>?=null
    fun isInputIdle():Boolean {
        val created=synchronized(inputLock) { inputCreation } ?: return true
        val input=try { created.getNow(null) } catch(_:CompletionException) { return true }
        return input?.isIdle()==true
    }
    fun awaitInputClosed(timeoutMs:Long):Boolean {
        val created=synchronized(inputLock) { inputCreation } ?: return true
        val until=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceAtLeast(0))
        val input=try { created.get(timeoutMs.coerceAtLeast(0),TimeUnit.MILLISECONDS) }
        catch(_:TimeoutException) { return false }
        catch(_:ExecutionException) { return true } // construction failed before any request ran
        return input.awaitClosed(TimeUnit.NANOSECONDS.toMillis((until-System.nanoTime()).coerceAtLeast(0)))
    }
    fun whenInputDrained(callback:()->Unit) {
        val created=synchronized(inputLock) { inputCreation }
        if(created==null)callback() else created.whenComplete { input,error -> if(error==null)input.whenDrained(callback) else callback() }
    }
    // Publish initialization before leaving the lock. Closing then waits for that same creation,
    // and a stale Binder can never start a new generation after closure.
    private fun inputConnection():ApplicationInputConnection {
        var create=false
        val future=synchronized(inputLock) {
            check(!closed)
            inputCreation ?: CompletableFuture<ApplicationInputConnection>().also { inputCreation=it;create=true }
        }
        if(create)try {
            val input=ApplicationInputConnection(app)
            if(closed)input.close()
            future.complete(input)
        } catch(t:Throwable) {
            future.completeExceptionally(t)
            synchronized(inputLock) { if(!closed && inputCreation===future)inputCreation=null }
        }
        return future.get().also { if(closed)it.close() }
    }
    override fun input(request:String):String { caller();return inputConnection().execute(request) }
    override fun getInputPeer():com.hewei.hukori.ipc.IHukoriInputPeer { caller();return inputConnection().endpoint }
    private val main=Handler(Looper.getMainLooper())
    private val hooks=ArrayList<AutoCloseable>()
    private val listeners=HashMap<View,ViewTreeObserver.OnGlobalLayoutListener>()
    private class Capture(val result:CompletableFuture<ScreenSnapshot>,val deadline:Long,val cancel:()->Unit) { @Volatile var bytes:ByteArray?=null }
    private val snapshots=ConcurrentHashMap<String,Capture>()
    private val sequence=AtomicLong()
    private val collecting=ThreadLocal.withInitial {false}
    private val wechatVerified by lazy {
        if(app.packageName!="com.tencent.mm") true else {
            val hash=java.io.File(app.applicationInfo.sourceDir).inputStream().use {input->
                val digest=java.security.MessageDigest.getInstance("SHA-256");val buffer=ByteArray(65536)
                while(true){val count=input.read(buffer);if(count<0)break;digest.update(buffer,0,count)}
                digest.digest().joinToString(""){"%02x".format(it)}
            };hash=="c31b03836a14f2a676fdf16447fc220d67ae2dd77f04a8e3d024e5220d979ddc"
        }
    }
    @Volatile private var enabled=false
    @Volatile private var everyChange=false
    private val configurationRevision=AtomicLong()
    private val pendingChanges=HashSet<Pair<Int,Int>>()
    @Volatile private var closed=false
    private val nodeId by lazy { AccessibilityNodeInfo::class.java.getDeclaredMethod("getSourceNodeId").apply{isAccessible=true} }
    // Intentional Hook/framework contract lookup; existing preparation failure/optional handling stays active.
    private val childId by lazy {
        @android.annotation.SuppressLint("SoonBlockedPrivateApi")
        val resolved = AccessibilityNodeInfo::class.java.getDeclaredMethod("getChildId",Int::class.javaPrimitiveType).apply{isAccessible=true}
        resolved
    }
    private val viewId by lazy { View::class.java.getDeclaredMethod("getAccessibilityViewId").apply{isAccessible=true} }
    // Intentional Hook/framework contract lookup; existing preparation failure/optional handling stays active.
    private val windowId by lazy {
        @android.annotation.SuppressLint("SoonBlockedPrivateApi")
        val resolved = View::class.java.getDeclaredMethod("getAccessibilityWindowId").apply{isAccessible=true}
        resolved
    }
    private fun caller() {check(Binder.getCallingUid()==1000){"system_uid_required"};check(!closed)}
    private fun roots(): List<View> {
        val type=Class.forName("android.view.WindowManagerGlobal")
        val global=type.getMethod("getInstance").invoke(null)
        val lock=type.getDeclaredField("mLock").apply{isAccessible=true}.get(global)
        return synchronized(requireNotNull(lock)) { @Suppress("UNCHECKED_CAST") (type.getDeclaredField("mViews").apply{isAccessible=true}.get(global) as List<View>).toList() }
    }
    private fun nativeId(view:View) = (-1L shl 32) or ((viewId.invoke(view) as Int).toLong() and 0xffffffffL)
    private fun displayedText(view:TextView,text:CharSequence=view.text) = view.transformationMethod?.getTransformation(text,view)?.toString() ?: text.toString()
    private fun notify(view:View?=null,text:String?=null) {
        if(!enabled || closed || collecting.get()==true)return
        sequence.incrementAndGet()
        val display=view?.display?.displayId ?: 0
        val window=view?.let {runCatching{windowId.invoke(it) as Int}.getOrDefault(-1)} ?: -1
        if(everyChange && text != null && text.length<=8192) {
            runCatching { changed(display,window,view?.let(::nativeId)?.toString(),text) }
        } else {
            val key=display to window
            if(pendingChanges.add(key)) main.post {
                pendingChanges.remove(key)
                if(enabled && !closed) runCatching { changed(display,window,null,null) }
            }
        }
    }
    private fun syncRoots() {
        if(!enabled || closed)return
        val next=roots().toSet()
        (listeners.keys-next).forEach {root->listeners.remove(root)?.let {root.viewTreeObserver.takeIf{v->v.isAlive}?.removeOnGlobalLayoutListener(it)}}
        (next-listeners.keys).forEach {root->
            val listener=ViewTreeObserver.OnGlobalLayoutListener{runCatching { notify(root) }}
            root.viewTreeObserver.addOnGlobalLayoutListener(listener);listeners[root]=listener
        }
    }
    private fun start() {
        if(hooks.isNotEmpty())return
        fun hook(method:Method,id:String,after:(XposedInterface.Chain)->Unit) {
            hooks+=install(method.apply{isAccessible=true},id,XposedInterface.Hooker {chain->val result=chain.proceed();runCatching{after(chain)};result})
        }
        // Intentional Hook/framework contract lookup; existing preparation failure/optional handling stays active.
        @android.annotation.SuppressLint("SoonBlockedPrivateApi")
        val textChanged=TextView::class.java.getDeclaredMethod("sendOnTextChanged",CharSequence::class.java,Int::class.javaPrimitiveType,Int::class.javaPrimitiveType,Int::class.javaPrimitiveType)
        hooks+=install(textChanged.apply {isAccessible=true},"hukori.screen.text",XposedInterface.Hooker {chain->
            val view=chain.thisObject as? TextView
            val text=if(everyChange && view!=null)runCatching {
                (chain.args[0] as? CharSequence)?.takeIf {it.length<=8192}?.let {displayedText(view,it)}
            }.getOrNull()else null
            val result=chain.proceed()
            runCatching {if(view?.isShown==true)notify(view,text)}
            result
        })
        val global=Class.forName("android.view.WindowManagerGlobal")
        global.declaredMethods.filter {it.name=="addView" || it.name=="removeView"}.forEach {m->hook(m,"hukori.screen.root.${m.name}") {main.post{runCatching { syncRoots();notify() }}}}
        if(app.packageName=="com.tencent.mm") {
            @Suppress("DEPRECATION") val version=app.packageManager.getPackageInfo(app.packageName,0).versionCode
            check(version==3003){"微信应用增强尚未核对当前版本"}
            val clazz=Class.forName("com.tencent.mm.accessibility.uitl.AccUtil",false,loader)
            val method=clazz.getDeclaredMethod("isAccessibilityEnabled").apply{isAccessible=true}
            check(method.returnType==Boolean::class.javaPrimitiveType)
            hooks+=install(method,"hukori.screen.wechat",XposedInterface.Hooker {chain->if(collecting.get()==true)true else chain.proceed()})
        }
        syncRoots()
    }
    private fun stop() {
        enabled=false
        var failure:Throwable?=null
        hooks.toList().asReversed().forEach { hook -> try {hook.close();hooks.remove(hook)} catch(t:Throwable) {if(failure==null)failure=t else failure!!.addSuppressed(t)} }
        listeners.forEach{(root,listener)->if(root.viewTreeObserver.isAlive)root.viewTreeObserver.removeOnGlobalLayoutListener(listener)};listeners.clear()
        snapshots.values.forEach{it.result.cancel(false);it.cancel()};snapshots.clear();pendingChanges.clear()
        failure?.let { throw it }
    }
    override fun configure(configuration:String) {
        caller();require(configuration.length<8192)
        val config=Wire.json.parseToJsonElement(configuration).jsonObject
        val enable=config["enabled"]?.jsonPrimitive?.boolean==true
        val timely=config["everyChange"]?.jsonPrimitive?.boolean==true
        val revision=configurationRevision.incrementAndGet()
        if(enable && app.packageName=="com.tencent.mm")check(wechatVerified){"微信安装包与已验证样本不一致"}
        val completion=CompletableFuture<Unit>()
        main.post {
            if(completion.isDone || revision!=configurationRevision.get()) return@post
            try {if(enable){enabled=true;everyChange=timely;start()}else stop();completion.complete(Unit)}
            catch(e:Exception){runCatching{stop()};completion.completeExceptionally(e)}
        }
        try { completion.get(3000,TimeUnit.MILLISECONDS) } catch(t:Exception) { completion.cancel(false); throw t }
    }
    @Synchronized override fun capture(query:String):String {
        caller();require(query.length<=32768);check(enabled){"应用增强尚未启动"};check(snapshots.size<4){"应用采集结果尚未释放"}
        val options=Wire.json.decodeFromString<ScreenQuery>(query)
        require(app.packageName in options.enhancedPackages && options.maxNodes in 1..50000 && options.timeoutMs in 1..30000)
        val start=System.nanoTime();val epoch=sequence.get();val until=start+TimeUnit.MILLISECONDS.toNanos(options.timeoutMs)
        val result=CompletableFuture<ScreenSnapshot>()
        var retainedBytes=0L
        val nodes=ArrayList<ScreenNode>();val windows=ArrayList<ScreenWindow>();val issues=ArrayList<ScreenIssue>()
        data class Work(val view:View,val window:ScreenWindow,val parent:Long?,val depth:Int,val virtual:Int?=null)
        val queue=java.util.ArrayDeque<Work>();val seen=HashSet<String>();val scheduled=HashSet<String>()
        fun enqueue(work:Work) {
            val key="${work.window.id}:${System.identityHashCode(work.view)}:${work.virtual}"
            if(key in scheduled) return
            if(scheduled.size>=options.maxNodes) {
                if(issues.none { it.code=="APP_NODE_BUDGET" }) issues+=ScreenIssue("APP_NODE_BUDGET","达到应用节点预算")
                return
            }
            scheduled+=key;queue.add(work)
        }
        val pump=object:Runnable {
            private var initialized=false
            override fun run() {
                if(result.isDone)return
                try {
                    if(!enabled||closed)throw CancellationException("应用采集已结束")
                    if(!initialized) {
                        roots().filter {it.isShown && it.display?.displayId==options.displayId}.forEach {root->
                            val xy=IntArray(2);root.getLocationOnScreen(xy)
                            val id=(windowId.invoke(root) as Int).let {if(it<0)-System.identityHashCode(root) else it}
                            val bounds=ScreenRect(xy[0],xy[1],xy[0]+root.width,xy[1]+root.height)
                            val w=ScreenWindow(id,options.displayId,System.identityHashCode(root.windowToken).toLong(),app.packageName,
                                type=1,focused=root.hasWindowFocus(),bounds=bounds,rotation=root.display?.rotation ?: 0)
                            windows+=w;enqueue(Work(root,w,null,0))
                        };initialized=true
                    }
                    val slice=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(4)
                    collecting.set(true)
                    try { while(queue.isNotEmpty() && System.nanoTime()<slice && System.nanoTime()<until && nodes.size<options.maxNodes) {
                        val work=queue.removeFirst();val view=work.view
                        if(!view.isShown) continue
                        val provider=view.accessibilityNodeProvider
                        val info=try { if(work.virtual!=null)provider?.createAccessibilityNodeInfo(work.virtual) else view.createAccessibilityNodeInfo() }
                            catch(e:Exception) {issues+=ScreenIssue("APP_NODE_FAILED",e.message ?: "应用节点不可用",work.window.id);null}
                        val accessibilityView=viewId.invoke(view) as Int
                        val id=if(work.virtual==null)nativeId(view)else info?.let {nodeId.invoke(it) as Long} ?: nativeId(view)
                        try {
                            // Native children remain traversable even if a delegate refuses node metadata.
                            if(work.virtual==null && view is ViewGroup)for(i in 0 until view.childCount)enqueue(Work(view.getChildAt(i),work.window,id,work.depth+1))
                            val key="${work.window.id}:$id";if(!seen.add(key))continue
                            if(info==null && work.virtual!=null) {issues+=ScreenIssue("MISSING_VIRTUAL_NODE","虚拟节点不可用",work.window.id);continue}
                            val children=if(info==null)emptyList() else {
                                require(info.childCount<=50000){"节点子项超过预算"}
                                (0 until info.childCount).map {childId.invoke(info,it) as Long}
                            }
                            if(info!=null && options.projection==ScreenProjection.FULL && options.characterBounds && !info.text.isNullOrEmpty() && AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_KEY in info.availableExtraData) {
                                val extras=Bundle().apply {
                                    putInt(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_ARG_START_INDEX,0)
                                    putInt(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_ARG_LENGTH,minOf(info.text.length,20000))
                                }
                                if(provider!=null)provider.addExtraDataToAccessibilityNodeInfo(work.virtual ?: -1,info,AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_KEY,extras)
                                else view.addExtraDataToAccessibilityNodeInfo(info,AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_KEY,extras)
                            }
                            var record=if(info!=null)AndroidScreenNodes.copy(info,work.window,id,work.parent,children,work.depth,nodes.size,options.projection) else {
                                issues+=ScreenIssue("NODE_METADATA_UNAVAILABLE","已读取原生 View，辅助节点元数据不可用",work.window.id)
                                ScreenNode(id.toString(),work.window.id,work.window.generation,work.parent?.toString(),depth=work.depth,order=nodes.size,
                                    packageName=app.packageName,className=view.javaClass.name)
                            }
                            if(work.virtual==null) {
                                val xy=IntArray(2);view.getLocationOnScreen(xy)
                                val visible=Rect();val isVisible=view.isShown && view.getGlobalVisibleRect(visible)
                                record=record.copy(text=(view as? TextView)?.let {displayedText(it)} ?: record.text,
                                    contentDescription=view.contentDescription?.toString() ?: record.contentDescription,
                                    visible=isVisible,visibleRegions=if(isVisible)listOf(AndroidScreenNodes.rect(visible))else emptyList(),
                                    boundsInScreen=ScreenRect(xy[0],xy[1],xy[0]+view.width,xy[1]+view.height),source="APP_VIEW")
                            } else record=record.copy(source="APP_VIRTUAL_NODE")
                            retainedBytes+=ScreenContentBudget.estimate(record)
                            if(retainedBytes>ScreenContentBudget.MAX_RETAINED_BYTES){issues+=ScreenIssue("MEMORY_BUDGET","达到应用快照内存预算");queue.clear();break}
                            nodes+=record
                            if(provider!=null)children.filter {it.toInt()==accessibilityView}.forEach {child->enqueue(Work(view,work.window,id,work.depth+1,(child ushr 32).toInt()))}
                        } finally {if(info!=null){@Suppress("DEPRECATION") info.recycle()}}
                    } } finally {collecting.set(false)}
                    if(queue.isNotEmpty() && System.nanoTime()<until && nodes.size<options.maxNodes) {main.post(this);return}
                    if(queue.isNotEmpty())issues+=ScreenIssue("APP_BUDGET","应用采集达到时间或节点预算")
                    if(sequence.get()!=epoch)issues+=ScreenIssue("APP_CHANGED","应用采集期间界面发生变化")
                    result.complete(ScreenSnapshot(capturedAt=System.currentTimeMillis(),capturedNanos=start,durationNanos=System.nanoTime()-start,userId=Process.myUid()/100000,
                        displayId=options.displayId,generation=epoch,windows=windows,nodes=nodes.groupBy {it.windowId to it.parentId}.let {children -> nodes.map {node ->
                            node.copy(childIds=(node.childIds+children[node.windowId to node.id].orEmpty().map {it.id}).distinct())
                        } },complete=issues.isEmpty(),issues=issues,source="APP_ENHANCED"))
                } catch(e:Exception) {collecting.set(false);result.completeExceptionally(e)}
            }
        }
        val handle=java.util.UUID.randomUUID().toString()
        snapshots[handle]=Capture(result,until){main.removeCallbacks(pump)}
        main.post(pump)
        return handle
    }
    // One bounded completion wait. Empty means end of the immutable result.
    override fun read(handle:String,offset:Int):ByteArray? {
        caller();val capture=requireNotNull(snapshots[handle])
        val value=try { capture.result.get((capture.deadline-System.nanoTime()).coerceAtLeast(0),TimeUnit.NANOSECONDS) }
        catch(e:TimeoutException) { throw IllegalStateException("应用内容采集超时",e) }
        catch(e:ExecutionException) { throw IllegalStateException("应用内容采集失败",e.cause ?: e) }
        catch(e:InterruptedException) { Thread.currentThread().interrupt();throw IllegalStateException("应用内容采集已取消",e) }
        val bytes=capture.bytes ?: synchronized(capture) {
            capture.bytes ?: Wire.json.encodeToString(ScreenSnapshot.serializer(),value).toByteArray().also {
                require(it.size<=32*1024*1024){"应用内容超过传输预算"};capture.bytes=it
            }
        }
        require(offset in 0..bytes.size);return bytes.copyOfRange(offset,minOf(bytes.size,offset+128*1024))
    }
    override fun release(handle:String) {caller();snapshots.remove(handle)?.let{it.result.cancel(false);it.cancel()}}
    override fun close() {
        val created=synchronized(inputLock) { closed=true;inputCreation }
        created?.thenAccept { it.close() }
        configurationRevision.incrementAndGet();main.post{runCatching { stop() }}
    }
}
