package com.hewei.hukori.runtime

import android.content.*
import android.os.*
import com.hewei.hukori.model.*
import kotlinx.serialization.json.*
import java.util.UUID
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean

/** Round upward: a millisecond Handler deadline must not fire before its nanosecond budget. */
internal fun textDeadlineDelayMillis(deadlineNanos: Long, nowNanos: Long = System.nanoTime()): Long {
    val remaining = (deadlineNanos - nowNanos).coerceAtLeast(0)
    return if (remaining == 0L) 0L else (remaining - 1) / 1_000_000 + 1
}

/** Bounded sequential isolated workers, reused briefly; cancellation never kills another request. */
internal class TextWorkerClient(private val context: Context) : AutoCloseable {
    private val main = Handler(Looper.getMainLooper())
    private val active = ConcurrentHashMap<String, Request>()
    private val channels = ConcurrentHashMap<String, Channel>()
    private val closed = AtomicBoolean()
    private val capacity = if (Build.VERSION.SDK_INT >= 29) 4 else 1
    private val admitWaiting = Runnable { active.values.toList().filter { it.waiting }.forEach { it.start() } }
    private val drained = CompletableFuture<Unit>()
    val idle get() = active.isEmpty() && channels.values.none { it.retiring }
    fun execute(user: Int, plan: SystemControlPlan, token: RunToken): PendingAction {
        val raw = JsonObject(plan.values.mapValues { JsonPrimitive(it.value) }).toString()
        return executeRaw(user, plan.provider, raw, token)
    }
    /** Encoding happens on the caller's worker, before the main-thread service handshake. */
    fun executeRaw(user: Int, provider: String, raw: String, token: RunToken): PendingAction {
        token.check()
        require(raw.toByteArray(Charsets.UTF_8).size <= InputTargetMatchProtocol.MAX_WIRE_BYTES) { "正则请求超出传输上限" }
        val request = Request(user, provider, raw, token)
        synchronized(active) {
            check(!closed.get()) { "文本执行器已关闭" }
            require(active.size < capacity) { "并发正则请求过多" }
            active[request.id] = request
        }
        main.post { request.start() }
        return PendingAction(request.result) { main.post { request.cancel(CancellationException("正则执行已取消")) } }
    }
    private inner class Request(val user: Int, val provider: String, private var raw: String?, val token: RunToken) {
        val id = UUID.randomUUID().toString()
        val result = CompletableFuture<Any?>()
        var cancellation: AutoCloseable? = null
        var channel: Channel? = null
        var cancelled: Throwable? = null
        var failure: Throwable? = null
        var value: Any? = null
        var hasResult = false
        var sent = false
        var finished = false
        var waiting = false
        var started = false
        val timeout = Runnable { cancel(DeadlineExceeded()) }
        fun start() {
            if (finished) return
            try {
                token.check(); check(!closed.get()) { "文本执行器已关闭" }
                if (!started) {
                    started = true
                    cancellation = token.onCancellation { main.post { cancel(CancellationException("正则执行已取消")) } }
                    if (token.deadlineNanos != Long.MAX_VALUE) main.postDelayed(timeout,
                        textDeadlineDelayMillis(token.deadlineNanos))
                }
                val selected = channels.values.firstOrNull { it.user == user && it.current == null && !it.retiring }
                    ?: if (channels.size < capacity) Channel(user).also { channels[it.id] = it } else null
                if (selected == null) {
                    // Retiring processes still consume capacity. Resume from actual disconnect,
                    // including when switching users; never grow a second unbounded pool.
                    waiting = true
                    channels.values.firstOrNull { it.current == null && !it.retiring }?.retire()
                    return
                }
                waiting = false; channel = selected; selected.current = this; main.removeCallbacks(selected.expire)
                selected.start()
            } catch (error: Throwable) { finish(error) }
        }
        fun send(remote: Messenger) {
            if (finished || cancelled != null) return
            token.check()
            // Treat a transport failure as possibly delivered until this channel actually dies.
            sent = true
            remote.send(Message.obtain().apply { what = 1; replyTo = channel!!.reply; data = Bundle().apply {
                putString("owner", channel!!.id); putString("id", id); putString("provider", provider)
                putString("configuration", requireNotNull(raw)); putLong("deadlineNanos", token.deadlineNanos)
            } })
        }
        fun cancel(error: Throwable) {
            if (finished) return
            cancelled = cancelled ?: error
            result.completeExceptionally(cancelled!!)
            val selected = channel
            if (selected == null || !sent) { finish(cancelled); selected?.retire(); return }
            selected.retire() // Keeps request ownership until binder death.
        }
        fun finish(error: Throwable?) {
            if (finished) return
            finished = true; waiting = false; main.removeCallbacks(timeout); cancellation?.close(); cancellation = null
            val completedValue = value
            value = null; raw = null; active.remove(id)
            channel?.let { selected ->
                if (selected.current === this) selected.current = null
                if (closed.get()) selected.retire()
                else if (!selected.retiring) main.postDelayed(selected.expire, 30_000)
            }
            channel = null
            if (error == null) result.complete(completedValue) else result.completeExceptionally(error)
            checkDrained()
        }
    }
    private inner class Channel(val user: Int) : ServiceConnection {
        val id = UUID.randomUUID().toString().replace('-', '_')
        var current: Request? = null
        @Volatile var retiring = false
        var scoped: Context? = null
        var remote: Messenger? = null
        var bound = false
        var helloSent = false
        var owned = false
        var death: IBinder.DeathRecipient? = null
        // A request may have no evaluation deadline; binding/owner acquisition must still finish.
        // On uncertain delivery retirement remains visible until real endpoint death.
        val startupTimeout = Runnable {
            current?.cancel(CapabilityUnavailable("正则隔离服务连接超时"))
            retire()
        }
        val expire = Runnable { if (current == null) retire() }
        val reply = Messenger(Handler(Looper.getMainLooper()) { message ->
            val request = current
            if (message.what == 5 && channels[id] === this) {
                main.removeCallbacks(startupTimeout)
                if (message.data.getBoolean("rejected")) {
                    request?.finish(CapabilityUnavailable("正则隔离服务已由其他执行器占用")); disconnect()
                } else {
                    owned = true
                    try { if (retiring) sendControl(4) else request?.send(requireNotNull(remote)) }
                    catch (error: Throwable) { request?.cancel(error); retire() }
                }
            } else if (request != null && message.data.getString("id") == request.id) try {
                if (message.data.getBoolean("rejected")) {
                    request.finish(CapabilityUnavailable(message.data.getString("error") ?: "正则请求未执行"))
                    disconnect() // This binding never acquired ownership of an API 26 shared service.
                } else if (message.what == 3) {
                    check(request.hasResult) { "隔离进程未返回结果" }
                    request.finish(request.cancelled ?: request.failure)
                } else if (!retiring) {
                    val error = message.data.getString("error")
                    request.failure = error?.let(::IllegalStateException)
                    if (error == null) request.value = CapabilityRules.plain(Wire.json.parseToJsonElement(requireNotNull(message.data.getString("result"))))
                    request.hasResult = true
                    sendControl(3, request.id)
                }
            } catch (error: Throwable) { request.cancel(error) }
            true
        })
        fun start() {
            remote?.let { if (owned) try { current?.send(it) } catch (error: Throwable) { current?.cancel(error) }; return }
            if (bound) return
            main.postDelayed(startupTimeout, 10_000)
            try {
                val selected = if (user < 0 || user == Process.myUid() / 100000) context else
                    Context::class.java.getDeclaredMethod("createContextAsUser", UserHandle::class.java, Int::class.javaPrimitiveType)
                        .apply { isAccessible = true }.invoke(context, UserHandle.getUserHandleForUid(user * 100000), 0) as Context
                scoped = selected
                val pkg = if (context.packageName == "android") "com.hewei.hukori" else context.packageName
                val intent = Intent().setComponent(ComponentName(pkg, HukoriTextWorkerService::class.java.name))
                bound = if (Build.VERSION.SDK_INT >= 29) selected.bindIsolatedService(intent, Context.BIND_AUTO_CREATE,
                    "hukori_$id", java.util.concurrent.Executor { main.post(it) }, this)
                else selected.bindService(intent, this, Context.BIND_AUTO_CREATE)
                check(bound) { "无法连接正则隔离服务" }
            } catch (error: Throwable) { current?.finish(error); disconnect() }
        }
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            if (channels[id] !== this) return
            try {
                remote = Messenger(binder)
                val listener = IBinder.DeathRecipient { main.post { died() } }
                death = listener; binder.linkToDeath(listener, 0)
                // Acquire a sole owner before sending work, so even a failed work transaction
                // can be retired without affecting another API26 client's shared service.
                helloSent = true
                sendControl(5)
                if (retiring) sendControl(4)
            } catch (error: Throwable) { current?.cancel(error); if (remote == null) disconnect() }
        }
        fun sendControl(what: Int, request: String = "") {
            remote?.send(Message.obtain().apply { this.what = what; replyTo = reply; data = Bundle().apply { putString("owner",id); putString("id",request) } })
        }
        fun retire() {
            if (channels[id] !== this) return
            main.removeCallbacks(expire); main.removeCallbacks(startupTimeout); retiring = true
            if (!helloSent) { disconnect(); return }
            try { sendControl(4) } catch (_: DeadObjectException) { died() }
            catch (error: Throwable) { current?.failure = error /* retain until actual death */ }
        }
        fun died() {
            if (channels[id] !== this) return
            retiring = true
            current?.let {
                val terminal = it.cancelled ?: it.failure ?: if (System.nanoTime() >= it.token.deadlineNanos)
                    DeadlineExceeded() else CapabilityUnavailable("正则隔离进程已退出")
                it.finish(terminal)
            }
            disconnect()
        }
        fun disconnect() {
            main.removeCallbacks(expire); main.removeCallbacks(startupTimeout)
            remote?.binder?.let { binder -> death?.let { runCatching { binder.unlinkToDeath(it,0) } } }
            if (bound) {
                try { scoped?.unbindService(this); bound = false }
                catch (error: Throwable) { retiring = true; current?.failure = error; return }
            }
            remote = null; scoped = null; channels.remove(id)
            main.removeCallbacks(admitWaiting); main.post(admitWaiting); checkDrained()
        }
        override fun onServiceDisconnected(name: ComponentName) = died()
        override fun onBindingDied(name: ComponentName) = died()
        override fun onNullBinding(name: ComponentName) { current?.finish(CapabilityUnavailable("正则隔离服务不可用")); disconnect() }
    }
    private fun checkDrained() { if (closed.get() && active.isEmpty() && channels.isEmpty()) drained.complete(Unit) }
    override fun close() {
        if (!synchronized(active) { closed.compareAndSet(false, true) }) return
        main.post { active.values.toList().forEach { it.cancel(CancellationException("文本执行器已关闭")) }; channels.values.toList().forEach { it.retire() }; checkDrained() }
    }
    fun awaitClosed(timeoutMs: Long): Boolean {
        // Binder disconnect/ACK callbacks and unbinding run on main; it cannot wait on itself.
        if (!drained.isDone && Looper.myLooper() == main.looper) return false
        return try { drained.get(timeoutMs.coerceAtLeast(0), TimeUnit.MILLISECONDS); true }
        catch (_: TimeoutException) { false }
    }
}
