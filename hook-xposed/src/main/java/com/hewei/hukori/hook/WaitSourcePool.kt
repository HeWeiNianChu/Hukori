package com.hewei.hukori.hook

import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean

/** Reference counted physical sources. A successor starts only after its predecessor exits.
 * Closing/reopening a key never makes an old callback valid for the new subscribers. */
internal class WaitSourcePool(private val report: (Throwable) -> Unit) : AutoCloseable {
    class Lease(val retired: CompletableFuture<Unit>, private val release: () -> Unit) : AutoCloseable {
        private val released=AtomicBoolean()
        override fun close() { if(released.compareAndSet(false,true))release() }
    }
    internal class Source(val key: String) {
        val ready = CompletableFuture<Unit>()
        val retired = CompletableFuture<Unit>()
        val handles = SourceResources()
        var owners = 1
        var initialized = false
        var disposing = false
        @Volatile var active = true
        fun own(value: AutoCloseable) { handles.handles += value }
    }
    private val worker = ThreadPoolExecutor(2, 2, 30, TimeUnit.SECONDS, ArrayBlockingQueue(128), { work ->
        Thread(work, "hukori-wait-source").apply { isDaemon = true; uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, error -> report(error) } }
    }).apply { allowCoreThreadTimeOut(true) }
    private val gate = Any()
    private val current = LinkedHashMap<String, Source>()
    private val retained = LinkedHashSet<Source>()
    private var closed = false
    private val finished = CompletableFuture<Unit>()
    fun dispatch(work: () -> Unit) { worker.execute { try { work() } catch (t: Throwable) { report(t) } } }
    fun acquire(key: String, factory: (Source) -> Unit): Pair<CompletableFuture<Unit>, Lease> {
        var created = false
        var predecessor: Source? = null
        val source = synchronized(gate) {
            check(!closed)
            // A failed successor with no handles can retire before an older failed close.
            // Preserve that predecessor's barrier; removing the empty successor must never
            // authorize a second physical registration over a retained failed handle.
            val old = current[key] ?: retained.lastOrNull { it.key == key }
            if (old != null && old.active) { old.owners++; old }
            else {
                require(retained.size < 128) { "等待来源超过预算" }
                predecessor = old
                Source(key).also { created = true; current[key] = it; retained += it }
            }
        }
        if (created) {
            fun prepare() {
                try { dispatch {
                    try {
                        if (source.active) factory(source)
                        source.ready.complete(Unit)
                    } catch (t: Throwable) { source.ready.completeExceptionally(t) }
                    finally {
                        val dispose = synchronized(gate) { source.initialized = true; !source.active }
                        if (dispose) retire(source)
                    }
                } } catch (t: Throwable) {
                    synchronized(gate) { source.initialized = true }
                    source.ready.completeExceptionally(t)
                    if (!source.active) retire(source)
                }
            }
            val previous = predecessor
            if (previous == null) prepare()
            else previous.retired.whenComplete { _, error ->
                if (error == null) prepare()
                else {
                    source.ready.completeExceptionally(error)
                    synchronized(gate) { source.initialized = true }
                    if (!source.active) retire(source)
                }
            }
        }
        return source.ready to Lease(source.retired) {
            val dispose = synchronized(gate) {
                check(source.owners > 0); source.owners--
                if (source.owners == 0) { source.active = false; source.initialized } else false
            }
            if (dispose) retire(source)
        }
    }
    private fun retire(source: Source) {
        val accepted = synchronized(gate) {
            if (source.disposing || source.active || !source.initialized) false else { source.disposing = true; true }
        }
        if (!accepted) return
        try { dispatch {
            try {
                source.handles.close()
                synchronized(gate) {
                    retained -= source
                    if (current[source.key] === source) current.remove(source.key)
                }
                source.retired.complete(Unit)
                finishIfEmpty()
            } catch (t: Throwable) {
                synchronized(gate) { source.disposing = false }
                source.retired.completeExceptionally(t)
                report(t) // failed handles and their owner remain reachable
                if (synchronized(gate) { closed }) finished.completeExceptionally(t)
            }
        } } catch (t: Throwable) {
            synchronized(gate) { source.disposing = false }
            source.retired.completeExceptionally(t); report(t)
            if (synchronized(gate) { closed }) finished.completeExceptionally(t)
        }
    }
    private fun finishIfEmpty() {
        if (synchronized(gate) { closed && retained.isEmpty() }) { worker.shutdown(); finished.complete(Unit) }
    }
    override fun close() {
        val all = synchronized(gate) {
            closed = true
            retained.forEach { it.active = false }
            retained.filter { it.initialized }
        }
        all.forEach(::retire)
        finishIfEmpty()
    }
    fun awaitClosed(timeoutMs: Long): Boolean {
        val end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        try { finished.get(timeoutMs, TimeUnit.MILLISECONDS) } catch (_: TimeoutException) { return false }
        catch (_: ExecutionException) { return false }
        return worker.awaitTermination((end - System.nanoTime()).coerceAtLeast(0), TimeUnit.NANOSECONDS)
    }
}
