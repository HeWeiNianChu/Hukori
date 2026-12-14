package com.hewei.hukori.hook

import android.app.AppOpsManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Binder
import android.os.IBinder
import android.os.Looper
import android.os.Process
import com.hewei.hukori.ipc.*
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*
import com.hewei.hukori.screenshot.CaptureBackend
import com.hewei.hukori.screentools.HukoriScreenToolHost
import com.hewei.hukori.screentools.HukoriToolWorkerBinding
import kotlinx.coroutines.*
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Two window identities share one renderer, while native algorithms remain in the app worker. */
internal class SystemScreenToolBridge(
    private val context: Context,
    private val loader: ClassLoader,
    private val user: () -> Int,
    private val windows: HukoriWindowFactory,
    private val ui: HukoriRuntimeUi,
    private val screen: ScreenContentEngine,
    private val input: InputRuntime,
    private val platform: () -> ScreenshotPlatformAccess,
    private val checkScope: (RunToken) -> Unit,
    private val report: (Throwable) -> Unit,
    private val appearance: () -> AppearancePreferences = { AppearancePreferences() },
) : ScreenToolPort, AutoCloseable {
    private val lock = Any()
    private val entries = LinkedHashMap<String, Entry>()
    private val closed = AtomicBoolean()
    private val exited = CompletableFuture<Unit>()
    private val io = object : ThreadPoolExecutor(4, 4, 30, TimeUnit.SECONDS, ArrayBlockingQueue(64),
        { work -> ui.worker("hukori-screen-tools", work) }) {
        override fun terminated() { exited.complete(Unit) }
    }.apply { allowCoreThreadTimeOut(true) }
    private val dispatcher = io.asCoroutineDispatcher()
    private val uiDispatcher = ui.handler.asCoroutineDispatcher("Hukori tool bridge")
    private val job = SupervisorJob()
    private val scope = CoroutineScope(job + uiDispatcher + CoroutineExceptionHandler { _, error -> report(error) })
    private val users = HukoriUserContext(context)
    private val backend by lazy { CaptureBackend.prepare(loader, io) }
    private val local: HukoriScreenToolHost = HukoriScreenToolHost(ui.handler, io, windows, user, { request ->
        val app = application(request.userId, WORKER)
        HukoriToolWorkerBinding(app.uid, app.component,
            { connection -> app.context.bindService(Intent().setComponent(app.component), connection, Context.BIND_AUTO_CREATE) },
            app.context::unbindService)
    }, { require(Binder.getCallingUid() == Process.SYSTEM_UID) }, report, ::changed, appearance)

    private data class Application(val context: Context, val uid: Int, val component: ComponentName)

    /** Exact package, signing identity, user and service contract before any bind. */
    @Suppress("DEPRECATION")
    private fun application(selectedUser: Int, service: String): Application {
        val scoped = users.forUser(selectedUser)
        val pm = scoped.packageManager
        val info = pm.getPackageInfo(PACKAGE, PackageManager.GET_SIGNATURES)
        val app = requireNotNull(info.applicationInfo)
        require(app.enabled && app.uid / 100000 == selectedUser && app.uid % 100000 >= 10000) { "应弦应用身份不可用" }
        val expected = com.hewei.hukori.hook.xposed.BuildConfig.MANAGER_CERT
        require(expected.isNotEmpty() && info.signatures.orEmpty().any { certificate ->
            MessageDigest.getInstance("SHA-256").digest(certificate.toByteArray()).joinToString("") { "%02x".format(it) } == expected
        }) { "应弦应用签名不匹配" }
        val component = ComponentName(PACKAGE, service)
        val declared = pm.getServiceInfo(component, 0)
        require(declared.enabled && declared.exported && declared.applicationInfo.uid == app.uid &&
            declared.permission == Protocol.CONNECT_PERMISSION && declared.packageName == PACKAGE && declared.name == service) {
            "应弦屏幕工具服务契约不匹配"
        }
        return Application(scoped, app.uid, component)
    }

    fun windowState(query: RuntimeWindowQuery): RuntimeWindowState {
        val identity = Binder.clearCallingIdentity()
        try {
            val ready = runCatching {
                check(!closed.get()); ui.checkReady()
                val app = application(user(), HOST)
                val mode = context.getSystemService(AppOpsManager::class.java)
                    .checkOpNoThrow(AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW, app.uid, PACKAGE)
                check(mode == AppOpsManager.MODE_ALLOWED || mode == AppOpsManager.MODE_DEFAULT &&
                    app.context.packageManager.checkPermission(android.Manifest.permission.SYSTEM_ALERT_WINDOW, PACKAGE) == PackageManager.PERMISSION_GRANTED) {
                    "请授予应弦悬浮窗权限"
                }
            }
            val state = windows.state(query, ready.isSuccess)
            val error = ready.exceptionOrNull()
            return if (error == null || !query.application) state else state.copy(levels = state.levels.map { row ->
                if (row.type == 2038) row.copy(available = false, reason = error.message.orEmpty()) else row
            })
        } finally { Binder.restoreCallingIdentity(identity) }
    }

    override fun open(kind: ScreenToolKind, spec: ScreenToolSpec, lifetime: RunToken,
                      complete: (Result<Map<String, Any?>>) -> Unit, retired: () -> Unit): AutoCloseable {
        ScreenToolActions.validate(spec); lifetime.check(); checkScope(lifetime); ui.checkReady()
        val request = ScreenToolRequest(UUID.randomUUID().toString(), user(), kind, spec)
        val entry = Entry(request, lifetime, complete, retired)
        synchronized(lock) {
            check(!closed.get() && entries.size < ScreenToolWorkerProtocol.MAX_SESSIONS) { "屏幕工具会话已达到预算或宿主正在退出" }
            entries[request.id] = entry
        }
        entry.begin()
        return entry
    }

    private fun post(block: () -> Unit) {
        if (!ui.handler.post { try { block() } catch (error: Throwable) { report(error) } })
            report(IllegalStateException("屏幕工具窗口线程不可用，未退出资源仍由桥接持有"))
    }
    private fun changed() = post {
        if (closed.get() && synchronized(lock) { entries.isEmpty() } && local.isRetired) {
            job.complete()
            if (job.isCompleted) io.shutdown()
        }
    }
    fun isIdle(): Boolean = synchronized(lock) { entries.isEmpty() } && local.isIdle && io.activeCount == 0 && io.queue.isEmpty()
    fun reset() { synchronized(lock) { entries.values.toList() }.forEach { it.close() } }
    override fun close() { closed.set(true); reset(); local.close(); changed() }
    fun awaitClosed(timeoutMs: Long): Boolean {
        if (Looper.myLooper() === ui.handler.looper) return false
        return try { exited.get(timeoutMs.coerceAtLeast(0), TimeUnit.MILLISECONDS); true }
        catch (_: java.util.concurrent.TimeoutException) { false }
    }

    private inner class Entry(
        val request: ScreenToolRequest,
        private val lifetime: RunToken,
        private val complete: (Result<Map<String, Any?>>) -> Unit,
        private val retired: () -> Unit,
    ) : AutoCloseable {
        private val cancelled = AtomicBoolean()
        private val completed = AtomicBoolean()
        private val connected = CompletableDeferred<IHukoriScreenToolHost>()
        private val events = Channel<Pair<String, String>>(8)
        private var reader: Job? = null
        private var starting: Job? = null
        private var cancelling: Job? = null
        private var cleaning: Job? = null
        private var cleanAttempted = false
        private var cleanDone = false
        private var removed = false
        private var startEntered = false
        private var remoteRetired = false
        private var deathLinked = false
        private var bindAttempted = false
        private var binding: Application? = null
        private var endpoint: IHukoriScreenToolHost? = null
        @Volatile private var expectedUid = -1
        private var access: SystemScreenToolPlatform? = null
        private var platformCloseRequested = false
        private val deadline = Runnable { fail(java.util.concurrent.TimeoutException("连接屏幕工具窗口超时")) }
        private val death = IBinder.DeathRecipient { post { peerDied() } }
        private val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, service: IBinder) = post {
                if (removed || cancelled.get() || connected.isCompleted) return@post
                if (name != binding?.component) fail(SecurityException("屏幕工具服务组件不匹配"))
                else connected.complete(IHukoriScreenToolHost.Stub.asInterface(service))
            }
            override fun onServiceDisconnected(name: ComponentName) = post { disconnected() }
            override fun onBindingDied(name: ComponentName) = post { disconnected() }
            override fun onNullBinding(name: ComponentName) = post { fail(CapabilityUnavailable("应弦屏幕工具窗口服务未就绪")) }
        }
        private val callback = object : IHukoriScreenToolSessionResult.Stub() {
            override fun event(id: String, phase: String, payload: String) {
                require(expectedUid >= 0 && Binder.getCallingUid() == expectedUid && id == request.id) { "屏幕工具窗口回调身份不匹配" }
                require(phase in setOf("SHOWN", "FINISHED", "FAILED", "RETIRED"))
                require(payload.length <= ScreenToolWorkerProtocol.MAX_PAYLOAD_BYTES)
                if (!events.trySend(phase to payload).isSuccess) post {
                    if (!removed && !remoteRetired) fail(IllegalStateException("屏幕工具窗口结果超过队列预算"))
                }
            }
        }
        private fun startReader() {
            if (reader?.isCompleted == false) return
            reader = scope.launch(dispatcher, start = CoroutineStart.LAZY) {
                for ((phase, payload) in events) {
                    ScreenToolWorkerProtocol.validatePayload(payload)
                    val json = Wire.json.parseToJsonElement(payload) as? JsonObject ?: error("屏幕工具返回值需要对象")
                    val values = json.mapValues { CapabilityRules.plain(it.value) }
                    withContext(uiDispatcher) { received(phase, values) }
                }
            }.also { value ->
                value.invokeOnCompletion { error -> post { if (error != null) fail(error); advance() } }
                value.start()
            }
        }
        private fun checkLive() {
            lifetime.check(); checkScope(lifetime)
            check(!cancelled.get() && !closed.get() && request.userId == user()) { "屏幕工具会话已结束或用户已切换" }
        }
        fun begin() = post {
            startReader()
            check(ui.handler.postDelayed(deadline, 15_000))
            starting = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    checkLive()
                    val applicationHost = request.spec.host == ScreenToolHost.APPLICATION
                    val next = if (applicationHost) {
                        val app = withContext(dispatcher) { identified { application(request.userId, HOST) } }
                        binding = app; expectedUid = app.uid
                        checkLive()
                        // Even a false/throwing bind may have installed a ServiceDispatcher.
                        bindAttempted = true
                        val bound = withContext(dispatcher) { identified {
                            app.context.bindService(Intent().setComponent(app.component), connection, Context.BIND_AUTO_CREATE)
                        } }
                        check(bound) { "无法连接应弦屏幕工具窗口服务" }
                        connected.await()
                    } else { expectedUid = Process.SYSTEM_UID; local }
                    endpoint = next
                    withContext(dispatcher) { identified {
                        next.asBinder().linkToDeath(death, 0); deathLinked = true
                        require(next.version == ScreenToolWorkerProtocol.VERSION) { "屏幕工具窗口协议不匹配" }
                    } }
                    checkLive()
                    val owned = SystemScreenToolPlatform(context, loader, request, expectedUid, lifetime, ::checkLive,
                        screen, input, platform, { backend }, io, report, { post(::advance) }).also { access = it }
                    withContext(dispatcher) { identified {
                        checkLive()
                        startEntered = true
                        next.start(Wire.json.encodeToString(request), owned, callback)
                    } }
                } catch (error: Throwable) { fail(error) }
            }.also { value -> value.invokeOnCompletion { post(::advance) }; value.start() }
        }
        private fun received(phase: String, values: Map<String, Any?>) {
            if (removed || remoteRetired) return
            require(values["sessionId"] == request.id)
            when (phase) {
                "SHOWN" -> {
                    ui.handler.removeCallbacks(deadline)
                    if (!cancelled.get() && request.spec.completion == ScreenToolCompletion.SHOWN) finish(Result.success(values))
                }
                "FINISHED" -> finish(Result.success(values))
                "FAILED" -> fail(CapabilityUnavailable(values["message"]?.toString().orEmpty().ifBlank { "屏幕工具窗口失败" }))
                "RETIRED" -> {
                    remoteRetired = true
                    if (!completed.get()) finish(Result.failure(CapabilityUnavailable("屏幕工具窗口退出前没有返回结果")))
                    events.close()
                    releasePlatform()
                }
            }
            advance()
        }
        private fun finish(value: Result<Map<String, Any?>>) {
            if (!completed.compareAndSet(false, true)) return
            try { complete(value) } catch (error: Throwable) { report(error); requestClose(false) }
        }
        private fun fail(error: Throwable) {
            report(error)
            finish(Result.failure(error)); requestClose(false)
        }
        private fun disconnected() {
            if (removed) return
            if (endpoint?.asBinder()?.isBinderAlive == false) peerDied()
            else fail(CapabilityUnavailable("屏幕工具窗口服务连接失效"))
        }
        private fun peerDied() {
            // Only actual Binder death proves that the remote window owner has exited.
            if (removed || endpoint?.asBinder()?.isBinderAlive != false) return
            remoteRetired = true; events.close()
            fail(CapabilityUnavailable("屏幕工具窗口进程已退出"))
            advance()
        }
        override fun close() = requestClose(true)
        private fun requestClose(retry: Boolean) {
            cancelled.set(true); lifetime.cancelled = true
            post {
                if (removed) return@post
                ui.handler.removeCallbacks(deadline)
                connected.completeExceptionally(CancellationException("屏幕工具会话已取消"))
                finish(Result.failure(CancellationException("屏幕工具会话已取消")))
                if (retry && reader?.isCancelled == true && !remoteRetired) startReader()
                if (retry && cleaning?.isCompleted == true && !cleanDone) cleanAttempted = false
                releasePlatform(retry)
                if (retry || cancelling == null) sendCancel()
                advance()
            }
        }
        private fun releasePlatform(retry: Boolean = false) {
            if (platformCloseRequested && !retry) return
            platformCloseRequested = true
            try { access?.close() } catch (error: Throwable) { report(error) }
        }
        private fun sendCancel() {
            if (!cancelled.get() || !startEntered || remoteRetired || starting?.isCompleted != true || cancelling?.isCompleted == false) return
            val target = endpoint ?: return
            cancelling = scope.launch(dispatcher, start = CoroutineStart.LAZY) {
                identified { target.cancel(request.id, callback) }
            }.also { value ->
                value.invokeOnCompletion { error -> post {
                    if (error != null) {
                        report(error)
                        if (!target.asBinder().isBinderAlive) peerDied()
                    }
                    advance()
                } }
                value.start()
            }
        }
        private fun advance() {
            check(Looper.myLooper() === ui.handler.looper)
            if (removed || starting?.isCompleted != true) return
            if (!startEntered) { remoteRetired = true; events.close(); releasePlatform() }
            // Send once after the real start call returns. A transport failure is retained
            // for an explicit close; completion callbacks never repeatedly send cancel.
            if (cancelled.get() && cancelling == null) sendCancel()
            if (!remoteRetired || access?.isRetired == false || cancelling?.isCompleted == false || reader?.isCompleted != true) return
            if (!cleanAttempted) {
                cleanAttempted = true
                cleaning = scope.launch(dispatcher, start = CoroutineStart.LAZY) {
                    identified {
                        var failure: Throwable? = null
                        fun release(block: () -> Unit) { try { block() } catch (error: Throwable) {
                            if (failure == null) failure = error else failure!!.addSuppressed(error)
                        } }
                        release {
                            if (deathLinked) {
                                try { endpoint?.asBinder()?.unlinkToDeath(death, 0) } catch (_: NoSuchElementException) { }
                                deathLinked = false
                            }
                        }
                        release {
                            if (bindAttempted) {
                                try { requireNotNull(binding).context.unbindService(connection) }
                                catch (_: IllegalArgumentException) { /* No ServiceDispatcher was retained. */ }
                                bindAttempted = false
                            }
                        }
                        failure?.let { throw it }
                        cleanDone = true
                    }
                }.also { value -> value.invokeOnCompletion { error -> post { if (error != null) report(error); advance() } }; value.start() }
            }
            if (!cleanDone || cleaning?.isCompleted != true) return
            removed = true
            ui.handler.removeCallbacks(deadline)
            access = null; endpoint = null; binding = null
            synchronized(lock) { entries.remove(request.id, this) }
            try { retired() } catch (error: Throwable) { report(error) }
            changed()
        }
    }
    private inline fun <T> identified(block: () -> T): T {
        val identity = Binder.clearCallingIdentity()
        try { return block() } finally { Binder.restoreCallingIdentity(identity) }
    }
    companion object {
        private const val PACKAGE = "com.hewei.hukori"
        private const val HOST = "com.hewei.hukori.data.ScreenToolHostService"
        private const val WORKER = "com.hewei.hukori.screentools.worker.HukoriScreenToolWorkerService"
    }
}
