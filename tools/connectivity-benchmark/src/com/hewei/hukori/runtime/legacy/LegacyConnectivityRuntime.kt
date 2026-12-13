// Frozen production controller at b34a28b; benchmark reference only.
package com.hewei.hukori.runtime.legacy

import com.hewei.hukori.runtime.*

import com.hewei.hukori.model.*
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

class ConnectivityRequestRejected(message: String) : IllegalStateException(message)

sealed interface ConnectivitySnapshot {
    /** null is a known transition, not OFF. A null snapshot means the first callback is pending. */
    data class Switch(val enabled: Boolean?) : ConnectivitySnapshot
    data class Peer(val name: String?, val address: String?)
    data class Peers(val connected: List<Peer>) : ConnectivitySnapshot
    data class Network(val connected: Boolean, val validated: Boolean, val types: Set<DefaultNetworkType>) : ConnectivitySnapshot
}

interface ConnectivityAccess : AutoCloseable {
    /** Physical control identity; mobile data resolves a subscription before joining this queue. */
    val key: String
    fun read(): ConnectivitySnapshot?
    fun observe(changed: () -> Unit): AutoCloseable
    /** Return only after submitting once; rejection must throw, never fall back after submission. */
    fun write(enabled: Boolean)
}
fun interface ConnectivityPort {
    fun open(plan: ConnectivityPlan, userId: Int, token: RunToken): ConnectivityAccess
    fun prepare(plan: ConnectivityPlan) {}
}
interface ConnectivityScheduler {
    fun execute(block: () -> Unit)
    fun after(delayMillis: Long, block: () -> Unit): AutoCloseable
}

class ConnectivityPredicate(private val plan: ConnectivityPlan) {
    private val patterns = plan.name.patterns.filter(String::isNotBlank).map { pattern ->
        val regex = if(plan.name.mode in setOf(TextMatchMode.REGEX_FULL, TextMatchMode.REGEX_CONTAINS)) Regex(pattern) else null
        { value: String -> when(plan.name.mode) {
            TextMatchMode.EXACT -> value == pattern
            TextMatchMode.CONTAINS -> value.contains(pattern)
            TextMatchMode.REGEX_FULL -> regex!!.matches(value)
            TextMatchMode.REGEX_CONTAINS -> regex!!.containsMatchIn(value)
        } }
    }
    fun matches(snapshot: ConnectivitySnapshot): Boolean = when(snapshot) {
        is ConnectivitySnapshot.Switch -> (snapshot.enabled ?: throw CapabilityUnavailable("开关正在转换，尚无稳定状态")) == (plan.state == ConnectivityState.ON)
        is ConnectivitySnapshot.Network -> if(plan.provider == ConnectivityCapabilities.NETWORK_TYPE) snapshot.connected && plan.networkType in snapshot.types else when(plan.networkState) {
            DefaultNetworkState.CONNECTED -> snapshot.connected
            DefaultNetworkState.DISCONNECTED -> !snapshot.connected
            DefaultNetworkState.VALIDATED -> snapshot.connected && snapshot.validated
            DefaultNetworkState.UNVALIDATED -> !snapshot.connected || !snapshot.validated
        }
        is ConnectivitySnapshot.Peers -> {
            var uncertain = false
            val found = snapshot.connected.any { peer ->
                val address = if(plan.address.isEmpty()) true else peer.address?.let { StateTriggers.address(it) == plan.address }
                val name = if(patterns.isEmpty()) true else peer.name?.let { value ->
                    if(plan.name.combination == MatchCombination.ALL) patterns.all { it(value) } else patterns.any { it(value) }
                }
                if(address == false || name == false) false
                else if(address == null || name == null) { uncertain = true; false }
                else true
            }
            if(!found && uncertain) throw CapabilityUnavailable("连接身份不可读取，无法判断指定对象")
            found == (plan.connection == ConnectivityConnection.CONNECTED)
        }
    }
}

/** Bounded FIFO per control target. Task state belongs to the serial scheduler; the admission lock
 * never covers a platform call, so a slow Binder read cannot block engine workers or cancellation.
 * Callbacks enqueue one coalesced read and never poll. */
