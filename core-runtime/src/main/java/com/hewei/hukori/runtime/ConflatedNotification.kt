package com.hewei.hukori.runtime

import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Coalesce bursts, but deliver a change that arrives during the previous callback as well. */
class ConflatedNotification(private val executor: Executor, private val deliver: () -> Unit) {
    private val version = AtomicLong()
    private val scheduled = AtomicBoolean()
    fun signal() { version.incrementAndGet(); schedule() }
    private fun schedule() {
        if (!scheduled.compareAndSet(false, true)) return
        try {
            executor.execute {
                var delivered = -1L
                try {
                    do { delivered = version.get(); deliver() } while (delivered != version.get())
                } finally {
                    scheduled.set(false)
                    if (delivered != version.get()) schedule()
                }
            }
        } catch (_: RejectedExecutionException) { scheduled.set(false) }
    }
}
