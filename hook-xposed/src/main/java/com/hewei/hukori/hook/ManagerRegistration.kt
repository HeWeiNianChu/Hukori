package com.hewei.hukori.hook

import com.hewei.hukori.ipc.GenerationGate
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** A real connection event invalidates the registration; one queued demand covers a burst. */
internal class ManagerRegistration(
    private val gate: GenerationGate,
    private val register: () -> Unit,
    private val failed: (Throwable) -> Unit
) : AutoCloseable {
    @Volatile private var closed = false
    private val worker = ThreadPoolExecutor(0, 1, 15, TimeUnit.SECONDS, ArrayBlockingQueue(1),
        { task -> Thread(task, "hukori-manager").apply { isDaemon = true } })
    private val registration = Runnable {
        if (!closed && gate.enter()) try {
            // A pending event survives an in-flight registration, including its failure.
            if (!closed) try { register() } catch (error: Throwable) { runCatching { failed(error) } }
        } finally { gate.leave() }
    }

    fun request() {
        if (closed) return
        try { worker.execute(registration) }
        catch (_: RejectedExecutionException) {
            // A full queue already contains a demand; shutdown owns terminal rejection.
        }
    }

    override fun close() {
        closed = true
        // Do not interrupt a Provider call or claim that its resources have been released.
        worker.shutdown()
    }

    fun awaitClosed(timeoutMillis: Long): Boolean = worker.awaitTermination(timeoutMillis, TimeUnit.MILLISECONDS)
}