class ConnectivityController(
    private val port: ConnectivityPort,
    private val scheduler: ConnectivityScheduler,
    private val currentUser: () -> Int,
    private val maxPending: Int = 32,
) : AutoCloseable {
    private val gate = Any()
    private val tasks = LinkedHashSet<Task>()
    private val controls = HashMap<String, ArrayDeque<Task>>()
    @Volatile private var closed = false
    val pendingCount get() = synchronized(gate) { tasks.size }

    fun prepare(plan: ConnectivityPlan) = port.prepare(plan)
    fun execute(plan: ConnectivityPlan, token: RunToken, snapshot: ((ConnectivitySnapshot) -> Unit)? = null): PendingAction {
        token.check()
        val user = currentUser()
        if(token.executionScope >= 0 && token.executionScope != user.toLong()) throw CancellationException("执行用户已切换")
        val task = Task(plan, token, user, snapshot)
        synchronized(gate) {
            check(!closed) { "系统连接能力已退出" }
            if(tasks.size >= maxPending) throw CapabilityUnavailable("系统连接请求过多，请稍后重试")
            tasks += task
            try {
                task.cancellation = token.onCancellation { task.cancel() }
                if(task.finished) task.cancellation?.close()
                val remaining = ((token.deadlineNanos - System.nanoTime()).coerceAtLeast(0) / 1_000_000).coerceAtMost(15_000)
                task.timeout = scheduler.after(remaining) { task.finish(null, DeadlineExceeded()) }
                if(task.finished) task.timeout?.close()
                else scheduler.execute { task.start() }
            } catch(t: Throwable) { task.finish(null, t) }
        }
        return PendingAction(task.result, task::cancel)
    }
    /** Cancels only this service's in-flight requests. It never restores global hardware state. */
    fun reset() {
        val pending = synchronized(gate) { tasks.toList().also { list -> list.forEach { it.markCancelled() } } }
        if(pending.isNotEmpty()) scheduler.execute { pending.forEach { it.finish(null, CancellationException("系统连接执行环境已切换")) } }
    }
    override fun close() { synchronized(gate) { closed = true }; reset() }

    private inner class Task(val plan: ConnectivityPlan, val token: RunToken, val user: Int,
        val snapshot: ((ConnectivitySnapshot) -> Unit)?) {
        val result = CompletableFuture<Any?>()
        private val predicate = if(plan.action) null else ConnectivityPredicate(plan)
        @Volatile private var done = false
        val finished get() = done
        private val eventQueued = AtomicBoolean()
        private val cancellationQueued = AtomicBoolean()
        private val deadline = minOf(token.deadlineNanos, System.nanoTime() + 15_000_000_000L)
        private var access: ConnectivityAccess? = null
        private var listener: AutoCloseable? = null
        var cancellation: AutoCloseable? = null
        var timeout: AutoCloseable? = null
        private var queuedKey: String? = null
        private var submitted = false
        private var desired: Boolean? = null
        private var listening = false
        private fun check() {
            if(cancellationQueued.get()) throw CancellationException("执行已取消")
            token.check()
            if(System.nanoTime() >= deadline) throw DeadlineExceeded()
            if(closed || currentUser() != user) throw CancellationException("执行用户或系统连接环境已切换")
        }
        fun markCancelled() { cancellationQueued.set(true) }
        fun cancel() {
            if(done || !cancellationQueued.compareAndSet(false, true)) return
            scheduler.execute { finish(null, CancellationException("执行已取消")) }
        }
        fun start() {
            if(done) return
            try {
                check()
                access = port.open(plan, user, token)
                if(plan.action) {
                    val key = access!!.key
                    queuedKey = key
                    val queue = controls.getOrPut(key) { ArrayDeque() }
                    queue.addLast(this)
                    if(queue.first() !== this) return
                }
                advance()
            } catch(t: Throwable) { finish(null, t) }
        }
        private fun changed() {
            if(done || !eventQueued.compareAndSet(false, true)) return
            try { scheduler.execute {
                eventQueued.set(false)
                if(!done) advance()
            } } catch(t: Throwable) { if(!closed) throw t }
            // Once closed, shutdown may reject a racing callback; reset already owns cleanup.
        }
        private fun observe() {
            if(listening) return
            listening = true
            listener = access!!.observe(::changed)
        }
        fun advance() {
            if(done) return
            try {
                check()
                val source = requireNotNull(access)
                if(plan.action) observe()
                var value = source.read()
                check()
                if(value == null) {
                    if(!listening) { observe(); value = source.read(); check() }
                    if(value == null) return
                }
                if(!plan.action) {
                    val matched = predicate!!.matches(value)
                    snapshot?.invoke(value)
                    finish(matched, null)
                    return
                }
                val state = value as? ConnectivitySnapshot.Switch ?: error("开关状态类型错误")
                val enabled = state.enabled ?: return
                if(desired == null) desired = when(plan.operation!!) {
                    ConnectivityOperation.ENABLE -> true
                    ConnectivityOperation.DISABLE -> false
                    ConnectivityOperation.TOGGLE -> !enabled
                }
                if(enabled == desired) { finish(if(enabled) "已开启${plan.switch!!.label}" else "已关闭${plan.switch!!.label}", null); return }
                if(!submitted) {
                    check()
                    submitted = true
                    source.write(desired!!)
                    check()
                    // One bounded read after a synchronous submission; further reads require real events.
                    val confirmed = source.read() as? ConnectivitySnapshot.Switch
                    check()
                    if(confirmed?.enabled == desired) finish(if(desired == true) "已开启${plan.switch!!.label}" else "已关闭${plan.switch!!.label}", null)
                }
            } catch(t: Throwable) { finish(null, t) }
        }
        fun finish(value: Any?, error: Throwable?) {
            if(done) return
            var failure = error
            if(failure == null) try { check() } catch(t: Throwable) { failure = t }
            if(submitted && failure != null && failure !is ConnectivityRequestRejected && failure !is DeadlineExceeded && failure !is CancellationException) {
                failure = CapabilityUnavailable("请求可能已提交，最终状态未确认；未重试。${failure!!.message.orEmpty()}", failure)
            }
            done = true
            fun release(resource: AutoCloseable?) { try { resource?.close() } catch(t: Throwable) { if(failure == null) failure = t else failure!!.addSuppressed(t) } }
            release(listener); listener = null
            release(timeout); timeout = null
            release(cancellation); cancellation = null
            release(access); access = null
            synchronized(gate) { tasks.remove(this) }
            queuedKey?.let { key ->
                val queue = controls[key]
                val wasFirst = queue?.firstOrNull() === this
                queue?.remove(this)
                if(queue.isNullOrEmpty()) controls.remove(key)
                else if(wasFirst && !closed) scheduler.execute { queue.firstOrNull()?.advance() }
            }
            if(failure == null) result.complete(value) else result.completeExceptionally(failure!!)
        }
    }
}

