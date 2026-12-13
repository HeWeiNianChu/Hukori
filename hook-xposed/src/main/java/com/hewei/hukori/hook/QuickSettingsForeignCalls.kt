package com.hewei.hukori.hook

import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Calls suspending SystemUI code using its own Kotlin classes and a borrowed dispatcher.
 * Each call owns a supervisor and a lazy child, never the SystemUI scope or dispatcher.
 * Cancellation is a request; completion includes the child's actual exit and its children.
 */
internal class QuickSettingsForeignCalls(
    members: SystemBarMembers,
    private val retain: () -> AutoCloseable = { AutoCloseable {} },
    private val capacity: Int = 32,
) : AutoCloseable {
    private val api = Api(members)
    private val lock = Any()
    private val calls = HashSet<Call>()
    private var closed = false
    private val drained = CompletableFuture<Unit>()
    init { require(capacity > 0) }

    inner class Call internal constructor(private var operation: ((Any) -> Any?)?) {
        val result = CompletableFuture<Any?>()
        /** Real owner exit; an early exceptional result from failed cancellation is not this. */
        val exited = CompletableFuture<Unit>()
        private var parent: Any? = null
        private var child: Any? = null
        private var initialized = false
        private var cancelled = false
        private var childExited = false
        private var parentExited = false
        private var value: Any? = null
        private var valueSet = false
        private var failure: Throwable? = null
        private var cleaning = false
        private var terminal = false
        private var cleanupFailed = false
        private var leaseReleaseFailed = false
        private var lease: AutoCloseable? = null

        private fun record(error: Throwable) = synchronized(this) {
            if (failure == null) failure = error
            else if (failure !== error) failure!!.addSuppressed(error)
        }
        private fun outcome(encoded: Any?) {
            try {
                api.throwFailure.call(null, encoded)
                synchronized(this) { value = encoded; valueSet = true }
            } catch (error: Throwable) { record(error) }
        }
        private fun invoke(original: Any): Any? {
            val continuation = api.proxy(api.continuation) { method, args ->
                when (method.name) {
                    "getContext" -> api.context.call(original)
                    "resumeWith" -> {
                        outcome(args[0])
                        api.resume.call(original, args[0])
                    }
                    else -> error("Unsupported tile continuation member: ${method.name}")
                }
            }
            val body = synchronized(this) { requireNotNull(operation) }
            return try {
                body(continuation).also { answer -> if (answer !== api.suspended) outcome(answer) }
            } catch (error: Throwable) { record(error); throw error }
        }
        internal fun initialize(dispatcher: Any) {
            try { lease = retain() }
            catch (error: Throwable) {
                synchronized(this) { terminal = true; operation = null }
                try { result.completeExceptionally(error) }
                finally { synchronized(lock) { calls.remove(this); completeDrain() }; exited.complete(Unit) }
                throw error
            }
            try {
                val supervisor = api.newSupervisor()
                synchronized(this) { parent = supervisor }
                val parentObserver = api.proxy(api.function1) { method, _ ->
                    check(method.name == "invoke")
                    try {
                        synchronized(this) { parentExited = true }
                        finish()
                    } catch (error: Throwable) { record(error); result.completeExceptionally(error) }
                    api.unit
                }
                api.onCompletion.call(supervisor, parentObserver)
                val context = api.plus.call(dispatcher, supervisor)
                val scope = api.proxy(api.scope) { method, _ ->
                    check(method.name == "getCoroutineContext"); context
                }
                val body = api.proxy(api.function2) { method, args ->
                    check(method.name == "invoke"); invoke(requireNotNull(args[1]))
                }
                // LAZY is essential: publish the child and completion observer before execution.
                val job = requireNotNull(api.async.call(null, scope, api.empty, api.lazy, body))
                synchronized(this) { child = job }
                val observer = api.proxy(api.function1) { method, args ->
                    check(method.name == "invoke")
                    // A coroutine completion handler must never throw into SystemUI.
                    try {
                        (args[0] as? Throwable)?.let(::record)
                        synchronized(this) { childExited = true }
                        finish()
                    } catch (error: Throwable) { record(error); result.completeExceptionally(error) }
                    api.unit
                }
                api.onCompletion.call(job, observer)
                if (synchronized(this) { cancelled }) cancel() else api.start.call(job)
            } catch (error: Throwable) {
                record(error)
                cancel()
            } finally {
                // Completion may run inline in start/cancel. Keep initialization's live stack
                // covered by the same owner until both calls have returned.
                synchronized(this) { initialized = true }
                finish()
            }
        }
        fun cancel() {
            val state = synchronized(this) { cancelled = true; parent to cleanupFailed }
            val owned = state.first
            if (owned != null) try {
                api.cancel.call(owned, CancellationException("磁贴协程请求已取消"))
                // This is a bounded check after our own cancellation, never a polling loop.
                val job = synchronized(this) { child }
                if (job == null || api.completed.call(job) == true) synchronized(this) { childExited = true }
            } catch (error: Throwable) { record(error); result.completeExceptionally(error) }
            finish(retry = state.second)
        }
        private fun finish(retry: Boolean = false) {
            val owned = synchronized(this) {
                if (!initialized || terminal || cleaning || leaseReleaseFailed || cleanupFailed && !retry || child != null && !childExited) return
                cleaning = true
                parent
            }
            try {
                if (owned != null) {
                    api.cancel.call(owned, CancellationException("磁贴自有协程已完成"))
                    // A child completion observer can precede its parent's ChildCompletion
                    // observer. Parent cancellation may therefore still be completing here.
                    // Its real completion callback resumes cleanup; this is not a failure.
                    if (api.completed.call(owned) == true) synchronized(this) { parentExited = true }
                    synchronized(this) {
                        if (!parentExited) { cleaning = false; return }
                    }
                }
            } catch (error: Throwable) {
                record(error)
                synchronized(this) { cleaning = false; cleanupFailed = true }
                result.completeExceptionally(synchronized(this) { requireNotNull(failure) })
                return // Job cancellation has its own idempotent contract; retain for explicit retry.
            }
            try { requireNotNull(lease).close() }
            catch (error: Throwable) {
                record(error)
                synchronized(this) { cleaning = false; leaseReleaseFailed = true }
                result.completeExceptionally(synchronized(this) { requireNotNull(failure) })
                // AutoCloseable does not promise idempotence. Retain this exact owner/lease and
                // capacity after an unknown release; cancelling again cannot replay the close.
                return
            }
            val answer = synchronized(this) {
                terminal = true; cleaning = false
                val error = failure ?: if (cancelled) CancellationException("磁贴协程请求已取消")
                    else if (!valueSet) IllegalStateException("磁贴协程未返回结果") else null
                val answer = value
                parent = null; child = null; value = null; operation = null; lease = null
                answer to error
            }
            // Deliver before removing the owner, including synchronous dependent callbacks.
            if (answer.second == null) result.complete(answer.first) else result.completeExceptionally(answer.second!!)
            synchronized(lock) { calls.remove(this); completeDrain() }
            exited.complete(Unit)
        }
    }

    fun submit(dispatcher: Any, operation: (Any) -> Any?): Call {
        require(api.dispatcher.isInstance(dispatcher)) { "磁贴协程执行器加载归属不匹配" }
        // Each call reserves capacity before external retain code runs. Rejection creates no
        // lease to roll back; repeated lease identities still occupy independent request slots.
        val call = synchronized(lock) {
            if (closed) throw RejectedExecutionException("磁贴协程入口已关闭")
            if (calls.size >= capacity) throw RejectedExecutionException("磁贴协程请求已满")
            Call(operation).also { calls += it }
        }
        call.initialize(dispatcher)
        return call
    }
    /** Subscribe only to an existing shared/state flow when that is the caller's chosen source.
     * A subscription starts its original upstream at most once. Do not pass a second userInputFlow.
     * This observes values; it does not certify their freshness or user identity.
     */
    fun collect(dispatcher: Any, flow: Any, onValue: (Any?) -> Unit): Call {
        require(api.sharedFlow.isInstance(flow)) { "磁贴订阅必须使用同一加载器的共享数据流" }
        val collector = api.proxy(api.collector) { method, args ->
            check(method.name == "emit")
            onValue(args[0])
            api.unit
        }
        return submit(dispatcher) { continuation -> api.collect.call(flow, collector, continuation) }
    }
    /** One read from a source whose first-emission contract the caller has checked.
     * Unlike collect(), this may own a cold flow. Never use it on the original user-input flow
     * or on a shared replay as a substitute for freshness. The factory runs on the borrowed
     * dispatcher; first() must unwind the original collector (including its children) before exit.
     */
    fun first(dispatcher: Any, source: () -> Any): Call = submit(dispatcher) { continuation ->
        val flow = source()
        require(api.flow.isInstance(flow)) { "磁贴数据流加载归属不匹配" }
        api.first(flow, continuation)
    }
    val idle: Boolean get() = synchronized(lock) { calls.isEmpty() }
    private fun completeDrain() { if (closed && calls.isEmpty()) drained.complete(Unit) }
    override fun close() {
        val pending = synchronized(lock) { closed = true; calls.toList().also { completeDrain() } }
        pending.forEach { it.cancel() }
    }
    fun awaitClosed(timeoutMs: Long): Boolean = try {
        drained.get(timeoutMs, TimeUnit.MILLISECONDS); true
    } catch (_: TimeoutException) { false }

    private class Api(m: SystemBarMembers) {
        val dispatcher = m.type("kotlinx.coroutines.CoroutineDispatcher")
        val continuation = m.type("kotlin.coroutines.Continuation")
        val scope = m.type("kotlinx.coroutines.CoroutineScope")
        val function1 = m.type("kotlin.jvm.functions.Function1")
        val function2 = m.type("kotlin.jvm.functions.Function2")
        val flow = m.type("kotlinx.coroutines.flow.Flow")
        val sharedFlow = m.type("kotlinx.coroutines.flow.SharedFlow")
        val collector = m.type("kotlinx.coroutines.flow.FlowCollector")
        val collect = m.method(flow.name, "collect", "java.lang.Object", collector.name, continuation.name)
        private val ordinaryFirst = m.optional("kotlinx.coroutines.flow.FlowKt", "first", "java.lang.Object", flow.name, continuation.name)
        // The checked Android16 build reorders this static method's two arguments.
        private val reorderedFirst = if (ordinaryFirst == null)
            m.method("kotlinx.coroutines.flow.FlowKt", "first", "java.lang.Object", continuation.name, flow.name) else null
        fun first(value: Any, next: Any): Any? = if (ordinaryFirst != null) ordinaryFirst.call(null, value, next)
            else reorderedFirst!!.call(null, next, value)
        val plus = m.method("kotlin.coroutines.CoroutineContext", "plus", "kotlin.coroutines.CoroutineContext", "kotlin.coroutines.CoroutineContext")
        val context = m.method(continuation.name, "getContext", "kotlin.coroutines.CoroutineContext")
        val resume = m.method(continuation.name, "resumeWith", "void", "java.lang.Object")
        val throwFailure = m.method("kotlin.ResultKt", "throwOnFailure", "void", "java.lang.Object")
        val unit = requireNotNull(m.field("kotlin.Unit", "INSTANCE").get(null))
        val empty = requireNotNull(m.field("kotlin.coroutines.EmptyCoroutineContext", "INSTANCE").get(null))
        val lazy = requireNotNull(m.type("kotlinx.coroutines.CoroutineStart").enumConstants).single { (it as Enum<*>).name == "LAZY" }
        val suspended = requireNotNull(m.type("kotlin.coroutines.intrinsics.CoroutineSingletons").enumConstants).single {
            (it as Enum<*>).name == "COROUTINE_SUSPENDED"
        }
        private val supervisor = m.optional("kotlinx.coroutines.SupervisorKt", "SupervisorJob", "kotlinx.coroutines.CompletableJob", "kotlinx.coroutines.Job")
        // Android16's R8 folds the default-null overload and narrows its result. Both bodies checked.
        private val optimizedSupervisor = if (supervisor == null)
            m.method("kotlinx.coroutines.SupervisorKt", "SupervisorJob\$default", "kotlinx.coroutines.SupervisorJobImpl") else null
        val async = m.optional("kotlinx.coroutines.BuildersKt", "async", "kotlinx.coroutines.Deferred", scope.name,
            "kotlin.coroutines.CoroutineContext", "kotlinx.coroutines.CoroutineStart", function2.name)
            ?: m.method("kotlinx.coroutines.BuildersKt", "async", "kotlinx.coroutines.DeferredCoroutine", scope.name,
                "kotlin.coroutines.CoroutineContext", "kotlinx.coroutines.CoroutineStart", function2.name)
        val onCompletion = m.method("kotlinx.coroutines.Job", "invokeOnCompletion", "kotlinx.coroutines.DisposableHandle", function1.name)
        val cancel = m.method("kotlinx.coroutines.Job", "cancel", "void", "java.util.concurrent.CancellationException")
        val start = m.method("kotlinx.coroutines.Job", "start", "boolean")
        val completed = m.method("kotlinx.coroutines.Job", "isCompleted", "boolean")
        fun newSupervisor(): Any = requireNotNull(supervisor?.call(null, null) ?: optimizedSupervisor!!.call(null))
        fun proxy(type: Class<*>, body: (Method, Array<out Any?>) -> Any?): Any =
            Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { self, method, arguments ->
                val args = arguments ?: emptyArray()
                when {
                    method.name == "equals" && method.parameterCount == 1 -> self === args[0]
                    method.name == "hashCode" && method.parameterCount == 0 -> System.identityHashCode(self)
                    method.name == "toString" && method.parameterCount == 0 -> "HukoriTileCoroutine/${type.simpleName}"
                    else -> body(method, args)
                }
            }
    }
}

private fun Method.call(receiver: Any?, vararg args: Any?): Any? = try { invoke(receiver, *args) }
catch (error: InvocationTargetException) { throw error.targetException }
