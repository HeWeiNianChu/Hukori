package com.hewei.hukori.screentools.worker

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.Semaphore
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Bounded independent lanes. A cancellation never frees data still used by a running job. */
internal class HukoriToolWorkPool(private val onFailure: (Throwable) -> Unit = {}) : AutoCloseable {
    private val lifecycle = Any()
    @Volatile private var closing = false
    @Volatile private var finisher: Thread? = null
    @Volatile private var released = false
    @Volatile var releaseFailure: Throwable? = null
        private set
    private var cleanup: (() -> Unit)? = null
    private val model = pool("model", 1, 4)
    private val io = pool("io", 2, 16)

    private fun report(error: Throwable) { try { onFailure(error) } catch (_: Throwable) { /* Never delegate to RuntimeInit. */ } }
    private fun thread(name: String, block: () -> Unit) = Thread(block, "hukori-screen-$name").apply {
        isDaemon = true
        uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, error -> report(error) }
    }
    private class Lane(val executor: ThreadPoolExecutor, val normal: Semaphore, val cleanup: Semaphore)
    private fun pool(name: String, workers: Int, capacity: Int): Lane {
        val ids = AtomicInteger()
        val reserved = if (name == "model") 1 else 4
        return Lane(ThreadPoolExecutor(workers, workers, 20, TimeUnit.SECONDS, ArrayBlockingQueue(capacity + reserved),
            { task -> thread("$name-${ids.incrementAndGet()}") { task.run() } }).apply { allowCoreThreadTimeOut(true) },
            Semaphore(workers + capacity), Semaphore(reserved))
    }
    private inner class Item(val work: () -> Unit, val removed: () -> Unit, val slot: Semaphore) : Runnable {
        // 0: queued (possibly dequeued but not yet started), 1: executing, 2: no longer using payload.
        private val state = AtomicInteger()
        override fun run() {
            if (!state.compareAndSet(0, 1)) return
            try { work() } catch (error: Throwable) { report(error) } finally { state.set(2); slot.release() }
        }
        fun remove(executor: ThreadPoolExecutor): Boolean {
            if (!state.compareAndSet(0, 2)) return false
            executor.remove(this)
            try { removed() } catch (error: Throwable) { report(error) } finally { slot.release() }
            return true
        }
    }
    class Ticket internal constructor(private val remove: () -> Boolean) {
        fun removeQueued(): Boolean = remove()
    }
    /** On rejection/removal the supplied callback owns cleanup, exactly once. Rejection still throws. */
    fun submit(modelWork: Boolean, work: () -> Unit, rejectedOrRemoved: () -> Unit): Ticket =
        submit(modelWork, false, work, rejectedOrRemoved)
    /** Reserved slots guarantee that full user queues cannot prevent session/native teardown. */
    fun submitCleanup(modelWork: Boolean, work: () -> Unit, rejectedOrRemoved: () -> Unit): Ticket =
        submit(modelWork, true, work, rejectedOrRemoved)
    private fun submit(modelWork: Boolean, maintenance: Boolean, work: () -> Unit, removed: () -> Unit): Ticket {
        val lane = if (modelWork) model else io
        val slot = if (maintenance) lane.cleanup else lane.normal
        if (closing || !slot.tryAcquire()) {
            try { removed() } catch (error: Throwable) { report(error) }
            throw RejectedExecutionException("屏幕工具队列已满或正在退出")
        }
        val executor = lane.executor
        val item = Item(work, removed, slot)
        try { executor.execute(item) }
        catch (error: RejectedExecutionException) { item.remove(executor); throw error }
        return Ticket { item.remove(executor) }
    }
    /** Sessions cancel their queued requests first. Remaining accepted work drains before teardown. */
    fun shutdown(afterModel: () -> Unit = {}) {
        synchronized(lifecycle) {
            if (closing) return
            closing = true
            cleanup = afterModel
            model.executor.shutdown()
            io.executor.shutdown()
            startFinisher()
        }
    }
    private fun startFinisher() {
        finisher = thread("retirement") {
            // Interruption is not a terminal event. Continue this same event wait, never poll state.
            var interrupted = false
            try {
                for (executor in listOf(model.executor, io.executor)) {
                    while (true) {
                        try { check(executor.awaitTermination(Long.MAX_VALUE, TimeUnit.NANOSECONDS)); break }
                        catch (_: InterruptedException) { interrupted = true }
                    }
                }
                cleanup?.invoke()
                synchronized(lifecycle) { cleanup = null; releaseFailure = null; released = true }
            } catch (error: Throwable) {
                releaseFailure = error
                report(error) // Keep cleanup and the owner for an explicit retry, not a timer.
            } finally { if (interrupted) Thread.currentThread().interrupt() }
        }.also(Thread::start)
    }
    /** Only called by a concrete close/recovery request, after the previous finisher really exited. */
    fun retryCleanup(): Boolean = synchronized(lifecycle) {
        if (!closing || released || finisher?.isAlive == true || releaseFailure == null) return false
        startFinisher()
        true
    }
    override fun close() = shutdown()
    fun awaitClosed(timeoutMs: Long): Boolean {
        require(timeoutMs >= 0)
        val thread = finisher ?: return false
        if (thread === Thread.currentThread()) return false
        if (timeoutMs > 0) thread.join(timeoutMs)
        return !thread.isAlive && released
    }
}
