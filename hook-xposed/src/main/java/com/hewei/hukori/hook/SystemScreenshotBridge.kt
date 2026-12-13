package com.hewei.hukori.hook

import android.os.*
import com.hewei.hukori.ipc.*
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*
import java.util.UUID
import java.util.concurrent.*
import java.util.concurrent.atomic.*

internal class SystemScreenshotBridge(private val user: () -> Int, private val displayToken: (Int) -> IBinder,
    private val context: android.content.Context, private val windows: HukoriWindowFactory, private val ui: HukoriRuntimeUi) : ScreenshotPort, AutoCloseable {
    private data class Host(val endpoint: IHukoriScreenshotHost, val uid: Int, val state: ScreenshotHostState, val death: IBinder.DeathRecipient, val local: Boolean = false)
    private val system=AtomicReference<Host?>()
    private val application=AtomicReference<Host?>()
    private val requests=ConcurrentHashMap<String,Request>()
    private val displayQueues=HashMap<Int,java.util.ArrayDeque<Request>>()
    private data class Artifact(val host: Host, val userId: Int) { val releasing=AtomicBoolean() }
    private val artifacts=ConcurrentHashMap<String,Artifact>()
    private val io=ThreadPoolExecutor(2,2,30,TimeUnit.SECONDS,ArrayBlockingQueue(64),{ job -> ui.worker("hukori-screenshot-bridge",job) }).apply { allowCoreThreadTimeOut(true) }
    private val presentation=com.hewei.hukori.screenshot.ScreenshotPresentationHost(context,ui.handler,ui.surfaceIo,windows,user)
    private var platform: ScreenshotPlatformAccess?=null
    private val legacy by lazy { com.hewei.hukori.screenshot.LegacyScreenshotCapture.prepare(context.classLoader) }
    private fun closePreviewMemory(memory: HukoriScreenshotThumbnail?) { memory?.close() }
    fun configurePlatform(value: ScreenshotPlatformAccess) { check(requests.isEmpty());platform=value }
    private val localEndpoint=object:IHukoriScreenshotHost.Stub() {
        override fun getState()=Wire.json.encodeToString(ScreenshotHostState(connected=true))
        override fun capture(id:String,payload:String,token:IBinder?,callback:IHukoriScreenshotResult) { error("Local selection uses typed calls") }
        override fun captureHeadless(id:String,payload:String,token:IBinder?,callback:IHukoriScreenshotCaptureResult) { error("Local host cannot capture") }
        override fun captureConfigured(id:String,payload:String,target:Bundle,callback:IHukoriScreenshotCaptureResult) { error("Local host cannot capture") }
        override fun cancel(id:String)=presentation.cancel(id)
        override fun open(id:String):ParcelFileDescriptor = error("Local host has no image artifacts")
        override fun release(id:String) {}
    }
    private val localHost=Host(localEndpoint,Process.SYSTEM_UID,ScreenshotHostState(connected=true),IBinder.DeathRecipient {},true)
    private val generation=SystemClock.elapsedRealtimeNanos()
    private val closed=AtomicBoolean()
    private val presentationClosed=AtomicBoolean()
    private val previewBudget=com.hewei.hukori.screenshot.PreviewMemoryBudget()
    private val legacyBytes=AtomicLong()
    private val legacyBudget=minOf(128L*1024*1024,Runtime.getRuntime().maxMemory()/2)
    private val userContexts=com.hewei.hukori.runtime.HukoriUserContext(context)
    fun attach(endpoint: IHukoriScreenshotHost, uid: Int, app: Boolean) {
        check(!closed.get());require(uid>=0)
        val slot=if(app)application else system
        if(slot.get()?.let { it.endpoint.asBinder()==endpoint.asBinder() && it.uid==uid }==true)return
        val advertised=Wire.json.decodeFromString<ScreenshotHostState>(endpoint.state)
        require(advertised.version in 1..2)
        if(!app)require(advertised.headlessVersion>=ScreenshotAction.MIN_BACKEND_VERSION) {
            "SystemUI 取图后端需要加载新版模块（截图协议 ${ScreenshotAction.MIN_BACKEND_VERSION}）"
        }
        val state=advertised.copy(capabilities=platform?.capabilities(advertised.capabilities) ?: advertised.capabilities)
        val death=IBinder.DeathRecipient { detach(endpoint,app) }
        endpoint.asBinder().linkToDeath(death,0)
        val next=Host(endpoint,uid,state,death)
        val previous=slot.getAndSet(next)
        previous?.let(::retire)
        if(!endpoint.asBinder().isBinderAlive)detach(endpoint,app)
    }
    fun detach(endpoint: IHukoriScreenshotHost, app: Boolean) {
        val slot=if(app)application else system
        val previous=slot.get() ?: return
        if(previous.endpoint.asBinder()==endpoint.asBinder() && slot.compareAndSet(previous,null))retire(previous)
    }
    private fun retire(host: Host) {
        runCatching { host.endpoint.asBinder().unlinkToDeath(host.death,0) }
        requests.values.filter { it.peer===host }.forEach { it.close();if(!host.endpoint.asBinder().isBinderAlive)it.disconnected(host) }
        if(!closed.get())artifacts.entries.filter { it.value.host===host }.forEach { (id,_) -> release(id) }
    }
    fun state(app: Boolean): ScreenshotHostState {
        if(app) {
            val host=application.get() ?: return ScreenshotHostState(error="应弦框选宿主未连接")
            return runCatching { Wire.json.decodeFromString<ScreenshotHostState>(host.endpoint.state).copy(
                capabilities=system.get()?.state?.capabilities ?: ScreenshotCapabilities()) }
                .getOrElse { ScreenshotHostState(error=it.message ?: "框选宿主状态不可用") }
        }
        val policy=windows.state(RuntimeWindowQuery(RuntimeWindowPurpose.SCREENSHOT_SELECTION))
        val backend=system.get()?.state
        return ScreenshotHostState(connected=!closed.get() && ui.failure==null && policy.error.isEmpty(),
            captureAvailable=backend?.captureAvailable==true,backend=backend?.backend.orEmpty(),
            error=policy.error.ifEmpty { ui.failure?.message ?: backend?.error ?: "SystemUI 取图后端未连接，请加载新版模块" },
            levels=policy.levels.filter { it.type in ScreenshotAction.windowTypes },headlessVersion=backend?.headlessVersion ?: 0,
            capabilities=backend?.capabilities ?: ScreenshotCapabilities())
    }
    fun reset() {
        presentation.reset()
        requests.values.toTypedArray().forEach { it.close() }
        artifacts.keys.toTypedArray().forEach(::release)
        application.getAndSet(null)?.let(::retire)
    }
    fun isIdle() = requests.isEmpty() && artifacts.isEmpty() && presentation.isIdle() && io.activeCount==0 && io.queue.isEmpty() && previewBudget.retainedBytes==0 && legacyBytes.get()==0L
    override fun capture(spec: ScreenshotSpec, token: RunToken, complete: (Result<ScreenshotResult>) -> Unit): AutoCloseable {
        token.check();check(token.executionScope==user().toLong())
        return submit(spec,false,token) { result -> result.fold({ reply ->
            if(reply.status=="cancelled")complete(Result.failure(CancellationException(reply.error)))
            else if(reply.status!="success" || reply.result==null)complete(Result.failure(CapabilityUnavailable(reply.error.ifBlank { "截图未生成" })))
            else complete(Result.success(requireNotNull(reply.result)))
        },{ complete(Result.failure(it)) }) }
    }
    fun select(spec: ScreenshotSpec, complete: (Result<ScreenshotReply>) -> Unit): Pair<String,AutoCloseable> {
        val request=submit(spec.copy(mode=ScreenshotMode.SELECT),true,null,complete)
        return request.id to request
    }
    fun cancelSelection(id: String) { requests[id]?.takeIf { it.selectOnly }?.close() }
    private fun submit(spec: ScreenshotSpec, selectOnly: Boolean, token: RunToken?, complete: (Result<ScreenshotReply>) -> Unit): Request {
        if(selectOnly)ScreenshotAction.validateSelection(spec) else ScreenshotAction.validate(spec)
        val request=Request(UUID.randomUUID().toString(),user(),spec,selectOnly,token,complete)
        val first=synchronized(requests) {
            check(!closed.get() && requests.size<32) { "截图请求队列已满" };requests[request.id]=request
            val queue=displayQueues.getOrPut(spec.displayId.toInt()) { java.util.ArrayDeque() }
            queue.addLast(request);queue.peekFirst()===request
        }
        if(first)start(request)
        return request
    }
    private fun start(request: Request) {
        try { presentation.begin(request.id,request.spec.displayId.toInt()) { ready ->
            try { io.execute {
                ready.fold({request.dispatch(request.spec.uiHost==ScreenshotUiHost.APPLICATION && (request.selectOnly || request.spec.mode==ScreenshotMode.SELECT))},
                    {request.finish(Result.failure(it));remove(request)})
            } } catch(t:Throwable) { request.finish(Result.failure(t));remove(request) }
        } } catch(t:Throwable) { request.finish(Result.failure(t));remove(request) }
    }
    private fun remove(request: Request) {
        if(!request.readyToRemove())return
        val next=synchronized(requests) {
            if(!requests.remove(request.id,request))return
            val queue=displayQueues[request.spec.displayId.toInt()] ?: return@synchronized null
            val wasFirst=queue.peekFirst()===request
            queue.remove(request)
            if(queue.isEmpty()) { displayQueues.remove(request.spec.displayId.toInt());null } else if(wasFirst)queue.peekFirst() else null
        }
        request.releaseLegacyBudget()
        if(next!=null)start(next)
        shutdownWhenDrained()
    }
    fun open(id: String): ParcelFileDescriptor {
        val artifact=artifacts[id] ?: error("临时截图已失效")
        check(artifact.userId==user()) { "截图用户身份不匹配" }
        return artifact.host.endpoint.open(id)
    }
    private fun release(id: String) {
        val peer=artifacts[id] ?: return
        if(!peer.releasing.compareAndSet(false,true))return
        try {
            peer.host.endpoint.release(id)
            artifacts.remove(id,peer)
        } catch(t:Throwable) {
            if(!peer.host.endpoint.asBinder().isBinderAlive)artifacts.remove(id,peer)
            else android.util.Log.e("HukoriScreenshot","Artifact release submission failed; owner retained",t)
        } finally { peer.releasing.set(false);shutdownWhenDrained() }
    }
    private inner class Request(val id: String, val selectedUser: Int, val spec: ScreenshotSpec, val selectOnly: Boolean,
        val token: RunToken?, val complete: (Result<ScreenshotReply>) -> Unit) : AutoCloseable {
        val done=AtomicBoolean()
        @Volatile var peer: Host?=null
        private var flight: Flight?=null
        private var preparing=false
        private val ownedTargets=ConcurrentHashMap.newKeySet<com.hewei.hukori.screenshot.ScreenshotCaptureTarget>()
        private val deadline=Runnable { close() }
        private val reservedLegacy=AtomicLong()
        fun releaseLegacyBudget() { legacyBytes.addAndGet(-reservedLegacy.getAndSet(0)) }
        fun readyToRemove()=synchronized(this) { !preparing && flight==null && ownedTargets.isEmpty() }
        private fun releaseTargets() {
            ownedTargets.toTypedArray().forEach { target -> runCatching { target.close();ownedTargets.remove(target) }
                .onFailure { android.util.Log.e("HukoriScreenshot","Capture target cleanup failed; owner retained",it) } }
        }
        private inner class Flight(val host: Host, val selection: Boolean) {
            val received=AtomicBoolean()
            var reply: Result<ScreenshotReply>?=null
            var exited=false
            var advanced=false
            fun result(value: Result<ScreenshotReply>) {
                synchronized(this) { reply=value }
                val selected=value.getOrNull()
                if(!(selection && !selectOnly && selected?.status=="selected" && selected.rectangle!=null))finish(value)
                advance()
            }
            fun retired() { synchronized(this) { exited=true };advance() }
            fun advance() {
                val value=synchronized(this@Request) {
                    if(preparing)return
                    synchronized(this) {
                        if(advanced || !exited || reply==null)return
                        advanced=true;requireNotNull(reply)
                    }.also { if(flight===this)flight=null }
                }
                val selected=value.getOrNull()
                if(!done.get() && selection && !selectOnly && selected?.status=="selected" && selected.rectangle!=null)
                    dispatch(false,selected.rectangle)
                else remove(this@Request)
            }
        }
        fun dispatch(app: Boolean, rectangle: ScreenshotRect? = null) {
            var submitted: Flight?=null
            var sent=false
            var target:com.hewei.hukori.screenshot.ScreenshotCaptureTarget?=null
            val stopped=synchronized(this) { if(done.get())true else { preparing=true;false } }
            if(stopped) { remove(this);return }
            try {
                if(done.get())return
                check(selectedUser==user()) { "截图用户已切换" };token?.check()
                ui.checkReady()
                val local=!app && rectangle==null && (selectOnly || spec.mode==ScreenshotMode.SELECT)
                val next=if(local)localHost else (if(app)application else system).get()
                    ?: throw CapabilityUnavailable(if(app)"应弦普通框选宿主未连接" else "SystemUI 取图后端未连接")
                val select=selectOnly || app || local
                var effective=if(rectangle==null)spec else spec.copy(mode=ScreenshotMode.RECTANGLE,left=rectangle.left.toString(),top=rectangle.top.toString(),right=rectangle.right.toString(),bottom=rectangle.bottom.toString())
                if(!select)check(next.state.captureAvailable) { next.state.error.ifBlank { "截图后端不可用" } }
                if(!select) {
                    effective=next.state.capabilities.resolveProtectedContent(effective)
                    next.state.capabilities.validate(effective)
                    ui.handler.postDelayed(deadline,10000)
                    if(effective.uidMode==ScreenshotUidMode.APPLICATION) {
                        val host=userContexts.forUser(selectedUser)
                        @Suppress("DEPRECATION") val info=host.packageManager.getApplicationInfo(effective.application,0)
                        effective=effective.copy(uid=info.uid.toString())
                    }
                }
                if(select || effective.mode==ScreenshotMode.SELECT) {
                    val rows=if(app)Wire.json.decodeFromString<ScreenshotHostState>(next.endpoint.state).levels
                        else windows.state(RuntimeWindowQuery(RuntimeWindowPurpose.SCREENSHOT_SELECTION,spec.displayId.toInt())).levels
                    val level=rows.firstOrNull { it.type==spec.windowType }
                    check(level?.available==true) { level?.reason ?: "框选窗口类型不可用" }
                }
                if(!select) {
                    target=platform?.target(effective,next.state.capabilities) ?: com.hewei.hukori.screenshot.ScreenshotCaptureTarget(
                        this@SystemScreenshotBridge.displayToken(spec.displayId.toInt()))
                    ownedTargets.add(requireNotNull(target))
                    if(next.state.capabilities.legacyGraphicBuffer) {
                        val source=requireNotNull(target)
                        val rect=ScreenshotAction.rectangle(effective,source.sourceWidth,source.sourceHeight)
                        val size=ScreenshotAction.outputSize(effective,rect)
                        val cost=size.first.toLong()*size.second*8
                        synchronized(legacyBytes) {
                            check(legacyBytes.get()+cost<=legacyBudget) { "旧版截图在途缓冲超过内存预算" }
                            legacyBytes.addAndGet(cost);reservedLegacy.set(cost)
                        }
                        val captured=legacy.capture(source,rect,effective)
                        ownedTargets.add(captured)
                        source.close();ownedTargets.remove(source);target=captured
                    }
                    if(done.get())return
                }
                val displayToken=target?.token
                val outgoing=ScreenshotRequest(id,selectedUser,generation,effective,select)
                val payload=if(local)"" else Wire.json.encodeToString(outgoing)
                val phase=Flight(next,select)
                synchronized(this) {
                    if(done.get())return
                    peer=next;flight=phase;submitted=phase
                }
                fun notifyRetired(requestId:String) {
                    if(requestId!=id)return
                    try { io.execute { phase.retired() } } catch(_:RejectedExecutionException) { phase.retired() }
                }
                fun receive(requestId:String,payload:String,memory:HukoriScreenshotThumbnail?=null,width:Int=0,height:Int=0) {
                    try { DialogCaller.enforceUid(next.uid) } catch(t:Throwable) { closePreviewMemory(memory);throw t }
                    if(requestId!=id || !phase.received.compareAndSet(false,true)) { closePreviewMemory(memory);return }
                    // Admission happens before enqueueing: many displays cannot queue unbounded FDs
                    // or decode buffers. Missing/invalid/over-budget preview never changes save status.
                    val allocation=if(memory!=null)runCatching {
                        val bytes=com.hewei.hukori.screenshot.ScreenshotPreviewTransport.bytes(width,height)
                        com.hewei.hukori.screenshot.ScreenshotPreviewTransport.requireSize(memory,bytes)
                        previewBudget.acquire(bytes)
                    }.getOrNull() else null
                    val received=if(allocation!=null)memory else null
                    if(received==null)closePreviewMemory(memory)
                    try { io.execute {
                        var thumbnail:com.hewei.hukori.screenshot.ManagedBitmap?=null
                        var transferred=false
                        try {
                            val reply=try {
                                if(done.get() || peer!==next || selectedUser!=user())throw CancellationException("截图请求已失效")
                                require(payload.toByteArray().size<=ScreenshotAction.MAX_PAYLOAD_BYTES) { "截图返回数据过大" }
                                DictionaryValues.checkJsonDepth(payload,10)
                                Wire.json.decodeFromString<ScreenshotReply>(payload).also { value ->
                                    if(value.result?.uriLifetime==ScreenshotUriLifetime.EXECUTION || value.result?.temporary==true) {
                                        artifacts[id]=Artifact(next,selectedUser)
                                        try { requireNotNull(token).ownUntilExecutionEnds(AutoCloseable { release(id) }) }
                                        catch(t:Throwable) { release(id);throw t }
                                    }
                                }
                            } catch(t:Throwable) {
                                runCatching { next.endpoint.release(id) };phase.result(Result.failure(t));return@execute
                            }
                            phase.result(Result.success(reply))
                            // The result is now committed. Feedback failure cannot revoke its artifact
                            // or produce a second (failed) completion and retry a saved capture.
                            if(!app && reply.status=="success" && reply.result!=null && !closed.get() && selectedUser==user()) {
                                if(received!=null)thumbnail=runCatching { com.hewei.hukori.screenshot.ScreenshotPreviewTransport.unpack(received,width,height) }.getOrNull()
                                try { presentation.present(outgoing,thumbnail,allocation,reply.result);thumbnail=null;transferred=true }
                                catch(t:Throwable) { android.util.Log.e("HukoriScreenshot","Saved image feedback unavailable",t) }
                            }
                        } finally {
                            thumbnail?.close();closePreviewMemory(received)
                            if(!transferred)allocation?.close()
                        }
                    } } catch(t:Throwable) {
                        closePreviewMemory(received);allocation?.close();runCatching { next.endpoint.release(id) };phase.result(Result.failure(t))
                    }
                }
                if(local) {
                    presentation.select(outgoing,{ reply ->
                        if(phase.received.compareAndSet(false,true))try { io.execute { phase.result(Result.success(reply)) } }
                        catch(t:RejectedExecutionException) { phase.result(Result.failure(t)) }
                    },{notifyRetired(id)})
                } else if(app) { sent=true;next.endpoint.capture(id,payload,displayToken,object:IHukoriScreenshotResult.Stub() {
                    override fun complete(requestId:String,payload:String)=receive(requestId,payload)
                    override fun retired(requestId:String) { DialogCaller.enforceUid(next.uid);notifyRetired(requestId) }
                }) } else {
                    val callback=object:IHukoriScreenshotCaptureResult.Stub() {
                    override fun complete(requestId:String,payload:String,thumbnail:HukoriScreenshotThumbnail?,width:Int,height:Int)=receive(requestId,payload,thumbnail,width,height)
                    override fun retired(requestId:String) { DialogCaller.enforceUid(next.uid);notifyRetired(requestId) }
                    }
                    sent=true
                    if(next.state.headlessVersion>=2)next.endpoint.captureConfigured(id,payload,requireNotNull(target).bundle(),callback)
                    else next.endpoint.captureHeadless(id,payload,displayToken,callback)
                    // Once delivered, the backend owns capture and index deadlines separately.
                    ui.handler.removeCallbacks(deadline)
                }
                if(done.get())runCatching { next.endpoint.cancel(id) }
            } catch(t:Throwable) {
                if(t is com.hewei.hukori.screenshot.ScreenshotCaptureTarget.AcquisitionException)ownedTargets.add(t.owned)
                finish(Result.failure(t))
                val phase=submitted
                if(phase==null) { /* finally releases preparation-owned handles before retirement. */ }
                else {
                    phase.result(Result.failure(t))
                    runCatching { phase.host.endpoint.cancel(id) }
                    if(!sent || phase.host.local || !phase.host.endpoint.asBinder().isBinderAlive)phase.retired()
                    // A live remote endpoint may have accepted the request. Wait for its exit, never retry.
                }
            } finally {
                releaseTargets()
                synchronized(this) { preparing=false }
                submitted?.advance()
                if(done.get() && synchronized(this) { flight==null })remove(this)
            }
        }
        fun disconnected(host: Host) {
            val phase=synchronized(this) { flight?.takeIf { it.host===host } } ?: return
            phase.result(Result.failure(CancellationException("截图宿主已退出")));phase.retired()
        }
        fun finish(reply: Result<ScreenshotReply>) {
            ui.handler.removeCallbacks(deadline)
            if(done.compareAndSet(false,true))runCatching { complete(reply) }
        }
        override fun close() {
            ui.handler.removeCallbacks(deadline)
            if(done.get()) {
                if(synchronized(this) { !preparing }) { releaseTargets();remove(this) }
                return
            }
            val phase=synchronized(this) {
                if(!done.compareAndSet(false,true))return
                flight
            }
            try {
                runCatching { phase?.host?.endpoint?.cancel(id) };release(id)
                complete(Result.failure(CancellationException("截图已取消")))
            } finally { if(phase==null && synchronized(this) { !preparing })remove(this) }
        }
    }
    fun awaitClosed(timeoutMillis: Long): Boolean = closed.get() && io.awaitTermination(timeoutMillis.coerceAtLeast(0), TimeUnit.MILLISECONDS) && isIdle()
    private fun shutdownWhenDrained() {
        if(closed.get() && presentationClosed.get() && requests.isEmpty() && artifacts.isEmpty())io.shutdown()
    }
    override fun close() {
        if(closed.compareAndSet(false,true)) {
            presentation.whenClosed { presentationClosed.set(true);shutdownWhenDrained() }
        }
        requests.values.toTypedArray().forEach { it.close() }
        artifacts.keys.toTypedArray().forEach(::release)
        application.getAndSet(null)?.let(::retire)
        presentation.close();system.getAndSet(null)?.let(::retire)
        shutdownWhenDrained()
    }
}
