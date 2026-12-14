package com.hewei.hukori.data

import android.os.Process
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Invalidations carry no state: one pending notification covers all intervening changes. */
internal class PeerReadyNotifier(name: String = "hukori-peer-ready", private val notify: () -> Unit) : AutoCloseable {
    private val worker = ThreadPoolExecutor(0, 1, 15, TimeUnit.SECONDS, ArrayBlockingQueue(1),
        { task ->
            Thread({
                runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) }
                task.run()
            }, name).apply { isDaemon = true }
        })
    private val notification = Runnable { runCatching(notify) }

    fun signal() {
        try { worker.execute(notification) }
        catch (_: RejectedExecutionException) {
            // The single pending invalidation will make observers re-read the current Binder.
        }
    }

    override fun close() { worker.shutdownNow() }
    fun awaitClosed(timeoutMillis: Long) = worker.awaitTermination(timeoutMillis, TimeUnit.MILLISECONDS)
}
