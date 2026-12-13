package com.hewei.hukori.data

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.*
import com.hewei.hukori.ipc.*
import com.hewei.hukori.model.*
import com.hewei.hukori.network.*
import java.io.Closeable
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean

/** Bound app-UID transport. Automatic rules never attempt to start a foreground service. */
class HukoriNetworkService : Service() {
    private lateinit var owner: HukoriNetworkProcess.Owner
    override fun onCreate() { super.onCreate(); owner = HukoriNetworkProcess.acquire(this) }
    override fun onBind(intent: Intent): IBinder { owner.clientBound(); return owner.binder }
    override fun onDestroy() { owner.close(); super.onDestroy() }
}

/** Only instantiated in :network; jobs and bound clients share one bounded owner. */
internal class HukoriNetworkProcess private constructor(private val context: Context) {
    private val control = lane(1, 128, "hukori-download-control")
    private val replies = lane(4, 64, "hukori-download-replies")
    private val endpoint = HukoriNetworkEndpoint(context, HukoriNetworkIdentity.APPLICATION, ::enforce) {
        if(resources.isInitialized())submit { it.recover() }
    }
    private val coordinatorUsed=AtomicBoolean()
    private val resources:Lazy<Pair<HukoriNetworkPrivateStore,HukoriDownloadCoordinator>> = lazy {
        val store = HukoriNetworkPrivateStore(context)
        try {
            val coordinator = HukoriDownloadCoordinator(
                store, control, replies, ::peer,
                { row, initiated -> HukoriDownloadJobs.schedule(context, row, initiated) },
                { id -> HukoriDownloadJobs.cancel(context, id) },
                { value -> HukoriDownloadNotifications.publish(context, value) },
                { needed -> HukoriDownloadJobs.watch(context, needed) },
                stoppedAt(),
                { id -> HukoriDownloadJobs.forget(context,id) },
            )
            store to coordinator
        } catch (error: Throwable) { store.close(); throw error }
    }
    private var bindingRecoveryChecked = false // confined to control, separate from JobService bindings
    private var owners = 0
    private var retiring = false
    private val retired = CompletableFuture<Unit>()
    private fun enforce() {
        check(Binder.getCallingUid() == Process.myUid() || Binder.getCallingUid() == Process.SYSTEM_UID) { "网络调用身份无效" }
    }
    private fun stoppedAt(): Long {
        if (Build.VERSION.SDK_INT < 30) return 0
        return runCatching {
            context.getSystemService(ActivityManager::class.java)
                .getHistoricalProcessExitReasons(context.packageName, 0, 32)
                .filter { it.processName == "${context.packageName}:network" &&
                    it.reason in setOf(ApplicationExitInfo.REASON_USER_REQUESTED, ApplicationExitInfo.REASON_USER_STOPPED) }
                .maxOfOrNull { it.timestamp } ?: 0
        }.getOrDefault(0)
    }
    private fun peer(identity: HukoriNetworkIdentity): Pair<IHukoriNetworkHost, Int> {
        if (identity == HukoriNetworkIdentity.APPLICATION) return endpoint to Process.myUid()
        val bundle = context.contentResolver.call(Uri.parse("content://${context.packageName}.bridge"), Protocol.CONNECT, null, null)
        val runtime = IHukoriRuntime.Stub.asInterface(bundle?.getBinder(Protocol.BINDER))
            ?: throw HukoriNetworkException("BACKEND_UNAVAILABLE", "系统运行时未连接")
        if (runtime.protocolVersion < HukoriNetworkActions.MIN_RUNTIME_VERSION)
            throw HukoriNetworkException("BACKEND_UNAVAILABLE", "已加载模块尚不支持网络后端")
        val host = runtime.networkPeer ?: throw HukoriNetworkException("BACKEND_UNAVAILABLE", "当前用户的 SystemUI 网络后端未连接")
        return host to context.packageManager.getApplicationInfo("com.android.systemui", 0).uid
    }
    fun submit(failed: (Throwable) -> Unit = {}, work: (HukoriDownloadCoordinator) -> Unit) {
        try { control.execute { try { work(resources.value.second) } catch (error: Throwable) { runCatching { failed(error) } } } }
        catch (error: RejectedExecutionException) { runCatching { failed(error) } }
    }
    val binder = object : IHukoriNetworkHost.Stub() {
        override fun getVersion() = HukoriNetworkIpc.VERSION
        override fun invoke(id: String, operation: String, payload: String, file: ParcelFileDescriptor?, callback: IHukoriNetworkCallback) {
            enforce()
            require(id.length in 1..128 && payload.toByteArray().size <= HukoriNetworkActions.MAX_CONFIG_BYTES)
            if (operation in setOf("DOWNLOAD", "USER_DOWNLOAD", "OBSERVE")) {
                HukoriNetworkIpc.receive(file)?.close()
                coordinatorUsed.set(true)
                val initiated = operation == "USER_DOWNLOAD"
                check(!initiated || Binder.getCallingUid() == Process.myUid()) { "用户操作只能从应弦界面提交" }
                submit({ error -> replyError(callback, id, error) }) { coordinator ->
                    if (operation == "OBSERVE") coordinator.observe(id, callback)
                    else {
                        DictionaryValues.checkJsonDepth(payload, 24)
                        val spec = Wire.json.decodeFromString<HukoriDownloadSpec>(payload)
                        prepareDirectoryGrant(spec)
                        coordinator.perform(id, spec, callback, initiated)
                    }
                }
            } else endpoint.invoke(id, operation, payload, file, callback)
        }
        override fun cancel(id: String) {
            enforce(); endpoint.cancel(id); if(coordinatorUsed.get())submit { it.cancelRequest(id) }
        }
    }
    private fun prepareDirectoryGrant(spec: HukoriDownloadSpec) {
        if (spec.operation != HukoriDownloadOperation.CREATE || spec.destination.storage != HukoriDownloadStorage.SAF) return
        val uri = Uri.parse(spec.destination.directory)
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        require(context.contentResolver.persistedUriPermissions.any { it.uri == uri && it.isWritePermission && it.isReadPermission }) {
            "所选目录没有已保存的读写授权，请在动作编辑中重新选择并保存指令"
        }
        if (spec.destination.identity == HukoriNetworkIdentity.SYSTEM_UI) {
            // Explicit delegation, not a claim that SystemUI has unrestricted filesystem access.
            context.grantUriPermission("com.android.systemui", uri, flags or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }
    }
    private fun closeOwned() {
        fun retire() {
            endpoint.close()
            if(resources.isInitialized())resources.value.first.close()
            // Only this owned worker waits; callbacks/Binder/main/control never wait on themselves.
            Thread({
                try {
                    check(endpoint.awaitClosed(30_000)) { "网络后端尚未退出" }
                    replies.shutdown(); control.shutdown()
                    check(replies.awaitTermination(30,TimeUnit.SECONDS) && control.awaitTermination(30,TimeUnit.SECONDS)) { "网络任务线程尚未退出" }
                    retired.complete(Unit)
                } catch(error:Throwable) { retired.completeExceptionally(error) }
            },"hukori-network-retire").apply { isDaemon=true }.start()
        }
        try { control.execute {
            try {
                if(resources.isInitialized())resources.value.second.close { try { retire() } catch(error:Throwable) { retired.completeExceptionally(error) } }
                else retire()
            } catch(error:Throwable) { retired.completeExceptionally(error) }
        } } catch(error:Throwable) { retired.completeExceptionally(error) }
    }
    class Owner internal constructor(private val ready: CompletableFuture<HukoriNetworkProcess>) : Closeable {
        private val closed = AtomicBoolean()
        private val incomingRequests = ConcurrentHashMap<String, AtomicBoolean>()
        private val ingress = Semaphore(128)
        fun submit(failed: (Throwable) -> Unit = {}, work: (HukoriDownloadCoordinator) -> Unit) {
            ready.whenComplete { process, error ->
                if (error != null || closed.get()) runCatching { failed(error ?: CancellationException()) }
                else process.submit(failed, work)
            }
        }
        fun clientBound() {
            ready.whenComplete { process, error ->
                if (error == null && !closed.get()) runCatching { process.control.execute {
                    if (!closed.get() && !process.bindingRecoveryChecked) {
                        process.bindingRecoveryChecked = true
                        runCatching {
                            // A real client binding after service reconstruction is a readiness
                            // event. Jobs alone never generate another binding-recovery loop.
                            if (HukoriDownloadJobs.hasRecoveryWatch(process.context))
                                process.resources.value.second.recover()
                        }.onFailure { android.util.Log.w("HukoriNetwork", "Cannot request bound-client download recovery", it) }
                    }
                } }
            }
        }
        val binder = object : IHukoriNetworkHost.Stub() {
            override fun getVersion() = HukoriNetworkIpc.VERSION
            override fun invoke(id: String, operation: String, payload: String, file: ParcelFileDescriptor?, callback: IHukoriNetworkCallback) {
                val uid = Binder.getCallingUid()
                check(uid == Process.myUid() || uid == Process.SYSTEM_UID)
                check(operation != "USER_DOWNLOAD" || uid == Process.myUid())
                require(id.length in 1..128 && payload.toByteArray().size <= HukoriNetworkActions.MAX_CONFIG_BYTES)
                val incoming = HukoriNetworkIpc.receive(file)
                if(closed.get() || !ingress.tryAcquire()) {
                    incoming?.close();replyError(callback,id,HukoriNetworkException("BUSY","网络服务入口已关闭或达到上限"));return
                }
                val cancelled=AtomicBoolean()
                if(incomingRequests.putIfAbsent(id,cancelled)!=null) {
                    ingress.release();incoming?.close();replyError(callback,id,HukoriNetworkException("DUPLICATE_REQUEST","重复的网络请求标识"));return
                }
                fun release() { try { incoming?.close() } finally { incomingRequests.remove(id,cancelled);ingress.release() } }
                ready.whenComplete { process, error ->
                    if (error != null || closed.get() || cancelled.get()) {
                        try { replyError(callback,id,error ?: CancellationException()) } finally { release() }
                    } else try { process.control.execute {
                        try {
                            if(closed.get() || cancelled.get())throw CancellationException()
                            process.binder.invoke(id, operation, payload, incoming, callback)
                        } catch (failure: Throwable) { replyError(callback, id, failure) }
                        finally { release() }
                    } } catch (failure: Throwable) { try { replyError(callback,id,failure) } finally { release() } }
                }
            }
            override fun cancel(id: String) {
                check(Binder.getCallingUid() == Process.myUid() || Binder.getCallingUid() == Process.SYSTEM_UID)
                incomingRequests[id]?.set(true)
                ready.whenComplete { process, error ->
                    if (error == null) runCatching { process.control.execute { process.binder.cancel(id) } }
                }
            }
        }
        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            incomingRequests.values.forEach { it.set(true) }
            ready.whenComplete { process, error -> if (error == null) synchronized(lock) {
                check(process.owners > 0)
                if (--process.owners == 0) { process.retiring = true; process.closeOwned() }
            } }
        }
    }
    companion object {
        private val lock = Any()
        private var current: HukoriNetworkProcess? = null
        fun acquire(context: Context): Owner = Owner(reserve(context.applicationContext))
        private fun reserve(context: Context): CompletableFuture<HukoriNetworkProcess> = synchronized(lock) {
            val existing = current
            if (existing != null && existing.retiring && !existing.retired.isDone)
                return@synchronized existing.retired.thenCompose { reserve(context) }
            if (existing?.retired?.isCompletedExceptionally == true)
                return@synchronized existing.retired.thenApply { existing }
            val next = if (existing == null || existing.retired.isDone)
                HukoriNetworkProcess(context).also { current = it } else existing
            next.owners++
            CompletableFuture.completedFuture(next)
        }
        private fun lane(threads: Int, size: Int, name: String) = ThreadPoolExecutor(
            threads, threads, 30, TimeUnit.SECONDS, ArrayBlockingQueue(size),
            { work -> Thread(work, name).apply { isDaemon = true } },
        ).apply { allowCoreThreadTimeOut(true) }
        private fun replyError(callback: IHukoriNetworkCallback, id: String, error: Throwable) {
            val known = error as? HukoriNetworkException
            val value = HukoriNetworkError(known?.code ?: "NETWORK_SERVICE", known?.message ?: "网络服务无法接受此操作")
            runCatching { HukoriNetworkIpc.event(callback, id, "error", Wire.json.encodeToString(value)) }
        }
    }
}
