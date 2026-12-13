package com.hewei.hukori.hook

import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicLong

/** Equal interest refreshes (including temporary reads) must not discard queued events. */
internal class ScreenSourceEpoch {
    private val epoch = AtomicLong()
    private var identity: Triple<Int, Any, Any>? = null
    @Synchronized fun clear() { identity = null; epoch.incrementAndGet() }
    fun get() = epoch.get()
    fun incrementAndGet() = epoch.incrementAndGet()
    @Synchronized fun configure(user: Int, interests: Any, callback: Any): Long {
        val next = Triple(user, interests, callback)
        if(identity != next) { identity = next; epoch.incrementAndGet() }
        return epoch.get()
    }
}

/** One event wait with no periodic checking and no retained list of abandoned waiters. */
internal class ScreenWindowSignal {
    private var pending: CompletableFuture<Unit>? = null
    @Synchronized fun next(): CompletableFuture<Unit> = pending ?: CompletableFuture<Unit>().also { pending = it }
    fun signal() {
        val ready = synchronized(this) { pending.also { pending = null } }
        ready?.complete(Unit)
    }
}
