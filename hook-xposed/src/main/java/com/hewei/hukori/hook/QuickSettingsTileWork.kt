package com.hewei.hukori.hook

import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** One finite queue traversal per demand. All queues and tiles are borrowed, only the token is ours. */
internal class QuickSettingsTileWork(
    private val retain: () -> AutoCloseable = { AutoCloseable {} },
    private val capacity: Int = 32,
) : AutoCloseable {
    fun interface Queue { fun post(work: Runnable): Boolean }
    class Plan<T>(
        val worker: Queue,
        val ui: Queue,
        val listenerQueue: Queue,
        val acquire: (Any) -> Unit,
        val release: (Any) -> Unit,
        val perform: () -> T,
        val submitOnUi: (() -> Unit)? = null,
    )
    private val lock = Any()
    private val requests = HashSet<Request<*>>()
    private var closed = false
    private val drained = CompletableFuture<Unit>()
    init { require(capacity > 0) }

    inner class Request<T> internal constructor(plan: Plan<T>) {
        val result = CompletableFuture<T>()
        private var plan: Plan<T>? = plan
        private val token = Any()
        private var failure: Throwable? = null
        private var cancelled = false
        private var acquired = false
        private var value: T? = null
        private var terminal = false
        private var releasing = false
        private var releaseFailed = false
        private var lease: AutoCloseable? = null
        private var retryStage: Int? = null

        fun cancel() = synchronized(this) {
            if (!terminal) {
                cancelled = true
                if (failure == null) failure = CancellationException("磁贴请求已取消")
            }
        }
        private fun record(error: Throwable) = synchronized(this) {
            if (failure == null) failure = error
            else if (failure !== error) failure!!.addSuppressed(error)
        }
        private fun stopped() = synchronized(this) { cancelled || failure != null }

        internal fun start() {
            try { lease = retain() }
            catch (error: Throwable) {
                // Nothing was returned to own. The reservation still covered this retain call.
                synchronized(this) { terminal = true; plan = null }
                try { result.completeExceptionally(error) }
                finally { synchronized(lock) { requests.remove(this); completeDrain() } }
                throw error
            }
            enqueue(0)
        }
        internal fun retryCleanup() {
            val stage = synchronized(this) {
                if (terminal || releaseFailed || releasing) null else retryStage.also { retryStage = null }
            }
            if (stage != null) enqueue(stage)
        }
        private fun enqueue(stage: Int) {
            val p = requireNotNull(plan)
            val queue = when (stage) {
                0, 6 -> p.listenerQueue
                2, 4, 8 -> p.ui
                else -> p.worker
            }
            val accepted = try { queue.post(Runnable { run(stage) }) }
            catch (error: Throwable) { record(error); false }
            if (!accepted) {
                record(RejectedExecutionException("磁贴工作队列已退出"))
                // Every barrier after acquire can protect work already posted by the platform,
                // including UI lifecycle startup that posts another worker refresh. Keep the exact
                // rejected stage; cancellation must not jump past it to remove the listening token.
                if (acquired) cleanupFailed(stage) else finish()
            }
        }
        private fun run(stage: Int) {
            if (stage == 0 && stopped()) { finish(); return }
            val p = requireNotNull(plan)
            try {
                when (stage) {
                    0 -> {
                        // An acquire can throw after registering the token. Always undo our token.
                        acquired = true
                        p.acquire(token)
                    }
                    // UI barrier observes lifecycle startup; worker barrier then observes its refresh.
                    3 -> if (!stopped()) value = p.perform()
                    // Public wrapper stays on UI; stage 5 follows its tile-worker dispatch.
                    4 -> if (!stopped()) p.submitOnUi?.invoke()
                    6 -> p.release(token)
                }
            } catch (error: Throwable) {
                record(error)
                // Acquisition may fail after posting lifecycle startup. Preserve both startup
                // barriers even on failure; the business stages will be skipped. A public wrapper
                // may likewise throw after posting its action, so keep its dispatch barrier too.
                when (stage) {
                    0 -> enqueue(1)
                    3, 4 -> enqueue(5)
                    else -> cleanupFailed(stage)
                }
                return
            }
            if (stage == 8) finish()
            else if (stage == 3 && p.submitOnUi == null) enqueue(5)
            else enqueue(stage + 1)
        }
        private fun cleanupFailed(stage: Int) {
            // Retain the plan, token and lease. A failed unregistration is not a drained request.
            result.completeExceptionally(synchronized(this) { retryStage = stage; requireNotNull(failure) })
        }
        private fun finish() {
            synchronized(this) {
                if (terminal || releasing || releaseFailed) return
                releasing = true
            }
            val answer = value
            try { requireNotNull(lease).close() }
            catch (releaseError: Throwable) {
                record(releaseError)
                synchronized(this) { releasing = false; releaseFailed = true }
                // An AutoCloseable failure has no general retry contract. Keep the exact owner,
                // lease and failure, including its capacity; close() must not replay it blindly.
                result.completeExceptionally(synchronized(this) { requireNotNull(failure) })
                return
            }
            val error = synchronized(this) {
                terminal = true; releasing = false
                plan = null; value = null; lease = null
                failure
            }
            try {
                if (error == null) {
                    @Suppress("UNCHECKED_CAST")
                    result.complete(answer as T)
                } else result.completeExceptionally(error)
            } finally {
                // Completion notification is part of this request. Release its reservation
                // only after synchronous observers return, including on exceptional results.
                synchronized(lock) { requests.remove(this); completeDrain() }
            }
        }
    }

    fun <T> submit(plan: Plan<T>): Request<T> {
        // Reserve before calling external retain code. Full/closed admission cannot create a
        // lease whose failed rollback would have no request owner. One entry per request even
        // when the retain provider returns the same lease object on repeated calls.
        val request = synchronized(lock) {
            if (closed) throw RejectedExecutionException("磁贴请求入口已关闭")
            if (requests.size >= capacity) throw RejectedExecutionException("磁贴请求队列已满")
            Request(plan).also { requests += it }
        }
        request.start()
        return request
    }

    fun <T> execute(plan: Plan<T>, timeoutMs: Long = 5_000): T {
        val request = submit(plan)
        return try { request.result.get(timeoutMs, TimeUnit.MILLISECONDS) }
        catch (error: ExecutionException) { throw (error.cause ?: error) }
        finally { request.cancel() }
    }
    val idle: Boolean get() = synchronized(lock) { requests.isEmpty() }
    private fun completeDrain() { if (closed && requests.isEmpty()) drained.complete(Unit) }
    override fun close() {
        val pending = synchronized(lock) { closed = true; requests.toList().also { completeDrain() } }
        pending.forEach { it.cancel(); it.retryCleanup() }
    }
    fun awaitClosed(timeoutMs: Long): Boolean = try {
        drained.get(timeoutMs, TimeUnit.MILLISECONDS); true
    } catch (_: TimeoutException) { false }
}
