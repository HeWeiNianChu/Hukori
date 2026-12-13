package com.hewei.hukori.hook

import java.util.concurrent.*

/** Bounded work on a borrowed queue. A cancelled Future is not evidence that work has exited. */
internal class SystemBarTasks(private val post: (Runnable) -> Boolean,
    private val remove: (Runnable) -> Unit, private val capacity: Int = 64) : AutoCloseable {
    private val lock = Any()
    private val tasks = HashSet<Task<*>>()
    private var closing = false
    private val drained = CompletableFuture<Unit>()
    private val running = ThreadLocal<Boolean>()
    init { require(capacity > 0) }
    inner class Task<T> internal constructor(private var block: (() -> T)?) : Runnable {
        val future = CompletableFuture<T>()
        private var posting = true
        private var started = false
        private var exited = false
        private var cancelled = false
        private var removing = false
        private var removed = false
        private var cancellationDelivered = false
        private var deliveringCancellation = false
        override fun run() {
            val work = synchronized(lock) {
                if (started || exited) return
                started = true
                if (cancelled) null else requireNotNull(block)
            }
            val previous = running.get()
            running.set(true)
            try {
                if (work != null) future.complete(work())
                else future.completeExceptionally(CancellationException("系统栏排队工作已取消"))
            }
            catch (failure: Throwable) { future.completeExceptionally(failure) }
            finally {
                if (previous == null) running.remove() else running.set(previous)
                synchronized(lock) { exited = true; block = null }
                finish()
            }
        }
        internal fun posted(accepted: Boolean) {
            synchronized(lock) { posting = false; if (!accepted) removed = true }
            if (!accepted || synchronized(lock) { cancelled }) cancelQueued()
            finish()
        }
        fun cancelQueued(): Boolean {
            val deliver = synchronized(lock) {
                if (started || exited) return false
                cancelled = true; block = null
                if (cancellationDelivered) false else {
                    cancellationDelivered = true; deliveringCancellation = true; true
                }
            }
            // Keep the owner through synchronous callbacks and queue removal, including close/post.
            if (deliver) {
                val previous = running.get(); running.set(true)
                try { future.completeExceptionally(CancellationException("系统栏排队工作已取消")) }
                finally {
                    if (previous == null) running.remove() else running.set(previous)
                    synchronized(lock) { deliveringCancellation = false }
                }
            }
            val erase = synchronized(lock) {
                if (posting || removed || removing || started) false else { removing = true; true }
            }
            if (erase) {
                try { remove(this); synchronized(lock) { removed = true } }
                finally { synchronized(lock) { removing = false }; finish() }
            } else finish()
            return true
        }
        private fun finish() {
            val complete = synchronized(lock) {
                if (!posting && !removing && !deliveringCancellation && (exited || !started && cancelled && removed)) tasks.remove(this)
                isDrained()
            }
            if (complete) drained.complete(Unit)
        }
    }
    fun <T> submit(block: () -> T): Task<T> {
        val task = synchronized(lock) {
            if (closing) throw RejectedExecutionException("系统栏工作通道已关闭")
            if (tasks.size >= capacity) throw RejectedExecutionException("系统栏工作队列已满")
            Task(block).also { tasks += it }
        }
        val accepted = try { post(task) } catch (failure: Throwable) {
            // Handler.post/Executor.execute reject before accepting the work.
            task.posted(false)
            throw failure
        }
        task.posted(accepted)
        if (!accepted) throw RejectedExecutionException("系统栏线程不可用")
        return task
    }
    /** Runs after close and actual work/callback/removal completion, never on Future cancellation alone. */
    fun whenClosed(action: () -> Unit) { drained.thenRun(action) }
    val idle: Boolean get() = synchronized(lock) { tasks.isEmpty() }
    private fun isDrained() = closing && tasks.isEmpty()
    override fun close() {
        val pending = synchronized(lock) { closing = true; tasks.toList() }
        var failure: Throwable? = null
        pending.forEach { try { it.cancelQueued() } catch (t: Throwable) { if (failure == null) failure = t else failure!!.addSuppressed(t) } }
        if (synchronized(lock) { isDrained() }) drained.complete(Unit)
        failure?.let { throw it }
    }
    fun awaitClosed(timeoutMs: Long): Boolean {
        check(running.get() != true) { "系统栏工作线程不能等待自身退出" }
        return try { drained.get(timeoutMs, TimeUnit.MILLISECONDS); true } catch (_: TimeoutException) { false }
    }
}
