package com.hewei.hukori.hook

import android.content.*
import android.os.*
import com.hewei.hukori.ipc.*
import com.hewei.hukori.model.*
import com.hewei.hukori.network.*
import com.hewei.hukori.runtime.*
import java.io.Closeable
import java.util.UUID
import java.util.concurrent.*
import java.util.concurrent.atomic.*

/** Control/results only: system_server never opens a network socket or destination file. */
internal class HukoriSystemNetworkBridge(private val context: Context, private val user: () -> Int) : HukoriNetworkPort, Closeable {
    private val failure = AtomicReference<Throwable?>()
    private fun lane(count: Int, size: Int, name: String) = ThreadPoolExecutor(count, count, 30, TimeUnit.SECONDS,
        ArrayBlockingQueue(size), { work -> Thread(work, name).apply {
            isDaemon = true
            uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, error -> failure.compareAndSet(null, error) }
        } }).apply { allowCoreThreadTimeOut(true) }
    private val commands = lane(1, 256, "hukori-network-control")
    override val control: Executor get() = commands
    private val io = lane(4, 256, "hukori-network-bridge")
    private val deadline = ScheduledThreadPoolExecutor(1) { work -> Thread(work, "hukori-network-bind-deadline").apply { isDaemon = true } }
        .apply { removeOnCancelPolicy = true; setKeepAliveTime(30, TimeUnit.SECONDS); allowCoreThreadTimeOut(true) }
    private data class Endpoint(val host: IHukoriNetworkHost, val uid: Int)
    private data class Peer(val endpoint: Endpoint, val death: IBinder.DeathRecipient)
    private class Session(val owner: Int) {
        val calls = AtomicInteger()
        val ended = AtomicBoolean()
        val cleaning = AtomicBoolean()
        val identities = ConcurrentHashMap.newKeySet<HukoriNetworkIdentity>()
        val endpoints = ConcurrentHashMap<HukoriNetworkIdentity, Endpoint>()
    }
    private val userContexts = HukoriUserContext(context)
    private val peers = ConcurrentHashMap<Int, Peer>()
    private val bindings = ConcurrentHashMap<Int, AppBinding>()
    private val retiringBindings = ConcurrentHashMap.newKeySet<AppBinding>()
    private val requests = ConcurrentHashMap<String, Request>()
    private val sessions = ConcurrentHashMap<String, Session>()
    private val admission = Semaphore(64)
    private val closing = AtomicBoolean()
    private val shutdownStarted = AtomicBoolean()
    private val admissionLock = Any()

    private fun post(failed: (Throwable) -> Unit = { if (!shutdownStarted.get()) failure.compareAndSet(null, it) }, work: () -> Unit) {
        try { commands.execute { try { work() } catch (error: Throwable) { runCatching { failed(error) } } } }
        catch (error: Throwable) { runCatching { failed(error) } }
    }
    private inner class Request(
        val identity: HukoriNetworkIdentity, val operation: String, val payload: String, val owner: Int,
        val session: Session?, val cleanup: Boolean, val complete: (Result<HukoriNetworkReply>) -> Unit,
    ) : Closeable {
        val id = UUID.randomUUID().toString()
        val cancelled = AtomicBoolean()
        val done = AtomicBoolean()
        val sent = AtomicBoolean()
        val handle = AtomicReference<Closeable?>()
        val endpoint = AtomicReference<Endpoint?>()
        fun finish(result: Result<HukoriNetworkReply>) {
            if (!done.compareAndSet(false, true)) { result.getOrNull()?.close(); return }
            requests.remove(id, this)
            if (!cleanup) admission.release()
            session?.calls?.decrementAndGet()
            val value = if (!cleanup && (cancelled.get() || owner != user())) {
                result.getOrNull()?.close(); Result.failure(CancellationException())
            } else result
            try { complete(value) } catch (_: Throwable) { value.getOrNull()?.close() }
            finally { post { drainSessions(); releaseIdle() } }
        }
        override fun close() {
            if (cancelled.compareAndSet(false, true)) {
                runCatching { handle.get()?.close() }
                // A submitted request keeps its owner until the real reply or Binder death.
                if (!sent.get()) finish(Result.failure(CancellationException()))
            }
        }
    }

    /** A bind timeout ends admission, not an in-flight bindService/unbindService call. */
    private inner class AppBinding(val owner: Int) : Closeable {
        val ready = CompletableFuture<Endpoint>()
        private val connected = CompletableFuture<IBinder>()
        private val finished = CompletableFuture<Unit>()
        private val closingBinding = AtomicBoolean()
        private var selected: Context? = null
        private var uid = -1
        private var accepted = false
        private val expiry = AtomicReference<ScheduledFuture<*>?>()
        private val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) { connected.complete(binder) }
            override fun onServiceDisconnected(name: ComponentName) { disconnected("应用网络进程已断开") }
            override fun onBindingDied(name: ComponentName) { disconnected("应用网络连接失效") }
            override fun onNullBinding(name: ComponentName) { disconnected("应用网络服务拒绝连接") }
        }
        fun start() {
            finished.thenCombine(connected) { _, binder -> Endpoint(IHukoriNetworkHost.Stub.asInterface(binder), uid) }
                .whenComplete { endpoint, error ->
                    expiry.getAndSet(null)?.cancel(false)
                    if (error != null) ready.completeExceptionally(error.cause ?: error) else ready.complete(endpoint)
                }
            try {
                expiry.set(deadline.schedule({ disconnected("应用网络服务连接超时") }, 15, TimeUnit.SECONDS))
                io.execute {
                    try {
                        val target = userContexts.forUser(owner); selected = target
                        uid = target.packageManager.getApplicationInfo("com.hewei.hukori", 0).uid
                        accepted = target.bindService(Intent().setComponent(ComponentName("com.hewei.hukori", "com.hewei.hukori.data.HukoriNetworkService")), connection, Context.BIND_AUTO_CREATE)
                        if (!accepted) ready.completeExceptionally(HukoriNetworkException("BACKEND_UNAVAILABLE", "无法连接应弦网络进程"))
                    } catch (error: Throwable) { ready.completeExceptionally(error) }
                    finally { finished.complete(Unit); post { releaseIdle() } }
                }
            } catch (error: Throwable) { finished.complete(Unit); ready.completeExceptionally(error) }
        }
        private fun disconnected(message: String) {
            val error = HukoriNetworkException("BACKEND_UNAVAILABLE", message)
            ready.completeExceptionally(error)
            post {
                // Only unsent waiters fail through ready. Already submitted requests retain
                // their original Binder and wait for a terminal callback/death, even if an
                // old ServiceConnection callback arrives after another bind for this user.
                bindings.remove(owner, this)
                close()
            }
        }
        override fun close() {
            if (!closingBinding.compareAndSet(false, true)) return
            retiringBindings.add(this)
            expiry.getAndSet(null)?.cancel(false)
            ready.completeExceptionally(CancellationException())
            finished.whenComplete { _, _ ->
                try { io.execute {
                    try {
                        if (accepted) requireNotNull(selected).unbindService(connection)
                        retiringBindings.remove(this)
                        post { releaseIdle() }
                    } catch (error: Throwable) { failure.compareAndSet(null, error) }
                } } catch (error: Throwable) { failure.compareAndSet(null, error) }
            }
        }
    }

    fun attach(host: IHukoriNetworkHost, uid: Int) {
        check(!closing.get())
        val owner = uid / 100000
        val died = AtomicBoolean()
        val death = IBinder.DeathRecipient {
            died.set(true)
            peers[owner]?.takeIf { it.endpoint.host.asBinder() == host.asBinder() }?.let { peers.remove(owner, it) }
        }
        host.asBinder().linkToDeath(death, 0)
        val peer = Peer(Endpoint(host, uid), death)
        val previous = try {
            synchronized(admissionLock) {
                check(!closing.get())
                check(!died.get()) { "SystemUI 网络后端已退出" }
                peers.put(owner, peer)
            }
        } catch (error: Throwable) { runCatching { host.asBinder().unlinkToDeath(death, 0) }; throw error }
        previous?.let { runCatching { it.endpoint.host.asBinder().unlinkToDeath(it.death, 0) } }
        if(died.get())peers.remove(owner,peer) else available(uid)
    }
    fun available(uid: Int) {
        if (closing.get()) return
        try { io.execute { runCatching { userContexts.forUser(uid / 100000).sendBroadcast(Intent("com.hewei.hukori.NETWORK_BACKEND_READY").setPackage("com.hewei.hukori")) } } }
        catch (_: RejectedExecutionException) { /* Readiness is an event, not a retry loop. */ }
    }
    fun detach(host: IHukoriNetworkHost, uid: Int) {
        peers[uid / 100000]?.takeIf { it.endpoint.uid == uid && it.endpoint.host.asBinder() == host.asBinder() }?.let {
            if (peers.remove(uid / 100000, it)) runCatching { host.asBinder().unlinkToDeath(it.death, 0) }
        }
    }
    fun peerFor(uid: Int): IHukoriNetworkHost? = peers[uid / 100000]?.endpoint?.host

    override fun request(spec: HukoriHttpRequestSpec, session: String, complete: (HukoriHttpOutcome) -> Unit): Closeable {
        val owner = user()
        val scope = synchronized(admissionLock) {
            if (closing.get() || (!sessions.containsKey(session) && sessions.size >= 64)) null
            else sessions.computeIfAbsent(session) { Session(owner) }.takeIf { it.owner == owner && !it.ended.get() }?.also {
                it.calls.incrementAndGet(); it.identities.add(spec.network.identity)
            }
        }
        if (scope == null) {
            complete(HukoriHttpOutcome(spec.id, state = HukoriHttpState.FAILED, error = HukoriNetworkError("BUSY", "网络会话已关闭或达到上限")))
            return Closeable {}
        }
        return send(spec.network.identity, "HTTP", Wire.json.encodeToString(HukoriHttpInvocation(spec, session)), owner, scope) { result ->
            // Decode and delivery are separate: an observer throwing must never be called twice.
            val outcome = result.fold({ reply -> reply.use {
                runCatching { Wire.json.decodeFromString<HukoriHttpOutcome>(it.payload) }.getOrElse {
                    HukoriHttpOutcome(spec.id, state = HukoriHttpState.FAILED, error = HukoriNetworkError("INVALID_REPLY", "网络后端返回无效响应"))
                }
            } }, { error -> HukoriHttpOutcome(spec.id,
                state = if (error is CancellationException) HukoriHttpState.CANCELLED else HukoriHttpState.FAILED,
                error = HukoriNetworkError((error as? HukoriNetworkException)?.code ?: "BACKEND", (error as? HukoriNetworkException)?.message ?: "网络后端不可用")) })
            complete(outcome)
        }
    }
    override fun download(spec: HukoriDownloadSpec, complete: (Result<HukoriDownloadTaskSnapshot>) -> Unit): Closeable =
        send(HukoriNetworkIdentity.APPLICATION, "DOWNLOAD", Wire.json.encodeToString(spec), user()) { result ->
            complete(result.mapCatching { reply -> reply.use { Wire.json.decodeFromString(it.payload) } })
        }
    override fun endSession(session: String) {
        synchronized(admissionLock) { sessions[session]?.ended?.set(true) }
        post { drainSessions(); releaseIdle() }
    }
    private fun drainSessions() {
        sessions.entries.toList().filter { it.value.ended.get() && it.value.calls.get() == 0 && it.value.cleaning.compareAndSet(false, true) }
            .forEach { (id, scope) ->
                val endpoints = scope.endpoints.entries.toList()
                if (endpoints.isEmpty()) { sessions.remove(id, scope); return@forEach }
                val remaining = AtomicInteger(endpoints.size)
                endpoints.forEach { (identity, endpoint) ->
                    send(identity, "END_SESSION", Wire.json.encodeToString(id), scope.owner, cleanup = true, pinned = endpoint) { result ->
                        result.getOrNull()?.close()
                        val error = result.exceptionOrNull()
                        if (error != null && (error as? HukoriNetworkException)?.code != "BACKEND_DIED") {
                            // Retain the session and failure; do not pretend cleanup succeeded.
                            failure.compareAndSet(null, error)
                        } else if (remaining.decrementAndGet() == 0) sessions.remove(id, scope)
                    }
                }
            }
    }
    private fun send(identity: HukoriNetworkIdentity, operation: String, payload: String, owner: Int,
                     scope: Session? = null, cleanup: Boolean = false, pinned: Endpoint? = null,
                     complete: (Result<HukoriNetworkReply>) -> Unit): Closeable {
        val request = synchronized(admissionLock) {
            if ((!cleanup && closing.get()) || payload.toByteArray().size > HukoriNetworkActions.MAX_CONFIG_BYTES || (!cleanup && !admission.tryAcquire())) null
            else Request(identity, operation, payload, owner, scope, cleanup, complete).also { requests[it.id] = it }
        }
        if (request == null) {
            scope?.calls?.decrementAndGet()
            complete(Result.failure(HukoriNetworkException("BUSY", "网络请求超过准入预算或服务已关闭")))
            post { drainSessions(); releaseIdle() }
            return Closeable {}
        }
        post({ error -> request.finish(Result.failure(error)) }) {
            if (request.done.get()) return@post
            val fixed = pinned ?: scope?.endpoints?.get(identity)
            if (fixed != null) dispatch(request, fixed)
            else if (identity == HukoriNetworkIdentity.SYSTEM_UI) {
                val endpoint = peers[owner]?.endpoint
                if (endpoint == null) request.finish(Result.failure(HukoriNetworkException("BACKEND_UNAVAILABLE", "SystemUI 网络后端未连接，请加载支持网络动作的模块")))
                else dispatch(request, endpoint)
            } else {
                val binding = bindings[owner] ?: AppBinding(owner).also { bindings[owner] = it; it.start() }
                binding.ready.whenComplete { endpoint, error ->
                    if (error != null) request.finish(Result.failure(error.cause ?: error)) else dispatch(request, endpoint)
                }
            }
        }
        return request
    }
    private fun dispatch(request: Request, candidate: Endpoint) {
        if (request.done.get() || !request.sent.compareAndSet(false, true)) return
        val target = request.session?.endpoints?.putIfAbsent(request.identity, candidate) ?: candidate
        request.endpoint.set(target)
        try { io.execute {
            if (request.cancelled.get()) { request.finish(Result.failure(CancellationException())); return@execute }
            val handle = HukoriNetworkPeerClient(io, target.uid).call(target.host, request.id, request.operation, request.payload, complete = request::finish)
            request.handle.set(handle)
            if (request.cancelled.get()) handle.close()
        } } catch (error: Throwable) { request.finish(Result.failure(error)) }
    }
    private fun releaseIdle() {
        bindings.entries.toList().forEach { (owner, binding) ->
            if (requests.values.none { it.owner == owner && it.identity == HukoriNetworkIdentity.APPLICATION } &&
                sessions.values.none { it.owner == owner && HukoriNetworkIdentity.APPLICATION in it.identities }) {
                if (bindings.remove(owner, binding)) binding.close()
            }
        }
        if (closing.get() && requests.isEmpty() && sessions.isEmpty() && bindings.isEmpty() && retiringBindings.isEmpty() && failure.get() == null && shutdownStarted.compareAndSet(false, true)) {
            peers.values.toList().forEach { runCatching { it.endpoint.host.asBinder().unlinkToDeath(it.death, 0) }.onFailure { error -> failure.compareAndSet(null, error) } }
            if (failure.get() == null) { peers.clear(); deadline.shutdown(); io.shutdown(); commands.shutdown() }
        }
    }
    fun reset() {
        requests.values.filterNot { it.cleanup }.forEach(Request::close)
        sessions.keys.toList().forEach(::endSession)
        post { releaseIdle() }
    }
    override fun close() {
        synchronized(admissionLock) { if (!closing.compareAndSet(false, true)) return }
        reset() // END_SESSION is allowed while closing and targets the original user/peer.
    }
    val busy: Boolean get() = requests.isNotEmpty() || sessions.isNotEmpty() || retiringBindings.isNotEmpty() || failure.get() != null ||
        (closing.get() && (!commands.isTerminated || !io.isTerminated || !deadline.isTerminated))
    fun awaitClosed(timeoutMs: Long): Boolean {
        val until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        return listOf(commands, io, deadline).all { it.awaitTermination((until - System.nanoTime()).coerceAtLeast(0), TimeUnit.NANOSECONDS) } && failure.get() == null
    }
}
