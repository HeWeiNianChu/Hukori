package com.hewei.hukori.hook

import android.content.*
import android.graphics.Rect
import android.graphics.Region
import android.graphics.RegionIterator
import android.os.*
import android.util.SparseArray
import android.view.accessibility.*
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** Scoped accessibility client interests and direct application-window connections. No UiAutomation slot. */
internal class SystemScreenContent(private val context: Context, private val loader: ClassLoader,
    private val user: () -> Int, private val enhancements: ScreenEnhancementBroker, private val install: (Method, String, XposedInterface.Hooker) -> AutoCloseable) : ScreenContentPort {
    private val bindings by lazy { SystemScreenBindings(loader, connection.hasMatrix) }
    private val sourceEpoch = ScreenSourceEpoch()
    // Interest/callback changes may advance sourceEpoch without replacing the physical source.
    private val captureEpoch = AtomicLong()
    @Volatile private var sourceReady = false
    private var sourceUser: Int? = null
    private val connectionValue = lazy { SystemScreenConnection(loader) }
    private val connection by connectionValue
    private val hooks = ArrayList<AutoCloseable>()
    private val delivery = java.util.concurrent.ThreadPoolExecutor(0,1,10,TimeUnit.SECONDS,java.util.concurrent.ArrayBlockingQueue<Runnable>(256),
        {r->Thread(r,"hukori-screen-events").apply{isDaemon=true}})
    private val droppedEvents=AtomicLong()
    private val needsResync = java.util.concurrent.atomic.AtomicBoolean()
    private val callbackFailures = AtomicLong()
    private fun postEvent(owner: Int = user(), epoch: Long = sourceEpoch.get(), task:()->Unit) {
        if(closed) return
        try { delivery.execute {
            if(!closed && user() == owner && sourceEpoch.get() == epoch) {
                runCatching(task).onFailure { callbackFailures.incrementAndGet() }
                if(needsResync.getAndSet(false) && enabled) requestedDisplays.forEach { display ->
                    runCatching { callback(ScreenChange(display, resynchronize = true, synchronizeNow = true)) }.onFailure { callbackFailures.incrementAndGet() }
                }
            }
        } } catch(_:java.util.concurrent.RejectedExecutionException) { droppedEvents.incrementAndGet(); needsResync.set(true) }
    }
    private val generation = AtomicLong()
    private val windowChanges = java.util.concurrent.ConcurrentHashMap<Int,Long>()
    private val displayChanges = java.util.concurrent.ConcurrentHashMap<Int,Long>()
    private val recoveryPasses = AtomicLong()
    private val recoveryReusedNodes = AtomicLong()
    private val windowReads = AtomicLong()
    private val copiedNodes = AtomicLong()
    private val prefetchHits = AtomicLong()
    private data class Dirty(val stamp:Long,val roots:Set<String>?)
    private val dirtyWindows=java.util.concurrent.ConcurrentHashMap<Int,Dirty>()
    private val subtreeReads=AtomicLong()
    private val reusedNodes=AtomicLong()
    private val changeLock=Any()
    private fun recordChange(change:ScreenChange, epoch: Long = sourceEpoch.get()) = synchronized(changeLock) {
        if(epoch != sourceEpoch.get()) return@synchronized
        val stamp=generation.incrementAndGet()
        if(change.windowId < 0) {
            displayChanges[change.displayId]=stamp
        } else {
            windowChanges[change.windowId]=stamp
            val root=change.sourceId?.takeIf { it.toLongOrNull()!=null && change.eventType in setOf(16,2048,4096) && !change.resynchronize }
            dirtyWindows.compute(change.windowId) { _,old ->
                val roots=if(root==null || old!=null && old.roots==null) null else old?.roots.orEmpty()+root
                Dirty(stamp,roots?.takeIf {it.size<=64})
            }
        }
    }
    private val cache = java.util.concurrent.ConcurrentHashMap<Int,ScreenCapturedWindow>()
    private fun changeStamp(window:ScreenWindow) = maxOf(windowChanges[window.id] ?: 0L, displayChanges[window.displayId] ?: 0L)
    private val clientUsers=java.util.concurrent.ConcurrentHashMap<Any,Int>()
    @Volatile private var scopedClients=emptySet<Any>()
    @Volatile private var clientsByCallback=emptyMap<Any,Any>()
    @Volatile private var interactive = context.getSystemService(PowerManager::class.java).isInteractive
    @Volatile private var manager: Any? = null
    @Volatile private var queries = emptyList<ScreenQuery>()
    @Volatile private var callback: (ScreenChange) -> Unit = {}
    @Volatile private var closed = false
    private val requestedDisplays get() = queries.map { it.displayId }.toSet()
    private val enabled get() = sourceReady && queries.isNotEmpty() && interactive && !closed
    private val relevantEvents = AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
        AccessibilityEvent.TYPE_WINDOWS_CHANGED or AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED or AccessibilityEvent.TYPE_VIEW_SCROLLED or
        AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED or AccessibilityEvent.TYPE_VIEW_SELECTED
    private fun field(target: Any, name: String): Any? = bindings.field(target, name)
    private fun call(target: Any, name: String, vararg args: Any?): Any? = bindings.call(target, name, *args)
    private fun wants(client: Any): Boolean {
        if(!enabled) return false
        if(bindings.hasUid) {
            val uid=field(client,"mUid") as Int
            if(uid/100000!=user() && uid!=1000)return false
        } else {
            val callback=requireNotNull(field(client,"mCallback"))
            if(callback !in scopedClients && clientUsers[callback]!=user())return false
        }
        if(manager?.let { bindings.proxyClient(it,client) } == true) return false
        val names = (field(client,"mPackageNames") as? Array<*>)?.filterIsInstance<String>().orEmpty()
        return queries.any { q -> q.packages.isEmpty() || names.any { it in q.packages } }
    }
    private val receiver = object: BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            val owner=user()
            val epoch=synchronized(changeLock) {
                interactive = intent.action == Intent.ACTION_SCREEN_ON
                captureEpoch.incrementAndGet()
                sourceEpoch.incrementAndGet().also {
                    generation.incrementAndGet();cache.clear();bindEnhancementEvents(it,owner,callback)
                }
            }
            postEvent(owner,epoch) {
                synchronized(this@SystemScreenContent) {
                    enhancements.interests(if(enabled) queries else emptyList())
                    refreshClients()
                }
                requestedDisplays.forEach { callback(ScreenChange(it,resynchronize=true,synchronizeNow=true)) }
            }
        }
    }
    private fun bindEnhancementEvents(epoch: Long, owner: Int, changed: (ScreenChange) -> Unit) {
        enhancements.onChanged={ event -> recordChange(event,epoch);postEvent(owner,epoch){if(enabled)changed(event)} }
    }
    private var receiverInstalled = false
    private val windowReady = ScreenWindowSignal()
    override fun isInteractive() = interactive
    private fun observe(name: String, body: (XposedInterface.Chain) -> Any?) {
        hooks += install(bindings.hooks.getValue(name), "hukori.screen.$name", XposedInterface.Hooker { chain -> body(chain) })
    }
    private fun releaseHooks(): Throwable? {
        var failure: Throwable? = null
        hooks.toList().asReversed().forEach { handle ->
            try { handle.close(); hooks.remove(handle) }
            catch(t: Throwable) { if(failure == null) failure = t else failure!!.addSuppressed(t) }
        }
        return failure
    }
    private fun start() {
        check(hooks.isEmpty()) { "屏幕来源尚有未释放的 Hook" }
        sourceReady = false
        captureEpoch.incrementAndGet()
        val prepared = bindings // Resolve every contract before installing any Hook.
        val serviceManager = Class.forName("android.os.ServiceManager",false,loader)
        val binder = serviceManager.getMethod("getService",String::class.java).invoke(null,"accessibility")
        check(prepared.managerClass.isInstance(binder)) { "屏幕通道需要系统进程内的无障碍管理器" }
        connection.rootId // Validate node protocol declarations before installing any hooks.
        manager = binder
        try {
            observe("addClient") { chain ->
                val uid = Binder.getCallingUid()
                val result = chain.proceed() as Long
                runCatching {
                    clientUsers[chain.args[0]!!]=uid/100000
                    val names=context.packageManager.getPackagesForUid(uid).orEmpty()
                    val interested=enabled && uid/100000 == user() && queries.any {it.packages.isEmpty() || names.any(it.packages::contains)}
                    if(enabled) postEvent { synchronized(this@SystemScreenContent) { refreshClients() } }
                    if(interested) result or (1L shl 32) or relevantEvents.toLong() else result
                }.getOrDefault(result)
            }
            observe("addAccessibilityInteractionConnection") {chain->
                val owner = user(); val epoch = sourceEpoch.get()
                val result=chain.proceed();runCatching {windowReady.signal();postEvent(owner,epoch){if(enabled)requestedDisplays.forEach{callback(ScreenChange(it,resynchronize=true))}}};result
            }
            observe("computeRelevantEventTypesLocked") { chain ->
                val result = chain.proceed() as Int
                if(chain.args.size == 2 && runCatching { wants(chain.args[1]!!) }.getOrDefault(false)) result or relevantEvents else result
            }
            observe("state") { chain ->
                if(!enabled) chain.proceed() else {
                    val interested = runCatching {
                        val client = if(bindings.cookieState) chain.args[1] else clientsByCallback[chain.args[1]]
                        client != null && wants(client)
                    }.getOrDefault(false)
                    if(interested) chain.proceed(chain.args.toTypedArray().apply { this[0] = (this[0] as Int) or 1 }) else chain.proceed()
                }
            }
            observe("dispatchAccessibilityEventLocked") { chain ->
                val owner = user(); val epoch = sourceEpoch.get()
                val event = chain.args[0] as AccessibilityEvent
                val service = manager
                if(enabled && service != null && chain.thisObject === bindings.eventOwner(service) && event.eventType and relevantEvents != 0) runCatching {
                    val display = bindings.eventDisplay(service, owner, event)
                    if(event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) windowReady.signal()
                    val change = ScreenChange(display ?: -1,event.windowId,
                        runCatching { call(event,"getSourceNodeId")?.toString() }.getOrNull(),
                        eventText = event.text.asSequence().mapNotNull { it?.takeIf { text -> text.length <= 8192 }?.toString() }.take(16).toList(),
                        packageName = event.packageName?.toString().orEmpty(),eventType = event.eventType,
                        resynchronize = event.eventType in setOf(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,AccessibilityEvent.TYPE_WINDOWS_CHANGED))
                    if(display != null) {
                        recordChange(change, epoch)
                        postEvent(owner, epoch) { if(enabled) callback(change) }
                    } else requestedDisplays.forEach { requested ->
                        // No reliable display identity: refresh interested displays without
                        // attributing this event's text/window to an arbitrary display.
                        val resync = ScreenChange(requested, resynchronize = true)
                        recordChange(resync, epoch)
                        postEvent(owner, epoch) { if(enabled) callback(resync) }
                    }
                }
                chain.proceed()
            }
            observe("stopTrackingWindows") { chain ->
                if(bindings.legacyWindows) {
                    val service = manager
                    if(enabled && service != null && chain.thisObject === service && android.view.Display.DEFAULT_DISPLAY in requestedDisplays &&
                        runCatching { chain.args[0] === call(service,"getUserStateLocked",user()) }.getOrDefault(false)) {
                        runCatching { bindings.ensureLegacyTracking(service) }.fold({ null }, {
                            callbackFailures.incrementAndGet(); chain.proceed()
                        })
                    } else chain.proceed()
                } else if(enabled && chain.args[0] in requestedDisplays) null else chain.proceed()
            }
            if(!receiverInstalled) {
                val filter = IntentFilter().apply { addAction(Intent.ACTION_SCREEN_ON);addAction(Intent.ACTION_SCREEN_OFF) }
                if(Build.VERSION.SDK_INT >= 33) context.registerReceiver(receiver,filter,Context.RECEIVER_NOT_EXPORTED) else @Suppress("DEPRECATION") context.registerReceiver(receiver,filter)
                receiverInstalled = true
            }
            sourceReady = true
        } catch(t: Throwable) {
            sourceReady = false
            releaseHooks()?.let(t::addSuppressed)
            if(hooks.isEmpty()) manager = null
            throw t
        }
    }
    private fun clients(): List<Any> {
        val service = manager ?: return emptyList()
        val mutex = requireNotNull(field(service,"mLock"))
        return synchronized(mutex) {
            val state = requireNotNull(call(service,"getUserStateLocked",user()))
            val lists = listOfNotNull(field(service,"mGlobalClients"), field(state,"mUserClients"))
            buildList { lists.forEach { list ->
                val count = call(list,"beginBroadcast") as Int
                try { for(i in 0 until count) call(list,"getBroadcastCookie",i)?.let(::add) }
                finally { call(list,"finishBroadcast") }
            } }
        }
    }
    private fun refreshClients() {
        val service = manager ?: return
        val mutex = requireNotNull(field(service,"mLock"))
        val rows = clients()
        clientsByCallback=rows.associateBy { requireNotNull(field(it,"mCallback")) }
        scopedClients=clientsByCallback.keys
        clientUsers.keys.retainAll(scopedClients)
        val stateAndEvents = synchronized(mutex) {
            val state = requireNotNull(call(service,"getUserStateLocked",user()))
            val base = bindings.clientState(service,state)
            rows.filterNot { bindings.proxyClient(service,it) }.map { client -> Triple(requireNotNull(field(client,"mCallback")), if(wants(client)) base or 1 else base,
                call(service,"computeRelevantEventTypesLocked",state,client) as Int) }
        }
        stateAndEvents.forEach { (client,state,events) -> runCatching { call(client,"setState",state);call(client,"setRelevantEventTypes",events) } }
        if(enabled) bindings.startTracking(service,requestedDisplays)
        synchronized(mutex) {
            call(service,"updateWindowsForAccessibilityCallbackLocked",requireNotNull(call(service,"getUserStateLocked",user())))
        }
    }
    @Synchronized override fun setInterests(queries: List<ScreenQuery>, changed: (ScreenChange) -> Unit) {
        // Retirement may be retried explicitly after a failed unhook/unregister.
        if(closed && queries.isNotEmpty()) return
        val owner = user()
        val previousCallback=callback
        val previous=this.queries
        val selected=queries.distinct()
        val observedEpoch=sourceEpoch.get()
        val activeNow=if(selected.isEmpty()) interactive else context.getSystemService(PowerManager::class.java).isInteractive
        if(sourceUser != owner) {captureEpoch.incrementAndGet();generation.incrementAndGet();cache.clear();windowChanges.clear();displayChanges.clear();dirtyWindows.clear()}
        sourceUser=owner
        val epoch = synchronized(changeLock) {
            // A power broadcast received during the initial read is newer than that read.
            if(sourceEpoch.get()==observedEpoch) interactive=activeNow
            sourceEpoch.configure(owner,selected,changed).also {
                callback=changed;this.queries=selected;bindEnhancementEvents(it,owner,changed)
            }
        }
        if(this.queries.isEmpty()) {
            captureEpoch.incrementAndGet()
            sourceReady = false
            var failure:Throwable?=null
            try {enhancements.interests(emptyList())}catch(t:Throwable){failure=t}
            try {refreshClients()}catch(t:Throwable){if(failure==null)failure=t else failure!!.addSuppressed(t)}
            releaseHooks()?.let { if(failure==null)failure=it else failure!!.addSuppressed(it) }
            if(receiverInstalled)try{context.unregisterReceiver(receiver);receiverInstalled=false}catch(t:Throwable){if(failure==null)failure=t else failure!!.addSuppressed(t)}
            cache.clear();windowChanges.clear();displayChanges.clear();dirtyWindows.clear();clientUsers.clear();scopedClients=emptySet();clientsByCallback=emptyMap();delivery.queue.clear();needsResync.set(false)
            if(hooks.isEmpty())manager=null
            callback={};enhancements.onChanged={};sourceEpoch.clear()
            failure?.let{throw it}
            return
        }
        try {
            enhancements.interests(if(interactive) selected else emptyList())
            if(!sourceReady) {
                releaseHooks()?.let { throw it }
                start()
            }
            if(previous.map {it.packages to it.displayId}.toSet()!=this.queries.map {it.packages to it.displayId}.toSet())refreshClients()
            if(previous.isNotEmpty() && previous != selected) postEvent(owner,epoch) {
                if(enabled) requestedDisplays.forEach { changed(ScreenChange(it,resynchronize=true,synchronizeNow=true)) }
            }
        } catch(t:Throwable) {
            this.queries=previous
            synchronized(changeLock) {
                sourceEpoch.incrementAndGet()
                val restoredEpoch=sourceEpoch.configure(owner,previous,previousCallback)
                callback=previousCallback;bindEnhancementEvents(restoredEpoch,owner,previousCallback)
            }
            runCatching { enhancements.interests(if(interactive) previous else emptyList()) }.onFailure(t::addSuppressed)
            if(previous.isNotEmpty()) runCatching {refreshClients()}.onFailure(t::addSuppressed)
            if(previous.isEmpty()) {
                sourceReady=false
                callback={};enhancements.onChanged={}
                cache.clear();windowChanges.clear();displayChanges.clear();dirtyWindows.clear();clientUsers.clear();scopedClients=emptySet();clientsByCallback=emptyMap();delivery.queue.clear()
                runCatching { refreshClients() }.onFailure(t::addSuppressed)
                releaseHooks()?.let(t::addSuppressed)
                if(receiverInstalled) runCatching { context.unregisterReceiver(receiver);receiverInstalled=false }.onFailure(t::addSuppressed)
                if(hooks.isEmpty())manager=null
            }
            throw t
        }
    }
    private data class WindowConnection(val window: ScreenWindow, val connection: Any?, val token: Any?, val matrix: FloatArray?,
        val magnification: Any?, val magnificationSnapshot: ScreenMagnification?)
    private fun windows(displayId: Int, service: Any = requireNotNull(manager)): List<WindowConnection> {
        val mutex = requireNotNull(field(service,"mLock"))
        return synchronized(mutex) {
            val values = bindings.windowList(service,displayId)
            values.mapNotNull { info ->
                val remote = bindings.connection(service,user(),info.id)
                val bounds = Rect().also(info::getBoundsInScreen)
                val region = bindings.region(service,info,bounds)
                val parts = ArrayList<ScreenRect>();val iterator=RegionIterator(region);val r=Rect()
                while(iterator.next(r)) parts+=AndroidScreenNodes.rect(r)
                if(parts.isEmpty()) return@mapNotNull null
                val transform=if(connection.hasMatrix) call(service,"getWindowTransformationMatrixAndMagnificationSpec",info.id) as? android.util.Pair<*,*> else null
                val magnification=if(connection.hasMatrix) transform?.second else call(service,"getCompatibleMagnificationSpecLocked",info.id)
                val token=bindings.token(service,user(),info.id)
                WindowConnection(ScreenWindow(info.id,displayId,System.identityHashCode(token).toLong(),
                    remote?.let { field(it,"mPackageName") }?.toString().orEmpty(),info.title?.toString(),info.type,info.layer,info.isActive,info.isFocused,
                    AndroidScreenNodes.rect(bounds),parts,context.getSystemService(android.hardware.display.DisplayManager::class.java).getDisplay(displayId)?.rotation ?: 0),
                    remote?.let { field(it,"mConnection") },token,(transform?.first as? FloatArray)?.copyOf(),magnification,
                    bindings.magnification.snapshot(magnification))
            }
        }
    }
    fun inputNode(ref:InputNodeReference,token:RunToken):ScreenNode {
        token.check();check(ref.userId==user()){ "输入目标所属用户已变化" }
        val current=windows(ref.displayId).singleOrNull{it.window.id==ref.windowId} ?: error("输入目标窗口已关闭")
        check(current.window.generation==ref.windowGeneration && current.window.packageName==ref.packageName){"输入目标窗口已更换"}
        val region=Region().apply{current.window.visibleRegions.forEach{op(it.left,it.top,it.right,it.bottom,Region.Op.UNION)}}
        val id=ref.nodeId.toLong()
        val node=requireNotNull(connection.inputNode(requireNotNull(current.connection),id,region,current.matrix,current.magnification,token)){"输入目标控件已消失"}
        return try{AndroidScreenNodes.copy(node,current.window,id,null,emptyList(),0,0)}finally{@Suppress("DEPRECATION")node.recycle()}
    }
    fun inputAction(ref:InputNodeReference,action:Int,arguments:Bundle,token:RunToken):Boolean {
        token.check();check(ref.userId==user()) {"输入目标所属用户已变化"}
        val current=windows(ref.displayId).singleOrNull{it.window.id==ref.windowId} ?: error("输入目标窗口已关闭")
        check(current.window.generation==ref.windowGeneration && (ref.packageName.isEmpty() || current.window.packageName==ref.packageName)) {"输入目标窗口已更换"}
        return connection.action(requireNotNull(current.connection),ref.nodeId.toLong(),action,arguments,token)
    }
    private data class CaptureSource(val userId:Int,val epoch:Long,val service:Any)
    private fun captureSource() = CaptureSource(user(),captureEpoch.get(),requireNotNull(manager))
    private fun checkSource(source:CaptureSource,token:RunToken) {
        token.check()
        if(user()!=source.userId || captureEpoch.get()!=source.epoch || manager!==source.service || closed)
            throw java.util.concurrent.CancellationException("屏幕内容来源或执行用户已变化")
    }
    private data class WindowFrame(val connections:List<WindowConnection>,val checkpoint:ScreenCaptureCheckpoint,val empty:Boolean)
    private fun revision(item:WindowConnection) = ScreenWindowRevision(item.window,changeStamp(item.window),
        item.token?.let(::ScreenObjectIdentity),item.connection?.let(::ScreenObjectIdentity),item.matrix?.toList(),
        item.magnificationSnapshot,displayChanges[item.window.displayId] ?: 0L)
    private fun windowFrame(query:ScreenQuery,service:Any):WindowFrame {
        // Lock order is AMS -> changeLock, identical to the event hook. Never call windows()
        // under changeLock: that would invert the order and block the system event thread.
        return synchronized(requireNotNull(field(service,"mLock"))) {
            val all=windows(query.displayId,service)
            val selected=all.filter { (query.packages.isEmpty() || it.window.packageName.isEmpty() || it.window.packageName in query.packages) &&
                (query.windowTypes.isEmpty() || it.window.type in query.windowTypes) }
            val checkpoint=synchronized(changeLock) {
                ScreenCaptureCheckpoint(generation.get(),selected.map(::revision))
            }
            WindowFrame(selected,checkpoint,all.isEmpty())
        }
    }
    override fun capture(query: ScreenQuery, token: RunToken): ScreenSnapshot {
        val start=System.nanoTime();val source=captureSource()
        val deadline=minOf(token.deadlineNanos,start+TimeUnit.MILLISECONDS.toNanos(query.timeoutMs))
        return ScreenCaptureRecovery.capture(token,deadline,recovered={recoveryPasses.incrementAndGet()}) { retained ->
            captureInternal(query,token,true,deadline,source,retained)
        }.copy(capturedNanos=start,durationNanos=System.nanoTime()-start)
    }
    override fun captureChanged(query:ScreenQuery,token:RunToken,change:ScreenChange):ScreenSnapshot {
        if(change.windowId<0 || change.resynchronize)cache.clear()
        // Event sampling keeps its existing one-pass/subtree semantics; no action recovery loop.
        return captureInternal(query,token,true,Long.MAX_VALUE,captureSource()).snapshot
    }
    /** A real rooted event can refresh cached leaves without invalidating their BFS positions. */
    private fun refreshLeaves(old:ScreenCapturedWindow,item:WindowConnection,revision:ScreenWindowRevision,dirty:Dirty?,
        source:CaptureSource,token:RunToken,deadline:Long):ScreenCapturedWindow? {
        if(old.projection!=ScreenProjection.FULL || old.characters || !revision.canReuseSubtrees(old.revision) ||
            dirty?.stamp!=revision.stamp || dirty.roots.isNullOrEmpty())return null
        val index=old.nodes.associateBy {it.id}
        val roots=dirty.roots.map {index[it] ?: return null}
        if(roots.any {it.childIds.isNotEmpty()})return null
        val updates=HashMap<String,ScreenNode>()
        val region=Region().apply {item.window.visibleRegions.forEach {op(it.left,it.top,it.right,it.bottom,Region.Op.UNION)}}
        try {
            for(previous in roots) {
                checkSource(source,token)
                val id=previous.id.toLong()
                val result=connection.readBuffered(requireNotNull(item.connection),id,region,item.matrix,item.magnification,deadline,token,null,null,false)
                try {
                    val node=result.singleOrNull {connection.id(it)==id} ?: return null
                    if(node.childCount!=0 || previous.parentId!=null && connection.parent(node).toString()!=previous.parentId)return null
                    val value=AndroidScreenNodes.copy(node,item.window,id,previous.parentId?.toLong(),emptyList(),previous.depth,previous.order)
                    copiedNodes.incrementAndGet()
                    if(value.boundsInScreen!=previous.boundsInScreen || value.visibleRegions!=previous.visibleRegions || value.visible!=previous.visible)return null
                    updates[previous.id]=value
                } finally {result.forEach {@Suppress("DEPRECATION")it.recycle()}}
            }
        } catch(e:java.util.concurrent.CancellationException) {throw e}
        catch(_:Exception) {return null} // The ordinary traversal reports any failure under the same deadline.
        val nodes=old.nodes.map {updates[it.id] ?: it}
        subtreeReads.addAndGet(roots.size.toLong());reusedNodes.addAndGet((nodes.size-roots.size).toLong())
        return old.copy(revision=revision,nodes=nodes,bytes=nodes.sumOf(ScreenContentBudget::estimate))
    }
    private fun captureInternal(query:ScreenQuery,token:RunToken,reuse:Boolean,outerDeadline:Long,source:CaptureSource,
        requestCache:MutableMap<Int,ScreenCapturedWindow>?=null): ScreenCapturePass {
        checkSource(source,token)
        val start = System.nanoTime();val epoch = generation.get();val selectedUser=source.userId
        val service = source.service
        val deadline = minOf(outerDeadline,token.deadlineNanos,start+TimeUnit.MILLISECONDS.toNanos(query.timeoutMs))
        val cache=requestCache ?: this.cache
        if(!isInteractive()) {
            val checkpoint=ScreenCaptureCheckpoint(epoch,emptyList())
            return ScreenCapturePass(ScreenSnapshot(capturedAt=System.currentTimeMillis(),capturedNanos=start,durationNanos=0,userId=selectedUser,displayId=query.displayId,
                generation=epoch,windows=emptyList(),nodes=emptyList(),complete=false,issues=listOf(ScreenIssue("SCREEN_OFF","屏幕已关闭"))),checkpoint,checkpoint)
        }
        val signal=windowReady.next()
        var frame=windowFrame(query,service)
        if(frame.empty) {
            try { token.awaitCompletion(signal,minOf(TimeUnit.MILLISECONDS.toNanos(500),(deadline-System.nanoTime()).coerceAtLeast(0))) }
            catch(_:java.util.concurrent.TimeoutException) { token.check() }
            frame=windowFrame(query,service)
        }
        checkSource(source,token)
        val available=frame.connections
        val enhanced = query.copy(enhancedPackages = query.enhancedPackages.intersect(available.map { it.window.packageName }.toSet()))
        // Replacement app trees must be merged before applying a global range. Native-only
        // reads can stop the actual Binder traversal as soon as their cursor has enough data.
        val cursor = if(enhanced.enhancedPackages.isEmpty() && (query.readScope.mode != ScreenReadMode.ALL || query.decisionOnly))
            ScreenReadCursor(query, available.map { it.window }) else null
        val revisions=frame.checkpoint.windows.associateBy {it.window.id}
        val sampled=frame.checkpoint.windows.toMutableList()
        val nodes=ArrayList<ScreenNode>();val issues=ArrayList<ScreenIssue>();var retainedBytes=0L
        if(frame.empty) issues+=ScreenIssue("NO_WINDOWS","窗口连接尚未就绪或没有可读取窗口")
        cache.keys.retainAll(revisions.keys)
        if(requestCache!=null)ScreenCaptureRecovery.retainCurrent(cache,frame.checkpoint)
        // Account for stable windows that have not been appended yet, so replacement reads
        // cannot temporarily retain a second snapshot's worth of nodes or bytes.
        var reservedNodes=if(requestCache!=null)cache.values.sumOf {it.nodes.size} else 0
        var reservedBytes=if(requestCache!=null)cache.values.sumOf {it.bytes} else 0L
        for((index,item) in available.withIndex()) {
            if(cursor?.done == true) break
            checkSource(source,token)
            // Events before this window is actually read are already included in its nodes.
            // Keep the initial topology/transform; final validation still checks those values.
            val revision=synchronized(changeLock) { revision(item) }
            sampled[index]=revision
            var old=cache[item.window.id].let { prior ->
                if(requestCache!=null && prior!=null) {reservedNodes-=prior.nodes.size;reservedBytes-=prior.bytes}
                if(requestCache!=null && prior?.revision!=revision) {cache.remove(item.window.id);null} else prior
            }
            val nodeLimit=query.maxNodes-reservedNodes
            val byteLimit=ScreenContentBudget.MAX_RETAINED_BYTES-reservedBytes
            if(item.connection == null) { issues += ScreenIssue("MISSING_CONNECTION", "可见窗口没有节点连接", item.window.id); continue }
            if(nodes.size >= nodeLimit) { issues += ScreenIssue("NODE_BUDGET", "达到节点预算", item.window.id); break }
            val stamp=revision.stamp
            val dirty=dirtyWindows[item.window.id]
            val prefixSufficient=cursor!=null && query.readScope.mode==ScreenReadMode.RANGE && query.readScope.count==ScreenNodeCountMode.VISITED &&
                (old?.nodes?.size ?: 0)>=query.readScope.end-cursor.visitedNodes
            if(cursor!=null && requestCache==null && reuse && old!=null && (old.exhausted || prefixSufficient) &&
                old.revision!=revision && old.supports(query)) {
                val refreshed=refreshLeaves(old,item,revision,dirty,source,token,deadline)
                if(refreshed!=null) {old=refreshed;cache[item.window.id]=refreshed}
            }
            val cached=old
            if(reuse && cached!=null && cached.revision==revision && cached.supports(query) && (cached.exhausted || prefixSufficient) &&
                (nodes.size+cached.nodes.size<=nodeLimit || cursor != null)) {
                val first=nodes.size
                for(node in cached.nodes) {
                    if(cursor?.done == true) break
                    if(nodes.size >= nodeLimit) { issues+=ScreenIssue("NODE_BUDGET","达到节点预算",item.window.id);break }
                    val bytes=ScreenContentBudget.estimate(node)
                    if(retainedBytes+bytes>byteLimit){issues+=ScreenIssue("MEMORY_BUDGET","达到快照内存预算",item.window.id);break}
                    val order=nodes.size; val value=if(node.order==order)node else node.copy(order=order)
                    nodes+=value;retainedBytes+=bytes;cursor?.offer(value)
                }
                if(requestCache!=null)recoveryReusedNodes.addAndGet((nodes.size-first).toLong())
                if(requestCache==null && dirty!=null && cached.revision.stamp==dirty.stamp)dirtyWindows.remove(item.window.id,dirty)
                continue
            }
            cache.remove(item.window.id)
            windowReads.incrementAndGet()
            val firstNode=nodes.size;val firstIssue=issues.size;val firstBytes=retainedBytes
            val subtree=if(cursor==null && requestCache==null && reuse && cached!=null && cached.exhausted && cached.projection==ScreenProjection.FULL &&
                revision.canReuseSubtrees(cached.revision) && cached.supports(query) && dirty?.stamp==stamp && dirty.roots!=null)
                ScreenSubtrees.plan(cached.nodes,dirty.roots) else null
            if(subtree!=null) {
                val retained=subtree.retained
                val bytes=retained.sumOf(ScreenContentBudget::estimate)
                if(nodes.size+retained.size>=nodeLimit || retainedBytes+bytes>byteLimit) {
                    issues+=ScreenIssue("NODE_BUDGET","保留节点达到读取预算",item.window.id);break
                }
                nodes.addAll(retained);retainedBytes+=bytes;reusedNodes.addAndGet(retained.size.toLong());subtreeReads.addAndGet(subtree.roots.size.toLong())
            }
            data class Pending(val id:Long,val parent:Long?,val depth:Int)
            val queue=java.util.ArrayDeque<Pending>()
            if(subtree==null)queue.add(Pending(connection.rootId,null,0)) else subtree.roots.forEach {queue.add(Pending(it.id.toLong(),it.parentId?.toLong(),it.depth))}
            val seen=HashSet<Long>()
            val returnedIds=HashSet<Long>()
            var queueClipped=false
            val prefetched=connection.newPrefetchBuffer()
            val region=Region().apply {item.window.visibleRegions.forEach {r->op(r.left,r.top,r.right,r.bottom,Region.Op.UNION)}}
            try {
                while(queue.isNotEmpty()) {
                    checkSource(source,token)
                    if(System.nanoTime()>=deadline){issues+=ScreenIssue("TIMEOUT","屏幕内容读取期限已到",item.window.id);break}
                    if(nodes.size>=nodeLimit) {issues+=ScreenIssue("NODE_BUDGET","达到节点预算",item.window.id);break}
                    val next=queue.removeFirst();if(!seen.add(next.id))continue
                    val node=prefetched.take(next.id)?.also {prefetchHits.incrementAndGet()} ?: run {
                        val results=connection.readBuffered(item.connection,next.id,region,item.matrix,item.magnification,deadline,token,null,prefetched,
                            prefetchChildren=(cursor?.remainingVisits ?: (nodeLimit-nodes.size))>1)
                        selectScreenNode(results,next.id,next.id==connection.rootId,connection::id,prefetched) { @Suppress("DEPRECATION") it.recycle() }
                    }
                    if(node==null) {issues+=ScreenIssue("MISSING_NODE","节点不可用",item.window.id);continue}
                    try {
                        val id=connection.id(node)
                        if(!returnedIds.add(id))continue
                        val children=connection.children(node)
                        var copied=AndroidScreenNodes.copy(node,item.window,id,next.parent,children,next.depth,nodes.size,query.projection,query.toolTextMetadata)
                        copiedNodes.incrementAndGet()
                        if(query.projection==ScreenProjection.FULL && query.characterBounds && copied.text?.isNotEmpty()==true && AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_KEY in node.availableExtraData) {
                            val extra=Bundle().apply {
                                putString("android.view.accessibility.AccessibilityNodeInfo.extra_data_requested",AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_KEY)
                                putInt(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_ARG_START_INDEX,0)
                                putInt(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_ARG_LENGTH,minOf(copied.text!!.length,20000))
                            }
                            val detail=connection.read(item.connection,id,region,item.matrix,item.magnification,deadline,token,extra)
                            try { detail.firstOrNull {connection.id(it)==id}?.let {
                                val located = AndroidScreenNodes.copy(it,item.window,id,next.parent,children,next.depth,nodes.size)
                                copied = ScreenToolCharacters.merge(copied, located)
                            } }
                            finally {detail.forEach {@Suppress("DEPRECATION") it.recycle()}}
                        }
                        val nodeBytes=ScreenContentBudget.estimate(copied)
                        if(nodeBytes>byteLimit-retainedBytes){issues+=ScreenIssue("MEMORY_BUDGET","达到快照内存预算",item.window.id);break}
                        retainedBytes+=nodeBytes
                        nodes+=copied
                        cursor?.offer(copied)
                        if(cursor?.done==true)break
                        val remaining=(nodeLimit - nodes.size - queue.size).coerceAtLeast(0)
                        if(children.size > remaining) queueClipped=true
                        children.take(remaining).forEach { queue.add(Pending(it,id,next.depth+1)) }
                    } finally { @Suppress("DEPRECATION") node.recycle() }
                }
            } catch(e: java.util.concurrent.CancellationException) { throw e }
            catch(e: java.util.concurrent.TimeoutException) { issues+=ScreenIssue("TIMEOUT","屏幕内容读取期限已到",item.window.id) }
            catch(e: Exception) { issues+=ScreenIssue("READ_FAILED",e.cause?.message ?: e.message ?: e.javaClass.simpleName,item.window.id) }
            finally {prefetched.close()}
            if(queueClipped && cursor?.done!=true && issues.none {it.code=="NODE_BUDGET" && it.windowId==item.window.id})
                issues+=ScreenIssue("NODE_BUDGET", "节点子项达到遍历预算", item.window.id)
            if(changeStamp(item.window)!=stamp)issues+=ScreenIssue("WINDOW_CHANGED","采集期间窗口内容发生变化",item.window.id)
            if(subtree!=null) {
                val changedLayout=subtree.roots.any { root -> nodes.subList(firstNode,nodes.size).firstOrNull {it.id==root.id}?.boundsInScreen != root.boundsInScreen }
                if(changedLayout || firstIssue!=issues.size) {
                    cache.remove(item.window.id)
                    if(System.nanoTime()<deadline) {
                        val fallback=captureInternal(query,token,false,deadline,source)
                        return fallback.copy(snapshot=fallback.snapshot.copy(capturedNanos=start,durationNanos=System.nanoTime()-start))
                    }
                    val retainedIds=subtree.retained.map {it.id}.toSet()
                    nodes.subList(firstNode,nodes.size).removeAll {it.id in retainedIds}
                    issues+=ScreenIssue("SUBTREE_UNCERTAIN","局部结构或位置变化，剩余期限不足以重新读取窗口",item.window.id)
                }
                val reordered=ScreenSubtrees.ordered(nodes.subList(firstNode,nodes.size),firstNode)
                nodes.subList(firstNode,nodes.size).clear();nodes.addAll(reordered)
            }
            if(firstIssue==issues.size && queries.isNotEmpty() && !query.toolTextMetadata) {
                cache[item.window.id]=ScreenCapturedWindow(revision,nodes.subList(firstNode,nodes.size).toList(),query.characterBounds,
                    retainedBytes-firstBytes,query.projection,exhausted=cursor?.done!=true)
                if(requestCache==null && dirty!=null)dirtyWindows.remove(item.window.id,dirty)
            } else cache.remove(item.window.id)
            if(cache.values.sumOf {it.bytes}>ScreenContentBudget.MAX_RETAINED_BYTES)cache.clear()
        }
        checkSource(source,token)
        var result = ScreenSnapshot(capturedAt=System.currentTimeMillis(),capturedNanos=start,durationNanos=System.nanoTime()-start,userId=selectedUser,displayId=query.displayId,
            generation=epoch,windows=available.map { it.window },nodes=nodes,complete=issues.isEmpty(),issues=issues)
        if(enhanced.enhancedPackages.isNotEmpty()) {
            // An app endpoint sees only its own windows. Passing a global range to each peer
            // would count the range repeatedly and could stop before a replacement tree exists.
            val appQuery=enhanced.copy(readScope=ScreenReadScope(),decisionOnly=false)
            try { enhancements.capture(appQuery,token,deadline) { app -> result=ScreenSnapshotMerge.merge(result,app,appQuery) } }
            catch(e: java.util.concurrent.CancellationException) { throw e }
            catch(e:Exception) { result=result.copy(complete=false,issues=result.issues+ScreenIssue("ENHANCEMENT_FAILED",e.message ?: "应用增强失败")) }
            val missing = enhancements.missing(enhanced).map { ScreenIssue("ENHANCEMENT_NOT_LOADED","目标应用尚未加载增强通道：$it") }
            if(missing.isNotEmpty()) result=result.copy(complete=false,issues=result.issues+missing)
        }
        checkSource(source,token)
        val current=windowFrame(query,service).checkpoint
        checkSource(source,token)
        if(System.nanoTime()>=deadline)result=result.copy(complete=false,issues=result.issues+ScreenIssue("TIMEOUT","屏幕内容读取期限已到"))
        val before=frame.checkpoint.copy(windows=sampled)
        val changes=current.changesSince(before)
        if(changes.isNotEmpty())result=result.copy(complete=false,issues=(result.issues+changes).distinctBy {it.code to it.windowId})
        ScreenCaptureRecovery.retainCurrent(cache,current)
        val bounded=ScreenSnapshotMerge.bounded(result.copy(durationNanos=System.nanoTime()-start),query)
        return ScreenCapturePass(cursor?.finish(bounded) ?: bounded.withReadScope(query),before,current)
    }
    override fun diagnostics():Map<String,Long> = mapOf("sourceQueueOverflows" to droppedEvents.get(), "sourceCallbackFailures" to callbackFailures.get(),"subtreeReads" to subtreeReads.get(),"reusedNodes" to reusedNodes.get(),
        "screenRecoveryPasses" to recoveryPasses.get(),"screenRecoveryReusedNodes" to recoveryReusedNodes.get(),"screenWindowReads" to windowReads.get(),
        "screenCopiedNodes" to copiedNodes.get(),"screenPrefetchHits" to prefetchHits.get(),
        "screenNodeRequests" to if(connectionValue.isInitialized())connection.requests.get()else 0L)
    override fun close() { try { setInterests(emptyList(),{}) } finally {closed=true;delivery.shutdownNow()} }
}
