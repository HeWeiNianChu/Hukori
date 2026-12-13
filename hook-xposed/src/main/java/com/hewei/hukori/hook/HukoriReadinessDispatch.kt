package com.hewei.hukori.hook

import com.hewei.hukori.ipc.GenerationGate
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** A one-shot read, with admission held until a queued or actually running read has exited. */
internal object HukoriReadinessDispatch {
    fun <T> read(gate: GenerationGate, post: (Runnable) -> Boolean, remove: (Runnable) -> Unit,
        timeoutMillis: Long, work: () -> T): T {
        check(gate.enter()) { "runtime_reloading" }
        val state = AtomicInteger(0) // queued / running / actually exited
        val result = CompletableFuture<T>()
        val task = Runnable {
            if(state.compareAndSet(0, 1)) try { result.complete(work()) }
            catch(t: Throwable) { result.completeExceptionally(t) }
            finally { state.set(2); gate.leave() }
        }
        try {
            check(post(task)) { "readiness_dispatch_rejected" }
            return result.get(timeoutMillis, TimeUnit.MILLISECONDS)
        } finally {
            // Cancelling a running Future is not evidence of the read's physical exit.
            if(state.compareAndSet(0, 2)) { try { remove(task) } finally { gate.leave() } }
        }
    }
}
