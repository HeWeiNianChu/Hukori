package com.hewei.hukori.hook

import android.app.WallpaperManager
import android.content.Context
import android.graphics.Point
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.*
import com.hewei.hukori.ipc.*
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.net.URI
import java.util.UUID
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Prepared original image FD -> per-user serialized service submission -> this operation's
 * completion callback. No bitmap/network work in system_server and no uncertain-write retries. */
internal class SystemWallpaperService(private val context: Context, private val loader: ClassLoader,
    private val user: () -> Int, private val clock: WaitClock) : WallpaperPort, AutoCloseable {
    private val contexts = HukoriUserContext(context)
    private val assets = SystemWallpaperAssets(context,user)
    fun retainImages(ids: Set<String>) = assets.retain(ids)
    fun notificationOwner(value: NotificationPublication, remove: Boolean) {
        val nodes=NotificationSpecs.actions(value.source).mapNotNull { it.node }
        val ids=WallpaperAction.references(listOf(RuleDefinition(actions=nodes)))
        if(ids.isNotEmpty()) assets.notificationOwner(value.handle.user,"notification:${value.handle.key}:${value.token}",if(remove)emptySet()else ids)
    }
    private val threads = java.util.concurrent.CopyOnWriteArrayList<Thread>()
    private val workers = ThreadPoolExecutor(2, 2, 30, TimeUnit.SECONDS, ArrayBlockingQueue(64), { task ->
        threads.removeAll { it.state == Thread.State.TERMINATED }
        Thread(task, "hukori-wallpaper").apply { isDaemon = true; threads += this; uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, _ -> } }
    }).apply { allowCoreThreadTimeOut(true) }
    private val scope = CoroutineScope(SupervisorJob() + workers.asCoroutineDispatcher())
    private val requests = ConcurrentHashMap<String, Operation>()
    private val serial = ConcurrentHashMap<Int, Mutex>()
    private val unresolved = ConcurrentHashMap<Int, Operation>()
    private val closed = AtomicBoolean()
    private val platform by lazy { Platform(loader) }
    private class Operation(val id: String, val user: Int, complete: (Result<Map<String, Any?>>) -> Unit) {
        val complete = java.util.concurrent.atomic.AtomicReference<((Result<Map<String, Any?>>) -> Unit)?>(complete)
        val started = AtomicBoolean()
        val ended = AtomicBoolean()
        val cancelled = AtomicBoolean()
        val committed = CompletableDeferred<Unit>()
        @Volatile var job: Job? = null
        @Volatile var submitted = false
        fun result(value: Result<Map<String, Any?>>) { if (ended.compareAndSet(false, true)) complete.getAndSet(null)?.invoke(value) }
    }
    fun isIdle() = requests.isEmpty() && unresolved.isEmpty()
    override fun set(spec: WallpaperSpec, token: RunToken, complete: (Result<Map<String, Any?>>) -> Unit): AutoCloseable {
        check(!closed.get()); token.check()
        val selected = token.executionScope.toInt(); check(selected == user()) { "壁纸用户作用域已改变" }
        val operation = Operation(UUID.randomUUID().toString(), selected, complete)
        synchronized(requests) { check(!closed.get()); require(requests.size < 16) { "壁纸队列已满" }; requests[operation.id] = operation }
        val job = scope.launch(start = CoroutineStart.LAZY) {
            operation.started.set(true)
            var endpoint: IHukoriWallpaperImages? = null
            var timeout: AutoCloseable? = null
            var completion: HukoriWallpaperCallback? = null
            try {
                timeout = clock.at(clock.elapsedMillis() + 30_000) {
                    operation.result(Result.failure(CapabilityUnavailable("壁纸图片准备超过 30 秒")))
                    operation.cancelled.set(true); operation.job?.cancel()
                }
                val access = platform
                fun active() { token.check(); check(!operation.cancelled.get() && selected == user() && !closed.get()) { "壁纸执行已取消或用户已改变" } }
                active()
                val point = Point()
                requireNotNull(context.getSystemService(DisplayManager::class.java).getDisplay(0)) { "主显示屏不可用" }.getRealSize(point)
                val targetContext = contexts.forUser(selected)
                val identity = Binder.clearCallingIdentity()
                try {
                    val result = targetContext.contentResolver.call(Uri.parse("content://${Wire.AUTHORITY}"), Protocol.WALLPAPER_IMAGES, null, null)
                    endpoint = IHukoriWallpaperImages.Stub.asInterface(requireNotNull(result?.getBinder(Protocol.BINDER)) { "壁纸图片处理服务不可用" })
                } finally { Binder.restoreCallingIdentity(identity) }
                active()
                val descriptor = prepare(requireNotNull(endpoint), operation, spec.image, point.x, point.y)
                timeout?.close(); timeout = null
                descriptor.use { image ->
                    require(image.statSize in 1..WallpaperAction.MAX_BYTES.toLong()) { "壁纸处理返回了无效的文件" }
                    serial.getOrPut(selected) { Mutex() }.withLock {
                        active()
                        check(unresolved[selected] == null) { "上一次壁纸提交结果尚未确认，不能重复提交" }
                        val extras = Bundle()
                        val callback = HukoriWallpaperCallback(access.callback) {
                            operation.committed.complete(Unit)
                            unresolved.remove(selected, operation)
                            synchronized(requests) { if(requests.values.none { it.user == selected }) serial.remove(selected) }
                        }
                        completion = callback
                        timeout = clock.at(clock.elapsedMillis() + 30_000) {
                            operation.result(Result.failure(CapabilityUnavailable("壁纸已提交，但未在 30 秒内收到完成确认；结果未知，未重试")))
                            operation.cancelled.set(true); operation.job?.cancel()
                        }
                        unresolved[selected] = operation
                        operation.submitted = true
                        val output = try { access.open(context.hukoriOpPackageName, selected, spec.target.flags, extras, callback.api) }
                        catch (t: Throwable) { throw CapabilityUnavailable("壁纸提交结果未知：${t.cause?.message ?: t.message}") }
                        requireNotNull(output) { "壁纸服务没有返回写入描述符；提交结果未知" }
                        ParcelFileDescriptor.AutoCloseOutputStream(output).use { sink ->
                            ParcelFileDescriptor.AutoCloseInputStream(ParcelFileDescriptor.dup(image.fileDescriptor)).use { input ->
                                val bytes = ByteArray(32 * 1024); var size = 0L
                                // Once the service has accepted its output FD, finish the bounded
                                // prepared file even on cancellation. Closing a partial image can
                                // corrupt the submission; cancellation never promises rollback.
                                while (true) { val count = input.read(bytes); if (count < 0) break; size += count
                                    require(size <= WallpaperAction.MAX_BYTES) { "处理后的壁纸超过传输预算" }; sink.write(bytes, 0, count) }
                                require(size > 0) { "壁纸图片为空" }
                            }
                        }
                        operation.committed.await()
                        active()
                        val id = extras.getInt(access.idKey, 0)
                        check(id > 0) { "壁纸服务未提供有效 ID" }
                        operation.result(Result.success(mapOf("wallpaperId" to id, "target" to spec.target.name, "stage" to "COMPLETED")))
                    }
                }
            } catch (t: Throwable) { operation.result(Result.failure(t)) }
            finally {
                timeout?.close()
                // A possibly accepted write keeps only its completion path until confirmed.
                // Closing it on timeout would permanently strand the per-user unresolved guard.
                if (!operation.submitted || operation.committed.isCompleted) completion?.close()
                withContext(NonCancellable) { if (!operation.submitted) runCatching { endpoint?.cancel(operation.id) } }
                operation.job = null
                remove(operation)
                if (closed.get() && requests.isEmpty()) workers.shutdown()
            }
        }
        operation.job = job
        job.invokeOnCompletion { error ->
            if(!operation.started.get()) {
                operation.result(Result.failure(error ?: java.util.concurrent.CancellationException("壁纸动作未开始")))
                operation.job=null;remove(operation)
                if(closed.get() && requests.isEmpty())workers.shutdown()
            }
        }
        if (operation.cancelled.get()) job.cancel() else job.start()
        return AutoCloseable {
            operation.cancelled.set(true)
            operation.result(Result.failure(java.util.concurrent.CancellationException(if (operation.submitted) "壁纸动作已取消；已提交效果不回滚，结果仍待服务确认" else "壁纸动作已取消")))
            operation.job?.cancel()
        }
    }
    private suspend fun prepare(endpoint: IHukoriWallpaperImages, operation: Operation, source: String, width: Int, height: Int): ParcelFileDescriptor =
        suspendCancellableCoroutine { continuation ->
            val pending = java.util.concurrent.atomic.AtomicReference(continuation)
            val linked = AtomicBoolean()
            val binder = endpoint.asBinder()
            lateinit var death: IBinder.DeathRecipient
            fun detach() { if(linked.compareAndSet(true,false))runCatching { binder.unlinkToDeath(death,0) } }
            fun fail(error: Throwable) { pending.getAndSet(null)?.resumeWithException(error);detach() }
            death = IBinder.DeathRecipient { fail(CapabilityUnavailable("壁纸图片处理进程已退出")) }
            val appUid=contexts.forUser(operation.user).packageManager.getApplicationInfo("com.hewei.hukori",0).uid
            val callback = object : IHukoriWallpaperImageResult.Stub() {
                override fun complete(image: ParcelFileDescriptor?, error: String) {
                    if(Binder.getCallingUid()!=appUid) { image?.close();return }
                    val target=pending.getAndSet(null)
                    detach()
                    if(target==null) { image?.close();return }
                    if (image == null || error.isNotEmpty()) { image?.close(); target.resumeWithException(CapabilityUnavailable(error.ifBlank { "壁纸处理没有返回图片" })) }
                    else target.resume(image, onCancellation = { _, value, _ -> value.close() })
                }
            }
            continuation.invokeOnCancellation { pending.set(null);detach() }
            try {
                binder.linkToDeath(death,0);linked.set(true)
                if(pending.get()==null) { detach();return@suspendCancellableCoroutine }
                val input = if(WallpaperAction.isAsset(source)) assets.duplicate(WallpaperAction.assetId(source),operation.user)
                else if (source.startsWith('/') || source.startsWith("file://")) {
                    val path = if (source.startsWith("file://")) URI(source).path else source
                    runCatching { ParcelFileDescriptor.open(File(path), ParcelFileDescriptor.MODE_READ_ONLY) }.getOrNull()
                } else null
                input.use { endpoint.prepare(operation.id, source, it, width, height, callback) }
            } catch (t: Throwable) { fail(t) }
        }
    private fun remove(operation: Operation) = synchronized(requests) {
        requests.remove(operation.id,operation)
        if(requests.values.none { it.user==operation.user } && unresolved[operation.user]==null)serial.remove(operation.user)
    }
    fun reset() { requests.values.forEach { it.cancelled.set(true); it.result(Result.failure(java.util.concurrent.CancellationException("壁纸用户作用域已退出"))); it.job?.cancel() } }
    override fun close() { synchronized(requests) { closed.set(true) }; assets.close();reset(); if (requests.isEmpty()) workers.shutdown() }
    fun awaitClosed(timeoutMs: Long): Boolean {
        val end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        if (!workers.awaitTermination(timeoutMs, TimeUnit.MILLISECONDS)) return false
        threads.forEach { if (it.isAlive) TimeUnit.NANOSECONDS.timedJoin(it, (end - System.nanoTime()).coerceAtLeast(0)) }
        return requests.isEmpty() && unresolved.isEmpty() && assets.isReleased() && threads.none { it.isAlive }
    }
    private class Platform(loader: ClassLoader) {
        val callback = HukoriWallpaperCallback.Contract(loader)
        private val type = loader.loadClass("android.app.IWallpaperManager")
        private val service = loader.loadClass("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, "wallpaper").let { value ->
            val binder=value as? IBinder ?: throw CapabilityUnavailable("壁纸服务不可用")
            binder.queryLocalInterface("android.app.IWallpaperManager") ?: run {
                val stub = loader.loadClass("android.app.IWallpaperManager\$Stub")
                val asInterface = stub.getMethod("asInterface", IBinder::class.java)
                check(java.lang.reflect.Modifier.isStatic(asInterface.modifiers) && asInterface.returnType == type && stub.classLoader === type.classLoader)
                requireNotNull(asInterface.invoke(null, binder)) { "壁纸远程服务代理不可用" }
            }
        }
        private val int = Int::class.javaPrimitiveType!!
        private val bool = Boolean::class.javaPrimitiveType!!
        private val modern = try { type.getMethod("setWallpaper", String::class.java, String::class.java, IntArray::class.java, List::class.java, bool, Bundle::class.java, int, callback.type, int) }
            catch (_: NoSuchMethodException) { null }
        private val method = modern ?: type.getMethod("setWallpaper", String::class.java, String::class.java, Rect::class.java, bool, Bundle::class.java, int, callback.type, int)
        // Intentional Hook/framework contract lookup; existing preparation failure/optional handling stays active.
        @android.annotation.SuppressLint("SoonBlockedPrivateApi")
        val idKey = WallpaperManager::class.java.getDeclaredField("EXTRA_NEW_WALLPAPER_ID").apply { isAccessible = true }.get(null) as String
        init { check(method.returnType == ParcelFileDescriptor::class.java && type.isInstance(service) && type.classLoader === WallpaperManager::class.java.classLoader) }
        fun open(packageName: String, user: Int, flags: Int, extras: Bundle, callback: Any): ParcelFileDescriptor? {
            val identity = Binder.clearCallingIdentity()
            try {
                val args = if (modern != null) arrayOf(null, packageName, null, null, true, extras, flags, callback, user)
                    else arrayOf(null, packageName, null, true, extras, flags, callback, user)
                return method.invoke(service, *args) as? ParcelFileDescriptor
            } finally { Binder.restoreCallingIdentity(identity) }
        }
    }
}
