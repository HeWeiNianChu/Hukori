package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CancellationException

class ConnectivityRequestRejected(message: String) : IllegalStateException(message)

sealed interface ConnectivitySnapshot {
    /** null is a known transition, not OFF. A null snapshot means the first callback is pending. */
    data class Switch(val enabled: Boolean?) : ConnectivitySnapshot
    data class Unavailable(val reason: String) : ConnectivitySnapshot
    data class Peer(val name: String?, val address: String?)
    data class Peers(val connected: List<Peer>) : ConnectivitySnapshot
    data class Network(val connected: Boolean, val validated: Boolean, val types: Set<DefaultNetworkType>) : ConnectivitySnapshot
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
        is ConnectivitySnapshot.Unavailable -> throw CapabilityUnavailable(snapshot.reason)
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

/** A successful system call completes the action. Conditions read actual snapshots inline.
 * Admission/cleanup and deadlines do not depend on any lane's blocked Binder call. */
class ConnectivityController(
    private val sources: ConnectivitySources,
    private val scheduler: ConnectivityScheduler,
    private val currentUser: () -> Int,
    private val maxPending: Int = 32,
) : AutoCloseable {
    private val gate = Any()
    private val tasks = LinkedHashSet<Task>()
    private val preparations = LinkedHashSet<Prepared>()
    @Volatile private var generation = 0L
    private val queues = Array(ConnectivityLane.entries.size) { ArrayDeque<Task>() }
    private val targets = LinkedHashMap<String, Target>()
    @Volatile private var closed = false
    val pendingCount get() = synchronized(gate) { tasks.size }
    private class Target(val enabled: Boolean, val revision: Long) { var expiry: AutoCloseable? = null; var observation: AutoCloseable? = null }

    inner class Prepared internal constructor(val plan: ConnectivityPlan) : AutoCloseable {
        private var lease: ConnectivitySources.Lease? = sources.acquire(plan, currentUser())
        private var disposed = false
        internal fun access(): ConnectivitySources.Lease = synchronized(gate) {
            check(!disposed && !closed) { "准备节点已释放" }
            val current = lease
            if(current == null || !current.valid || current.user != currentUser()) {
                current?.close(); sources.acquire(plan, currentUser()).also { lease = it }
            } else current
        }
        internal fun invalidate() { lease?.close(); lease = null }
        override fun close() = synchronized(gate) {
            if(!disposed) { disposed = true; preparations.remove(this); invalidate() }
        }
    }
    fun prepare(plan: ConnectivityPlan) = synchronized(gate) {
        check(!closed); Prepared(plan).also { preparations += it }
    }
    private fun check(token: RunToken, user: Int) {
        token.check()
        if(closed || currentUser() != user || (token.executionScope >= 0 && token.executionScope != user.toLong()))
            throw CancellationException("执行用户或系统连接环境已切换")
    }
    fun execute(prepared: Prepared, token: RunToken, plan: ConnectivityPlan = prepared.plan,
        predicate: ConnectivityPredicate = ConnectivityPredicate(plan), snapshot: ((ConnectivitySnapshot) -> Unit)? = null): Any? {
        val access = prepared.access()
        check(token, access.user)
        if(!access.ready) { runCatching { clearTarget(access.key) }; access.ensureReady() }
        // No queue, timer, subscription or platform query on a warm condition.
        if(!plan.action) access.readSnapshot()?.let { value ->
            val result = predicate.matches(value); check(token, access.user)
            if(!access.valid) throw CancellationException("系统连接状态源已退出")
            snapshot?.invoke(value); return result
        }
        val lease = access.retain()
        val task = Task(plan, predicate, lease, token, snapshot, generation)
        try {
            synchronized(gate) {
                check(!closed)
                if(tasks.size >= maxPending) throw CapabilityUnavailable("系统连接请求过多，请稍后重试")
                tasks += task
                if(plan.action) queues[lease.lane.ordinal].addLast(task)
            }
            task.attach(token.onCancellation { task.finish(null, CancellationException("执行已取消")) })
            task.attach(scheduler.after(((token.deadlineNanos - System.nanoTime()).coerceAtLeast(0) / 1_000_000).coerceAtMost(15_000)) {
                task.finish(null, DeadlineExceeded())
            })
            lease.ensureReady()
            task.enqueue()
        } catch(t: Throwable) { task.finish(null, t) }
        return PendingAction(task.result) { task.finish(null, CancellationException("执行已取消")) }
    }
    private fun desired(access: ConnectivitySources.Lease): Boolean? = synchronized(targets) {
        val pending = targets[access.key] ?: return@synchronized null
        val actual = runCatching { access.readSnapshot() as? ConnectivitySnapshot.Switch }.getOrNull()
        if(access.revision > pending.revision && actual?.enabled == pending.enabled) {
            clearTarget(access.key); null
        } else pending.enabled
    }
    private fun clearTarget(key: String) = synchronized(targets) { targets.remove(key)?.let { it.expiry?.close(); it.observation?.close() }; Unit }
    private fun remember(access: ConnectivitySources.Lease, enabled: Boolean, revision: Long) = synchronized(targets) {
        val key = access.key
        clearTarget(key)
        if(targets.size >= 32) { val oldest = targets.keys.first(); clearTarget(oldest) }
        // A real callback can arrive during the API call. Comparing the already-published memory
        // snapshot avoids retaining a target/timer that has already been satisfied; no query occurs.
        if(access.revision > revision && (runCatching { access.readSnapshot() }.getOrNull() as? ConnectivitySnapshot.Switch)?.enabled == enabled) return@synchronized
        val target = Target(enabled, revision)
        targets[key] = target
        target.observation = access.observeSnapshot { value, observedRevision ->
            synchronized(targets) {
                if(targets[key] === target && (!access.sourceActive || !access.sourceReady || observedRevision > revision && (value as? ConnectivitySnapshot.Switch)?.enabled == enabled)) clearTarget(key)
            }
        }
        target.expiry = scheduler.after(15_000) {
            synchronized(targets) { if(targets[key] === target) clearTarget(key) }
        }
    }
    fun reset() {
        val pending = synchronized(gate) {
            generation++
            sources.reset()
            preparations.forEach { it.invalidate() }
            tasks.toList()
        }
        pending.forEach { it.finish(null, CancellationException("系统连接执行环境已切换")) }
        synchronized(targets) { targets.keys.toList().forEach(::clearTarget) }
    }
    override fun close() { closed = true; reset(); sources.close() }

    private inner class Task(val plan: ConnectivityPlan, val predicate: ConnectivityPredicate,
        val access: ConnectivitySources.Lease, val token: RunToken, val sample: ((ConnectivitySnapshot) -> Unit)?, val generation: Long) {
        val result = CompletableFuture<Any?>()
        private val lock = Any()
        private val resources = ArrayList<AutoCloseable>(3)
        private var queued = false
        private var queueSequence = 0L
        private var waitingWork: AutoCloseable? = null
        private var running = false
        private var retired = false
        @Volatile private var done = false
        private var listening = false
        private var submitting = false
        private val deadline = minOf(token.deadlineNanos, System.nanoTime() + 15_000_000_000L)
        fun attach(resource: AutoCloseable) {
            val discard = synchronized(lock) { if(done) true else { resources += resource; false } }
            if(discard) resource.close()
        }
        fun enqueue() {
            val sequence = synchronized(lock) {
                if(done || queued) return
                queued = true; ++queueSequence
            }
            try {
                val handle = scheduler.execute(access.lane) {
                    synchronized(lock) { queued = false; waitingWork = null }
                    advance()
                }
                synchronized(lock) {
                    if(done) handle.close()
                    else if(queued && queueSequence == sequence) waitingWork = handle
                }
            } catch(t: Throwable) { synchronized(lock) { queued = false }; finish(null, t) }
        }
        private fun check() {
            if(done || generation != this@ConnectivityController.generation) throw CancellationException()
            check(token, access.user)
            if(System.nanoTime() >= deadline) throw DeadlineExceeded()
        }
        private fun awaitState() {
            if(!listening) {
                listening = true
                attach(access.observe(::enqueue))
                // One memory recheck closes the initial subscribe/snapshot race.
                if(access.ready && (plan.action && plan.operation != ConnectivityOperation.TOGGLE || access.readSnapshot() != null)) enqueue()
            }
            access.checkPreparation() // surface this lease's preparation failure without waiting to the deadline
        }
        private fun advance() {
            synchronized(lock) { if(done || running) return; running = true }
            try {
                check()
                if(plan.action && synchronized(gate) { queues[access.lane.ordinal].firstOrNull() !== this }) return
                if(!access.ready) { awaitState(); return }
                if(!plan.action) {
                    val value = access.readSnapshot()
                    if(value == null) { awaitState(); return }
                    val matched = predicate.matches(value); check(); sample?.invoke(value); finish(matched, null); return
                }
                val enabled = when(plan.operation!!) {
                    ConnectivityOperation.ENABLE -> true
                    ConnectivityOperation.DISABLE -> false
                    ConnectivityOperation.TOGGLE -> {
                        val pending = desired(access)
                        if(pending != null) !pending else when(val value = access.readSnapshot()) {
                            null -> { awaitState(); return }
                            is ConnectivitySnapshot.Switch -> !(value.enabled ?: throw CapabilityUnavailable("开关正在转换，尚无稳定状态"))
                            is ConnectivitySnapshot.Unavailable -> throw CapabilityUnavailable(value.reason)
                            else -> throw CapabilityUnavailable("开关状态类型无效")
                        }
                    }
                }
                val revision = access.revision
                check(); submitting = true
                access.write(enabled)
                check()
                remember(access, enabled, revision)
                finish("已提交${if(enabled) "开启" else "关闭"}${plan.switch!!.label}请求", null)
            } catch(t: Throwable) {
                if(submitting && t !is ConnectivityRequestRejected) runCatching { clearTarget(access.key) }
                val error = if(submitting && t !is ConnectivityRequestRejected && t !is CancellationException && t !is DeadlineExceeded)
                    CapabilityUnavailable("请求可能已提交，结果未知；未重试。${t.message.orEmpty()}", t) else t
                finish(null, error)
            } finally {
                synchronized(lock) { running = false }
                if(done) retire()
            }
        }
        fun finish(value: Any?, error: Throwable?) {
            synchronized(lock) {
                if(done) return
                done = true
                // These handles only detach memory callbacks/timers/queued work; none call Android.
                resources.forEach { runCatching { it.close() } }; resources.clear()
                waitingWork?.close(); waitingWork = null
            }
            if(error == null) result.complete(value) else result.completeExceptionally(error)
            retire()
        }
        private fun retire() {
            synchronized(lock) { if(!done || running || retired) return; retired = true }
            access.close()
            val next = synchronized(gate) {
                tasks.remove(this)
                val queue = queues[access.lane.ordinal]
                val first = queue.firstOrNull() === this
                queue.remove(this)
                if(first) queue.firstOrNull() else null
            }
            next?.enqueue()
        }
    }
}

object ConnectivityRuntime {
    private data class SampleKey(val user: Long, val source: String)
    fun register(handlers: CapabilityHandlers, host: RuntimeHost, controller: ConnectivityController) {
        ConnectivityCapabilities.providers.forEach { id -> handlers.registerPrepared(id, { node ->
            val configured = ConnectivityCapabilities.parse(node, deferred = true)
            val dynamic = id in ConnectivityCapabilities.connections && ConnectivityCapabilities.values(node).values.any {
                it is kotlinx.serialization.json.JsonPrimitive && it.isString && InputReferences.mayDeferValidation(it.content)
            }
            val fixed = if(dynamic) null else ConnectivityPredicate(configured)
            val source = controller.prepare(configured)
            object : PreparedScript {
                override fun execute(bindings: Map<String, Any?>, token: RunToken): Any? {
                    token.check(); host.checkScope(token.executionScope)
                    val plan = if(dynamic) ConnectivityCapabilities.resolve(node, RuntimeInputReferences(host, bindings)) else configured
                    val predicate = fixed ?: ConnectivityPredicate(plan)
                    val key = SampleKey(token.executionScope, plan.sampleKey)
                    val cached = if(token.nativeCondition) token.nativeSamples[key] as? ConnectivitySnapshot else null
                    return if(cached != null) predicate.matches(cached)
                    else controller.execute(source, token, plan, predicate) { sample -> if(token.nativeCondition) token.nativeSamples[key] = sample }
                }
                override fun close() = source.close()
            }
        }, ConditionHandler { it as? Boolean ?: error("原生条件必须返回 Boolean") }) }
    }
}
