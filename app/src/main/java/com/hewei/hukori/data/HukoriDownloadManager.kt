package com.hewei.hukori.data

import android.content.*
import android.os.*
import com.hewei.hukori.ipc.*
import com.hewei.hukori.model.*
import com.hewei.hukori.network.*
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.Closeable
import java.util.UUID
import java.util.concurrent.*
import java.util.concurrent.atomic.*

internal data class HukoriDownloadListing(val tasks: List<HukoriDownloadTaskSnapshot> = emptyList(), val loading: Boolean = true,
                                        val connected: Boolean = false, val error: String = "", val pending: Set<String> = emptySet())

/** A page-lifetime Binder subscription. No refresh timer and no polling of task state. */
internal class HukoriDownloadManager(private val context: Context) {
    val state = MutableStateFlow(HukoriDownloadListing())
    private val lock = Any()
    private var current: Session? = null
    private var owners = 0
    private val retiring=ConcurrentHashMap.newKeySet<Session>()
    fun observe(): Closeable {
        val start=synchronized(lock) { owners++;if(current==null)Session().also { current=it }else null }
        start?.start()
        val closed=AtomicBoolean()
        return Closeable { if(closed.compareAndSet(false,true)) {
            val previous=synchronized(lock) { if(--owners==0)current.also { current=null }else null }
            previous?.close()
        } }
    }
    fun reconnect() {
        val pair=synchronized(lock) { if(owners>0) { val previous=current;val next=Session();current=next;previous to next }else null }
        pair?.first?.close();pair?.second?.start()
    }
    fun command(task:String,operation:HukoriDownloadOperation) { synchronized(lock) { current }?.command(task,operation) }
    private inner class Session : Closeable {
        private val closed = AtomicBoolean()
        private val cleanup=AtomicBoolean()
        private val cleanupFailure=AtomicReference<Throwable?>()
        private val ioExited=AtomicBoolean();private val timersExited=AtomicBoolean()
        private fun retiredIfEmpty() { if(ioExited.get() && timersExited.get() && calls.isEmpty() && cleanupFailure.get()==null)retiring.remove(this) }
        private val io = object:ThreadPoolExecutor(1,1,30,TimeUnit.SECONDS,ArrayBlockingQueue(128),
            { work -> Thread(work,"hukori-download-view").apply { isDaemon=true } }) {
            override fun afterExecute(work:Runnable,error:Throwable?) { super.afterExecute(work,error);if(closed.get())cleanupOwned() }
            override fun terminated() { ioExited.set(true);retiredIfEmpty() }
        }.apply { allowCoreThreadTimeOut(true) }
        private val timers=object:ScheduledThreadPoolExecutor(1,{ work -> Thread(work,"hukori-download-view-deadline").apply { isDaemon=true } }) {
            override fun terminated() { timersExited.set(true);retiredIfEmpty() }
        }.apply { removeOnCancelPolicy=true }
        private val files = ConcurrentHashMap.newKeySet<ParcelFileDescriptor>()
        private val calls = ConcurrentHashMap<String, Closeable>()
        @Volatile private var host: IHukoriNetworkHost? = null
        @Volatile private var observer = ""
        private var bound = false
        private var revision = 0L
        private var timeout: ScheduledFuture<*>? = null
        private val removed = HashSet<String>()
        private val values = LinkedHashMap<String, HukoriDownloadTaskSnapshot>()
        private var listed = false
        private fun emit(transform: (HukoriDownloadListing) -> HukoriDownloadListing) = synchronized(lock) {
            if (current === this && !closed.get()) state.value = transform(state.value)
        }
        private fun enqueue(discard: () -> Unit = {}, work: () -> Unit) {
            try { io.execute { if (closed.get()) discard() else try { work() } catch (_: Throwable) { fail("下载管理连接失败，请重新连接") } } }
            catch (_: RejectedExecutionException) { discard(); fail("下载管理事件超过预算，请重新连接") }
        }
        private fun fail(message: String) { emit { it.copy(loading = false, connected = false, error = message, pending = emptySet()) } }
        private val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) = enqueue {
                timeout?.cancel(false); timeout = null
                val next = IHukoriNetworkHost.Stub.asInterface(binder)
                check(next.version == HukoriNetworkIpc.VERSION)
                val previous=host;val previousId=observer
                if(previousId.isNotBlank())runCatching { previous?.cancel(previousId) }
                host = next; observer = UUID.randomUUID().toString(); val id = observer; val epoch = ++revision
                values.clear(); removed.clear(); listed = false
                emit { it.copy(loading = true, connected = true, error = "") }
                next.invoke(id, "OBSERVE", "", null, object : IHukoriNetworkCallback.Stub() {
                    override fun event(requestId: String, kind: String, payload: String, descriptor: ParcelFileDescriptor?) {
                        val uid = Binder.getCallingUid()
                        val file=try { HukoriNetworkIpc.receive(descriptor) }catch(_:Exception) { fail("无法接收下载列表");return }
                        if (uid != Process.myUid() || requestId != id || closed.get() || payload.toByteArray().size>HukoriNetworkIpc.SMALL_BYTES) { file?.close(); return }
                        file?.let(files::add)
                        enqueue({ file?.let { files.remove(it);runCatching { it.close() } } }) {
                            try {
                                if (epoch != revision) return@enqueue
                                val text = if (file == null) payload else HukoriNetworkIpc.read(file)
                                DictionaryValues.checkJsonDepth(text,32)
                                when (kind) {
                                    "list" -> {
                                        val initial = Wire.json.decodeFromString<List<HukoriDownloadTaskSnapshot>>(text)
                                        require(initial.size <= 1024)
                                        initial.forEach(::merge); listed = true
                                    }
                                    "snapshot" -> merge(Wire.json.decodeFromString(text))
                                    "removed" -> { val id=Wire.json.decodeFromString<String>(text);removed.add(id);values.remove(id) }
                                    "error" -> { val error = Wire.json.decodeFromString<HukoriNetworkError>(text); fail(error.message); return@enqueue }
                                }
                                emit { it.copy(tasks = values.values.sortedByDescending { row -> row.createdAt }, loading = !listed, connected = true, error = "") }
                            } finally { file?.let { files.remove(it); runCatching { it.close() } } }
                        }
                    }
                })
                if(closed.get())runCatching { next.cancel(id) }
            }
            override fun onServiceDisconnected(name: ComponentName) = enqueue { revision++; host = null; fail("网络进程已断开；等待系统重新连接或手动重连") }
            override fun onBindingDied(name: ComponentName) { fail("下载管理连接已失效，请重新连接") }
            override fun onNullBinding(name: ComponentName) { fail("应用网络服务没有提供可用连接") }
        }
        private fun merge(value: HukoriDownloadTaskSnapshot) {
            if(value.id in removed)return
            val previous = values[value.id]
            if (previous == null || value.revision >= previous.revision) values[value.id] = value
        }
        fun start() {
            emit { it.copy(loading = true, error = "", pending = emptySet()) }
            enqueue {
                if (!closed.get()) {
                    try {
                        bound = context.bindService(Intent(context, HukoriNetworkService::class.java), connection, Context.BIND_AUTO_CREATE)
                        if (!bound) fail("无法绑定应用网络服务")
                        else timeout = timers.schedule({ fail("连接网络服务超时，请手动重连") }, 15, TimeUnit.SECONDS)
                    } catch (_: Throwable) { fail("无法连接应用网络服务") }
                }
            }
        }
        fun command(task: String, operation: HukoriDownloadOperation) = enqueue {
            val target = host ?: return@enqueue
            if (task in state.value.pending) return@enqueue
            val id = UUID.randomUUID().toString()
            emit { it.copy(pending = it.pending + task, error = "") }
            val ended = AtomicBoolean()
            val handle = HukoriNetworkPeerClient(io, Process.myUid()).call(target, id, "USER_DOWNLOAD",
                Wire.json.encodeToString(HukoriDownloadSpec(operation = operation, taskId = task))) { result ->
                ended.set(true); calls.remove(id);retiredIfEmpty()
                enqueue({ result.getOrNull()?.close() }) { result.fold({ reply -> reply.use { if(operation==HukoriDownloadOperation.FORGET) { removed.add(task);values.remove(task) }else merge(Wire.json.decodeFromString(it.payload)); emit { state -> state.copy(tasks = values.values.sortedByDescending { row -> row.createdAt }, pending = state.pending - task) } } },
                    { error -> emit { it.copy(error = (error as? HukoriNetworkException)?.message ?: "操作结果未确认，请重新连接查看任务", pending = it.pending - task) } }) }
            }
            if (!ended.get()) { calls[id] = handle; if (ended.get()) calls.remove(id) }
        }
        private fun cleanupOwned() {
            if(!cleanup.compareAndSet(false,true))return
            calls.values.toList().forEach { runCatching { it.close() }.onFailure { error -> cleanupFailure.compareAndSet(null,error) } }
            // Only the page subscription is removed; no download task is cancelled on navigation.
            if(observer.isNotBlank())runCatching { host?.cancel(observer) }.onFailure { error ->
                if(error !is DeadObjectException)cleanupFailure.compareAndSet(null,error)
            }
            if(bound)runCatching { context.unbindService(connection);bound=false }.onFailure { error -> cleanupFailure.compareAndSet(null,error) }
            host=null;values.clear();removed.clear()
        }
        override fun close() {
            if(!closed.compareAndSet(false,true))return
            retiring.add(this)
            timeout?.cancel(false);timers.shutdown()
            files.toList().forEach { runCatching { it.close() } };files.clear()
            // Reserved cleanup is also run by afterExecute if a full queue rejects this wakeup.
            runCatching { io.execute { cleanupOwned() } }
            io.shutdown()
        }
    }
}
