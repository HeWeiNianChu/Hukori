package com.hewei.hukori.validation

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit

/** Executor termination precedes the last Thread.run return; retain and join actual workers. */
internal class CapabilityOwnedThreads {
    private val threads = CopyOnWriteArrayList<Thread>()
    fun factory(name: String) = ThreadFactory { work ->
        Thread(work, name).also(threads::add)
    }
    /** Call after shutting down and awaiting the associated executors, never on their worker. */
    fun awaitExited(timeoutMs: Long): Boolean {
        require(timeoutMs >= 0)
        check(threads.none { it === Thread.currentThread() }) { "Cannot wait for this test worker itself" }
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        var exited = true
        for (thread in threads) {
            if (thread.isAlive) TimeUnit.NANOSECONDS.timedJoin(thread, (deadline - System.nanoTime()).coerceAtLeast(0))
            exited = !thread.isAlive && exited
        }
        return exited
    }
}
