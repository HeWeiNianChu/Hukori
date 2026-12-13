package com.hewei.hukori.hook

import com.hewei.hukori.runtime.CapabilityUnavailable
import java.util.IdentityHashMap
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** One identity per owned click, through the ORIGINAL input/filter/throttle/handler pipeline.
 * The event executor runs outcome publication and cleanup outside borrowed flow monitors and
 * coroutine callbacks. Cancellation never cancels a borrowed producer, collector or child Job.
 */
internal class QuickSettingsClickRequests(
    private val contracts: QuickSettingsClickContracts,
    private val startEmission: (Any, Any, Any, () -> Unit) -> Emission,
    private val jobs: QuickSettingsClickJobs,
    private val retain: () -> AutoCloseable,
    private val dispatch: (() -> Unit) -> Unit,
    private val capacity: Int = 16,
    private val sourceCallbacksIdle: () -> Boolean = { true },
) : AutoCloseable {
    interface Emission {
        val result: CompletableFuture<Any?>
        val exited: CompletableFuture<Unit>
        fun cancel()
    }
    constructor(contracts: QuickSettingsClickContracts, calls: QuickSettingsForeignCalls, jobs: QuickSettingsClickJobs,
        retain: () -> AutoCloseable, dispatch: (() -> Unit) -> Unit, capacity: Int = 16,
        sourceCallbacksIdle: () -> Boolean = { true }) :
        this(contracts, { flow, action, dispatcher, check ->
            val call = calls.submit(dispatcher) { continuation -> check(); contracts.emit.call(flow, action, continuation) }
            object : Emission {
                override val result get() = call.result
                override val exited get() = call.exited
                override fun cancel() = call.cancel()
            }
        }, jobs, retain, dispatch, capacity, sourceCallbacksIdle)
    private val lock = Any()
    private val requests = IdentityHashMap<Any, Request>()
    private var closed = false
    private var drainQueued = false
    private var dispatchFailure: Throwable? = null
    private val drained = CompletableFuture<Unit>()
    val source = QuickSettingsClickSource(::wake)
    init { require(capacity > 0) }

    inner class Request internal constructor(
        val action: Any,
        override val model: Any,
        override val user: Int,
        override val inputFlow: Any,
        private var validate: (() -> Unit)?,
    ) : QuickSettingsClickStageGuard.Request {
        val result = CompletableFuture<Unit>()
        val exited = CompletableFuture<Unit>()
        private var lease: AutoCloseable? = null
        private var emitter: Emission? = null
        private var initialized = false
        private var sourceAdded = false
        private var sourceDetached = false
        private var emissionExited = false
        private var emissionInvoked = false
        private var cleaning = false
        private var released = false
        private var unknown = false
        private var error: Throwable? = null
        private var accepted = false
        private var inputClaimed = false
        private var handlerClaimed = false
        private var dropped = false
        private var channel = false
        private var delayed = false
        private var sendStarted = false
        private var producer: Any? = null
        private var parent: QuickSettingsClickJobs.Watch? = null
        private val children = IdentityHashMap<Any, Pair<QuickSettingsClickContracts.Kind, QuickSettingsClickJobs.Watch>>()
        private val stages = IntArray(QuickSettingsClickContracts.Kind.entries.size)

        override fun check() {
            val validation = synchronized(this) {
                error?.let { throw it }
                check(!released && !cleaning) { "磁贴点击请求已结束" }
                requireNotNull(validate)
            }
            validation()
        }
        override fun arrived(kind: QuickSettingsClickContracts.Kind) {
            if (kind == QuickSettingsClickContracts.Kind.MAP) synchronized(this) { channel = false }
        }
        override fun beforeSendAborted() { synchronized(this) { channel = false } }
        override fun received(continuation: Any) {
            check(contracts.sourceFrame.isInstance(continuation) && contracts.sourceFlow.get(continuation) === inputFlow) {
                "磁贴原输入槽的续体身份未匹配"
            }
            source.adopt(inputFlow, requireNotNull(contracts.sourceSlot.get(continuation)), this)
        }
        override fun admit(kind: QuickSettingsClickContracts.Kind): Boolean = synchronized(this) {
            when (kind) {
                QuickSettingsClickContracts.Kind.FALSE_FILTER -> if (inputClaimed) false else { inputClaimed = true; true }
                QuickSettingsClickContracts.Kind.HANDLER -> if (handlerClaimed) false else { handlerClaimed = true; true }
                else -> true
            }
        }
        override fun failed(failure: Throwable) {
            synchronized(this) { if (error == null) error = failure else if (error !== failure && error!!.suppressed.size < 8) error!!.addSuppressed(failure) }
            wake()
        }
        override fun notInvoked(kind: QuickSettingsClickContracts.Kind, failure: Throwable) {
            synchronized(this) { if (kind == QuickSettingsClickContracts.Kind.THROTTLE) channel = false }
            failed(failure)
        }
        override fun entered(kind: QuickSettingsClickContracts.Kind) {
            synchronized(this) {
                stages[kind.ordinal]++
                if (kind == QuickSettingsClickContracts.Kind.THROTTLE) channel = true
                if (kind == QuickSettingsClickContracts.Kind.MAP) channel = false
                if (kind == QuickSettingsClickContracts.Kind.SEND) sendStarted = true
            }
        }
        override fun exited(kind: QuickSettingsClickContracts.Kind, failure: Throwable?) {
            synchronized(this) { check(stages[kind.ordinal] > 0); stages[kind.ordinal]-- }
            if (failure != null) failed(failure) else wake()
        }
        override fun noConsumer() { synchronized(this) { dropped = true } } // Called with SharedFlow monitor held.
        override fun submitted() { synchronized(this) { if (error == null) accepted = true }; wake() }
        override fun producer(value: Any) {
            synchronized(this) {
                producer?.let { check(it === value) { "磁贴原输入通道发生替换" }; return }
                producer = value
            }
            // Parent is the ORIGINAL ChannelFlow collect scope. Producer completion by itself
            // does not prove that a buffered channel value can no longer reach the handler.
            val job = jobs.parent(value)
            val watch = jobs.watch(::wake)
            synchronized(this) { parent = watch }
            try { watch.attach(job) }
            catch (failure: Throwable) { synchronized(this) { unknown = true }; failed(failure); throw failure }
        }
        override fun queued(kind: QuickSettingsClickContracts.Kind, job: Any) {
            val watch = synchronized(this) {
                if (children.containsKey(job)) return
                check(children.size < 2) { "磁贴原点击任务数量不匹配" }
                jobs.watch(::wake).also {
                    children[job] = kind to it
                    if (kind == QuickSettingsClickContracts.Kind.DELAY) delayed = true
                }
            }
            try { watch.attach(job) }
            catch (failure: Throwable) { synchronized(this) { unknown = true }; failed(failure); throw failure }
        }
        internal fun start(dispatcher: Any) {
            try {
                lease = retain()
                synchronized(inputFlow) { source.add(inputFlow, this, contracts.activeInputSlots(inputFlow)) }
                sourceAdded = true
                val call = startEmission(inputFlow, action, dispatcher) {
                    check()
                    // The factory calls this immediately before the ORIGINAL emit. Once the
                    // owned coroutine has really exited, false proves that no input escaped,
                    // including cancellation before dispatch and target-validation failure.
                    synchronized(this) { emissionInvoked = true }
                }
                synchronized(this) { emitter = call }
                call.result.whenComplete { _, failure -> if (failure != null) failed(failure) }
                call.exited.whenComplete { _, failure ->
                    if (failure == null) {
                        // One bounded read at the actual exit event. With replay=buffer=0,
                        // zero original collectors proves that no unobserved pre-install take
                        // can later dispatch this input. There is no periodic state query.
                        val empty = synchronized(inputFlow) { contracts.collectors.getInt(inputFlow) == 0 }
                        synchronized(this) { emissionExited = true; if (empty) dropped = true }
                    } else synchronized(this) { unknown = true }
                    if (failure != null) failed(failure) else wake()
                }
                // close()/cancel() can race the factory before emitter becomes visible.
                // Hand the cancellation to the newly published OWNED coroutine as well.
                if (synchronized(this) { error != null }) try { call.cancel() }
                catch (failure: Throwable) { failed(failure) } // Cancellation failure is not emission exit.
            } catch (failure: Throwable) {
                synchronized(this) { emissionExited = true }
                failed(failure)
            } finally { synchronized(this) { initialized = true }; wake() }
        }
        fun cancel(failure: Throwable) {
            failed(failure)
            // Only our owned emission coroutine is cancelled. Its exited notification proves actual exit.
            synchronized(this) { emitter }?.cancel()
        }
        fun await(timeoutMs: Long = 5_000) {
            try { result.get(timeoutMs, TimeUnit.MILLISECONDS) }
            catch (failure: TimeoutException) {
                val error = CapabilityUnavailable("磁贴点击提交超时；原输入仍按真实退出通知回收")
                cancel(error); throw error
            } catch (failure: InterruptedException) {
                cancel(failure); Thread.currentThread().interrupt(); throw failure
            } catch (failure: ExecutionException) { throw (failure.cause ?: failure) }
        }

        internal fun review() {
            var publish: Pair<Boolean, Throwable?>? = null
            val clean = synchronized(this) {
                if (!initialized || released || cleaning) return
                source.failure(inputFlow)?.let { unknown = true; if (error == null) error = it }
                (children.values.map { it.second } + listOfNotNull(parent)).mapNotNull { it.failure }.firstOrNull()?.let {
                    unknown = true; if (error == null) error = it
                }
                if (parent?.completed == true) channel = false
                // A native input can replace the original delay before its body starts. Only a
                // completed delay with no send start and no live original stage proves discard.
                if (delayed && !sendStarted && stages.all { it == 0 } &&
                    children.values.filter { it.first == QuickSettingsClickContracts.Kind.DELAY }.all { it.second.completed }) channel = false
                if (!result.isDone && (accepted || error != null)) publish = accepted to error
                val ready = emissionExited && sourceCallbacksIdle() && !unknown && !channel && stages.all { it == 0 } &&
                    children.values.all { it.second.completed }
                val terminal = ready && (sourceDetached || !sourceAdded || source.retireIfQuiet(inputFlow, this, neverDelivered = !emissionInvoked || dropped))
                if (terminal) sourceDetached = true
                if (terminal && !result.isDone && publish == null) publish = false to CapabilityUnavailable(
                    if (dropped) "磁贴没有正在处理点击的原输入订阅" else "磁贴点击被原过滤或取消流程丢弃")
                if (terminal) cleaning = true
                terminal
            }
            publish?.let { if (it.first && it.second == null) result.complete(Unit) else result.completeExceptionally(requireNotNull(it.second)) }
            if (!clean) return
            try {
                val observers = synchronized(this) { children.values.map { it.second } + listOfNotNull(parent) }
                observers.forEach { it.close() }
                if (observers.any { !it.released }) { synchronized(this) { cleaning = false }; return }
                lease?.close()
            } catch (failure: Throwable) {
                // AutoCloseable has no general retry contract. Keep the exact owner/lease and
                // identity after an unknown cleanup result; do not replay the click or close.
                synchronized(this) { unknown = true; cleaning = false }
                failed(failure)
                return
            }
            synchronized(this) { released = true; cleaning = false; lease = null; emitter = null; validate = null; children.clear(); parent = null; producer = null }
            exited.complete(Unit)
            synchronized(lock) { requests.remove(action); completeDrain() }
        }
    }

    fun submit(model: Any, user: Int, flow: Any, dispatcher: Any, validate: () -> Unit): Request {
        require(contracts.model.isInstance(model) && contracts.inputs.type.isInstance(flow))
        // Source-exit proof below relies on this checked original rendezvous contract.
        check(contracts.replay.getInt(flow) == 0 && contracts.buffer.getInt(flow) == 0) { "磁贴原输入缓存契约不匹配" }
        val request = synchronized(lock) {
            check(!closed) { "磁贴点击入口已关闭" }
            dispatchFailure?.let { throw it }
            if (requests.size >= capacity) throw RejectedExecutionException("磁贴点击请求已满")
            val action = contracts.newAction()
            Request(action, model, user, flow, validate).also { requests[action] = it }
        }
        request.start(dispatcher)
        return request
    }
    fun find(action: Any): Request? = synchronized(lock) { requests[action] }
    private fun wake() {
        val enqueue = synchronized(lock) {
            if (drainQueued || dispatchFailure != null) false else { drainQueued = true; true }
        }
        if (!enqueue) return
        try { dispatch {
            val current = synchronized(lock) { drainQueued = false; requests.values.toList() }
            current.forEach { request ->
                try { request.review() } catch (failure: Throwable) {
                    synchronized(lock) { dispatchFailure = failure }
                    request.result.completeExceptionally(failure)
                }
            }
        } } catch (failure: Throwable) {
            val current = synchronized(lock) { drainQueued = false; dispatchFailure = failure; requests.values.toList() }
            current.forEach { it.result.completeExceptionally(failure) }
        }
    }
    fun sourceCallbackExited() { if (synchronized(lock) { requests.isNotEmpty() }) wake() }
    val idle: Boolean get() = synchronized(lock) { requests.isEmpty() && !drainQueued }
    private fun completeDrain() { if (closed && requests.isEmpty()) drained.complete(Unit) }
    override fun close() {
        val current = synchronized(lock) { closed = true; requests.values.toList().also { completeDrain() } }
        current.forEach { it.cancel(CapabilityUnavailable("磁贴点击入口已关闭")) }
    }
    fun awaitClosed(timeoutMs: Long): Boolean = try { drained.get(timeoutMs, TimeUnit.MILLISECONDS); true }
    catch (_: TimeoutException) { false }
}

private fun java.lang.reflect.Method.call(receiver: Any?, vararg args: Any?): Any? = try { invoke(receiver, *args) }
catch (failure: java.lang.reflect.InvocationTargetException) { throw failure.targetException }
