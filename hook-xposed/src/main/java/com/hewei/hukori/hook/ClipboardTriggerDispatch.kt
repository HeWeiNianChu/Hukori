package com.hewei.hukori.hook

import kotlinx.serialization.json.JsonElement
import java.util.ArrayDeque
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Orders clipboard commits while giving asynchronous metadata one bounded opportunity to arrive. */
internal class ClipboardTriggerDispatch(
    private val report: (Throwable) -> Unit,
    private val timeoutMillis: Long = 50,
    private val executor: ScheduledThreadPoolExecutor = ScheduledThreadPoolExecutor(1) { work ->
        Thread(work, "hukori-clipboard-events").apply {
            isDaemon = true
            uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, failure -> report(failure) }
        }
    },
) : AutoCloseable {
    private class Pending(
        val bytes: Int,
        val fallback: Map<String, JsonElement>,
        val deliver: (Map<String, JsonElement>) -> Unit,
    ) {
        var ready: Map<String, JsonElement>? = null
        var deadline: ScheduledFuture<*>? = null
    }
    private val guard = Any()
    private val pending = ArrayDeque<Pending>()
    private var retainedBytes = 0
    private var delivering = 0
    private var closed = false

    init {
        executor.setKeepAliveTime(30, TimeUnit.SECONDS)
        executor.allowCoreThreadTimeOut(true)
        executor.removeOnCancelPolicy = true
        executor.setExecuteExistingDelayedTasksAfterShutdownPolicy(false)
    }

    fun offer(bytes: Int, fallback: Map<String, JsonElement>,
        enrichment: CompletableFuture<Map<String, JsonElement>>?,
        deliver: (Map<String, JsonElement>) -> Unit,
    ): Boolean = synchronized(guard) {
        require(bytes >= 0)
        if (closed || pending.size + delivering >= 128 || bytes > 4 * 1024 * 1024 - retainedBytes) return false
        val item = Pending(bytes, fallback, deliver)
        pending.addLast(item)
        retainedBytes += bytes
        try {
            item.deadline = executor.schedule({ finish(item, item.fallback) }, timeoutMillis, TimeUnit.MILLISECONDS)
            // A late metadata future must not retain the old/new clipboard bodies after the deadline.
            val reference = java.lang.ref.WeakReference(item)
            enrichment?.whenComplete { values, failure ->
                synchronized(guard) {
                    if (!closed) reference.get()?.let { current ->
                        if (current in pending) executor.execute { finish(current, if (failure == null) values else current.fallback) }
                    }
                }
            } ?: executor.execute { finish(item, fallback) }
            true
        } catch (failure: Throwable) {
            pending.remove(item)
            retainedBytes -= bytes
            item.deadline?.cancel(false)
            report(failure)
            false
        }
    }

    private fun finish(item: Pending, values: Map<String, JsonElement>) {
        val ready = ArrayList<Pending>()
        synchronized(guard) {
            if (closed || item !in pending || item.ready != null) return
            item.ready = values
            item.deadline?.cancel(false)
            while (pending.peekFirst()?.ready != null) {
                val first = pending.removeFirst()
                delivering++
                ready.add(first)
            }
        }
        // Only this executor dispatches. Completion order cannot reorder commits, and a slow
        // provider/SQLite operation never occupies this lane or the other device-event queue.
        ready.forEach { next ->
            try {
                if (!synchronized(guard) { closed }) next.deliver(requireNotNull(next.ready))
            } catch (failure: Throwable) { report(failure) }
            finally { synchronized(guard) { retainedBytes -= next.bytes; delivering-- } }
        }
    }

    override fun close() {
        synchronized(guard) {
            closed = true
            pending.forEach { it.deadline?.cancel(false); retainedBytes -= it.bytes }
            pending.clear()
            executor.shutdown()
        }
    }

    fun awaitClosed(timeoutMillis: Long) = executor.awaitTermination(timeoutMillis, TimeUnit.MILLISECONDS)
}
