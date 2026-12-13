package com.hewei.hukori.network

import android.content.Context
import android.os.*
import com.hewei.hukori.ipc.*
import com.hewei.hukori.model.*
import java.io.Closeable
import java.util.concurrent.*
import java.util.concurrent.atomic.*

/** Reused by the app-UID :network service and the existing SystemUI peer. */
class HukoriNetworkEndpoint(private val context:Context,private val identity:HukoriNetworkIdentity,private val enforce:()->Unit,
                            private val changed:()->Unit={}):IHukoriNetworkHost.Stub(),Closeable {
    private val closing=AtomicBoolean(); private val retired=AtomicBoolean(); private val slots=Semaphore(32)
    private val closeFailure=AtomicReference<Throwable?>()
    private val admissionLock=Any()
    private var admissionPaused=false
    private val libraryStarted=AtomicBoolean()
    private val failedInitialization=ConcurrentLinkedQueue<Closeable>()
    /** OkHttp's shared TaskRunner / HTTP2 readers have no public unloading barrier.
     * Owned request workers can close normally, but their exit cannot certify module unloading. */
    val blocksHotReload:Boolean get()=libraryStarted.get()
    fun prepareReload():Boolean=synchronized(admissionLock) {
        if(closing.get() || libraryStarted.get() || jobs.isNotEmpty() || actionOwners.isNotEmpty())false
        else { admissionPaused=true;true }
    }
    fun cancelReload()=synchronized(admissionLock) { if(!closing.get())admissionPaused=false }
    private val io=ThreadPoolExecutor(4,4,30,TimeUnit.SECONDS,ArrayBlockingQueue(64),{ work -> Thread(work,"hukori-network-io").apply { isDaemon=true; uncaughtExceptionHandler=Thread.UncaughtExceptionHandler { _,error -> closeFailure.compareAndSet(null,error); close() } } }).apply { allowCoreThreadTimeOut(true) }
    private val timers=ScheduledThreadPoolExecutor(1) { work -> Thread(work,"hukori-network-deadline").apply { isDaemon=true } }.apply { removeOnCancelPolicy=true; setKeepAliveTime(30,TimeUnit.SECONDS); allowCoreThreadTimeOut(true) }
    private val jobs=ConcurrentHashMap<String,Job>()
    private inner class ActionOwner(val session: String, val uid: Int, val binder: IBinder, val cookies: HukoriCookieSessions) : Closeable {
        val death = IBinder.DeathRecipient { close() }
        override fun close() {
            if (actionOwners.remove(session, this)) {
                runCatching { binder.unlinkToDeath(death, 0) }
                cookies.endAction(session)
            }
        }
    }
    private val actionOwners = ConcurrentHashMap<String, ActionOwner>()
    private fun ownAction(session: String, uid: Int, binder: IBinder, cookies: HukoriCookieSessions) {
        actionOwners[session]?.let { require(it.uid == uid); return }
        val owner = ActionOwner(session, uid, binder, cookies)
        binder.linkToDeath(owner.death, 0)
        val existing = actionOwners.putIfAbsent(session, owner)
        if (existing != null) { binder.unlinkToDeath(owner.death, 0); require(existing.uid == uid) }
        // A death racing publication cannot leave an owner with no usable origin.
        if (!binder.isBinderAlive) { owner.close(); throw DeadObjectException() }
    }
    private val resources=lazy {
        check(closeFailure.get()==null) { "旧网络资源尚未确认清理" }
        val store=HukoriNetworkPrivateStore(context)
        try { Resources(store,HukoriStorageBackend(context,identity,store)) }
        catch(error:Throwable) {
            runCatching { store.close() }.onFailure { failedInitialization.add(store);closeFailure.compareAndSet(null,it);error.addSuppressed(it) }
            throw error
        }
    }
    private val transportResources=lazy {
        check(closeFailure.get()==null) { "旧网络资源尚未确认清理" }
        val store=resources.value.store
        libraryStarted.set(true) // Set before even a partial OkHttp initialization can escape.
        okhttp3.OkHttp.initialize(context)
        val initialized=ArrayList<Closeable>()
        try {
            val environment=HukoriAndroidNetworkEnvironment(context,identity,changed).also { initialized.add(it) }
            val sessions=HukoriCookieSessions(store).also { initialized.add(it) }
            val clients=HukoriHttpClients(environment,sessions).also { initialized.add(it) }
            val http=HukoriHttpTransport(clients).also { initialized.add(it) }
            Transport(environment,sessions,clients,http,HukoriDownloadEngine(http,io,timers))
        } catch(t:Throwable) {
            // No requests can use these unpublished resources. The store is borrowed, not owned.
            initialized.asReversed().forEach { resource -> runCatching { resource.close() }.onFailure {
                failedInitialization.add(resource);closeFailure.compareAndSet(null,it);t.addSuppressed(it)
            } }
            throw t
        }
    }
    private data class Resources(val store:HukoriNetworkPrivateStore,val storage:HukoriStorageBackend)
    private data class Transport(val environment:HukoriAndroidNetworkEnvironment,val sessions:HukoriCookieSessions,val clients:HukoriHttpClients,val http:HukoriHttpTransport,val downloads:HukoriDownloadEngine)
    private inner class Job(val id:String,val callback:IHukoriNetworkCallback,val descriptor:ParcelFileDescriptor?):Closeable {
        val cancelled=AtomicBoolean(); val finished=AtomicBoolean(); val handle=AtomicReference<Closeable?>(); val pipe=AtomicReference<ParcelFileDescriptor?>()
        val death=IBinder.DeathRecipient { close() }
        fun set(value:Closeable) { handle.set(value); if(cancelled.get())value.close() }
        fun reply(kind:String,payload:String="",file:ParcelFileDescriptor?=null,large:Boolean=false) {
            try { if(large)HukoriNetworkIpc.large(callback,id,kind,payload,pipe) { cancelled.get() }else HukoriNetworkIpc.event(callback,id,kind,payload,file) }
            finally { finish() }
        }
        fun error(t:Throwable) { try { runCatching { HukoriNetworkIpc.event(callback,id,"error",Wire.json.encodeToString(networkError(t))) } } finally { finish() } }
        fun finish() {
            if(!finished.compareAndSet(false,true))return
            runCatching { descriptor?.close() }; runCatching { callback.asBinder().unlinkToDeath(death,0) }
            jobs.remove(id,this); slots.release(); retireIfEmpty()
        }
        override fun close() { if(cancelled.compareAndSet(false,true)) { runCatching { handle.get()?.close() }; runCatching { pipe.getAndSet(null)?.close() } } }
    }
    override fun getVersion()=HukoriNetworkIpc.VERSION
    override fun invoke(requestId:String,operation:String,payload:String,file:ParcelFileDescriptor?,callback:IHukoriNetworkCallback) {
        enforce()
        val caller=Binder.getCallingUid()
        val descriptor=HukoriNetworkIpc.receive(file)
        val job=synchronized(admissionLock) {
            if(requestId.length !in 1..128 || payload.toByteArray().size>HukoriNetworkActions.MAX_CONFIG_BYTES || closing.get() || admissionPaused || !slots.tryAcquire()) null
            else Job(requestId,callback,descriptor).also {
                if(jobs.putIfAbsent(requestId,it)!=null) { descriptor?.close(); slots.release(); throw IllegalArgumentException("网络请求 ID 重复") }
            }
        }
        if(job==null) {
            descriptor?.close(); HukoriNetworkIpc.event(callback,requestId,"error",Wire.json.encodeToString(HukoriNetworkError("BUSY","网络请求无效、已关闭或达到并发上限"))); return
        }
        try {
            callback.asBinder().linkToDeath(job.death,0)
            io.execute {
                try {
                    if(job.cancelled.get())throw CancellationException()
                    DictionaryValues.checkJsonDepth(payload,24)
                    when(operation) {
                        "HTTP" -> {
                            val r=transportResources.value
                            val request=Wire.json.decodeFromString<HukoriHttpInvocation>(payload); require(request.session.length in 1..128)
                            require(request.spec.network.identity==identity)
                            if(request.spec.cookies.mode==HukoriCookieMode.ACTION)ownAction(request.session,caller,callback.asBinder(),r.sessions)
                            job.set(r.http.execute(request.spec,request.session) { response ->
                                if(request.spec.cookies.mode==HukoriCookieMode.ACTION && !actionOwners.containsKey(request.session))r.sessions.endAction(request.session)
                                try { io.execute { try { job.reply("http",try { HukoriNetworkIpc.encode(response) } catch(e:HukoriNetworkException) {
                                    if(e.code!="RESULT_TOO_LARGE")throw e
                                    HukoriNetworkIpc.encode(response.copy(body=null,json=kotlinx.serialization.json.JsonNull,extractions=emptyMap(),
                                        success=false,state=HukoriHttpState.FAILED,error=networkError(e)))
                                },large=true) } catch(t:Throwable) { job.error(t) } } }
                                catch(t:Throwable) { job.error(t) }
                            })
                        }
                        "END_SESSION" -> {
                            val session=Wire.json.decodeFromString<String>(payload)
                            actionOwners[session]?.let { require(it.uid==caller); it.close() }
                            if(transportResources.isInitialized())transportResources.value.sessions.endAction(session)
                            job.reply("done")
                        }
                        "OPEN" -> {
                            val request=Wire.json.decodeFromString<HukoriStorageOpen>(payload)
                            val opened=resources.value.storage.open(request.taskId,request.spec)
                            opened.descriptor.use { job.reply(if(opened.lease.published)"saved" else "opened",Wire.json.encodeToString(opened.lease),it) }
                        }
                        "COMMIT" -> job.reply("saved",Wire.json.encodeToString(resources.value.storage.commit(Wire.json.decodeFromString(payload)) { job.cancelled.get() }))
                        "ABORT" -> { resources.value.storage.abort(Wire.json.decodeFromString(payload)); job.reply("done") }
                        "TRANSFER" -> {
                            val r=transportResources.value
                            val request=Wire.json.decodeFromString<HukoriTransferInvocation>(payload)
                            require(request.spec.request.network.identity==identity)
                            val target=HukoriDescriptorTarget(requireNotNull(descriptor))
                            job.set(r.downloads.transfer(request.spec,request.taskId,request.checkpoint,target,{ progress ->
                                if(!job.cancelled.get())HukoriNetworkIpc.event(callback,requestId,"progress",Wire.json.encodeToString(progress))
                            },{ outcome ->
                                runCatching { r.sessions.endAction("download:${request.taskId}") }
                                outcome.fold({ job.reply("transferred",Wire.json.encodeToString(it)) },job::error)
                            }))
                        }
                        else -> throw IllegalArgumentException("未知网络后端操作")
                    }
                } catch(t:Throwable) {
                    val failure=if(operation in setOf("OPEN","COMMIT","ABORT") && t !is HukoriNetworkException && t !is CancellationException && t !is SecurityException)
                        HukoriNetworkException(if(t is java.nio.file.AccessDeniedException)"DIRECTORY_PERMISSION" else "STORAGE_IO","保存后端无法完成操作（${t.javaClass.simpleName.take(64)}）") else t
                    job.error(failure)
                }
            }
        } catch(t:Throwable) { job.error(t) }
    }
    override fun cancel(requestId:String) { enforce(); jobs[requestId]?.close() }
    val busy:Boolean get()=jobs.isNotEmpty() || actionOwners.isNotEmpty() || closing.get() && (!io.isTerminated || !timers.isTerminated || closeFailure.get()!=null)
    private fun retireIfEmpty() {
        if(!closing.get() || jobs.isNotEmpty() || !retired.compareAndSet(false,true))return
        try { io.execute {
            fun closeShared() {
                val cleanup=ArrayList<()->Unit>()
                cleanup.add { actionOwners.values.toList().forEach { it.close() } }
                if(transportResources.isInitialized())transportResources.value.let { r ->
                    cleanup.add { r.sessions.close() };cleanup.add { r.environment.close() }
                }
                if(resources.isInitialized())cleanup.add { resources.value.store.close() }
                cleanup.forEach { action -> runCatching(action).onFailure { closeFailure.compareAndSet(null,it) } }
                timers.shutdown();io.shutdown()
            }
            // Saving under SystemUI alone never initializes the network library or registers a
            // network callback; its storage owner can therefore retire without a library barrier.
            if(!transportResources.isInitialized()) { closeShared();return@execute }
            val r=transportResources.value
            runCatching { r.http.close() }.onFailure { closeFailure.compareAndSet(null,it) }
            runCatching { r.clients.close() }.onFailure { closeFailure.compareAndSet(null,it) }
            // This is the OWNED dispatcher barrier, not a claim that OkHttp's global tasks exit.
            r.clients.terminated.whenComplete { _,error ->
                try { io.execute {
                    if(error!=null)closeFailure.compareAndSet(null,error)
                    closeShared()
                } } catch(t:Throwable) { closeFailure.compareAndSet(null,t) }
            }
        } } catch(t:Throwable) { closeFailure.compareAndSet(null,t) }
    }
    override fun close() {
        val owned=synchronized(admissionLock) { if(!closing.compareAndSet(false,true))return; jobs.values.toList() }
        owned.forEach { runCatching { it.close() } }; retireIfEmpty()
    }
    fun awaitClosed(timeoutMs:Long):Boolean {
        val until=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        return listOf(io,timers).all { it.awaitTermination((until-System.nanoTime()).coerceAtLeast(0),TimeUnit.NANOSECONDS) } && closeFailure.get()==null
    }
}
