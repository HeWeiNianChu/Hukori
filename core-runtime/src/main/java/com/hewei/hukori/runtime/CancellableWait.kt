package com.hewei.hukori.runtime

import java.util.concurrent.CancellationException
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Wake an interruptible wait on cancellation, without polling or interrupting a reused worker. */
internal fun <T> RunToken.interruptibleWait(block: () -> T): T {
    check()
    val waiter = Thread.currentThread()
    val gate = Any()
    var waiting = true
    var interruptedByToken = false
    val registration = onCancellation {
        synchronized(gate) {
            if(waiting) { interruptedByToken = true; waiter.interrupt() }
        }
    }
    try {
        check()
        return block()
    } catch(e: InterruptedException) {
        if(!cancelled) waiter.interrupt()
        throw CancellationException("执行已取消").also { it.initCause(e) }
    } finally {
        synchronized(gate) {
            waiting = false
            if(interruptedByToken) Thread.interrupted()
        }
        registration.close()
    }
}

internal fun RunToken.remainingWaitNanos(maximum: Long = Long.MAX_VALUE): Long {
    check()
    return minOf(maximum, if(deadlineNanos == Long.MAX_VALUE) Long.MAX_VALUE else
        (deadlineNanos - System.nanoTime()).coerceAtLeast(0))
}

/** A single completion wait. Cancellation never cancels work already executing in the platform. */
fun <T> RunToken.awaitCompletion(task: Future<T>, maximumNanos: Long = Long.MAX_VALUE): T = interruptibleWait {
    val remaining = remainingWaitNanos(maximumNanos)
    try {
        (if(remaining == Long.MAX_VALUE) task.get() else task.get(remaining, TimeUnit.NANOSECONDS))
            .also { check() }
    } catch(e: TimeoutException) { check(); throw e }
}

/** Acquire a resource ordering gate with the same cancellation/deadline contract as completion waits. */
fun <T> RunToken.withExecutionLock(lock: java.util.concurrent.locks.ReentrantLock, block: () -> T): T {
    interruptibleWait {
        if(!lock.tryLock(remainingWaitNanos(), TimeUnit.NANOSECONDS)) throw DeadlineExceeded()
    }
    try { check();return block() } finally { lock.unlock() }
}
