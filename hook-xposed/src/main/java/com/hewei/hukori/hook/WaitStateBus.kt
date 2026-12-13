package com.hewei.hukori.hook

import com.hewei.hukori.runtime.ObservedCondition
import com.hewei.hukori.model.SystemControls
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean

/** Bounded synchronous handoff of immutable state; callbacks only enqueue into the waiting engine. */
internal class WaitStateBus {
    private class Row(val callback: (ObservedCondition) -> Unit, val failure: (Throwable) -> Unit) {
        val initial = CompletableFuture<ObservedCondition>()
    }
    private class Source { val rows = LinkedHashSet<Row>(); var latest: ObservedCondition? = null; var failure: Throwable? = null }
    private val gate = Any()
    private val sources = HashMap<String, Source>()
    class Lease(val initial: CompletableFuture<ObservedCondition>, private val release: () -> Unit) : AutoCloseable {
        private val closed = AtomicBoolean()
        override fun close() { if (closed.compareAndSet(false, true)) release() }
    }
    fun has(key: String) = synchronized(gate) { sources[key]?.rows?.isNotEmpty() == true }
    fun subscribe(key: String, failure: (Throwable) -> Unit = {}, callback: (ObservedCondition) -> Unit): Lease = synchronized(gate) {
        require(sources.size < 512 || key in sources)
        val source = sources.getOrPut(key) { Source() }
        require(source.rows.size < 128)
        val row = Row(callback, failure); source.rows += row
        source.failure?.let { row.initial.completeExceptionally(it); row.failure(it) } ?: source.latest?.let(row.initial::complete)
        Lease(row.initial) { synchronized(gate) {
            source.rows -= row
            if (source.rows.isEmpty() && sources[key] === source) sources.remove(key)
            row.initial.cancel(false)
        } }
    }
    fun publish(key: String, sample: ObservedCondition) = synchronized(gate) {
        sources[key]?.let { source ->
            source.failure = null
            source.latest = sample
            source.rows.forEach { row -> if (!row.initial.complete(sample)) row.callback(sample) }
        }
    }
    /** A read started after registration may be older than an already captured transition. */
    fun seed(key: String, sample: ObservedCondition) = synchronized(gate) {
        sources[key]?.takeIf { it.latest == null && it.failure == null }?.let { source ->
            source.latest = sample; source.rows.forEach { it.initial.complete(sample) }
        }
    }
    fun fail(key: String, error: Throwable) = failMatching({ it == key }, error)
    fun failMatching(matches: (String) -> Boolean, error: Throwable) = synchronized(gate) {
        sources.filterKeys(matches).values.forEach { source ->
            source.failure = error; source.latest = null
            // Other prerequisites may still be installing. Fail the owner immediately even
            // when this source has not seeded, instead of waiting for those prerequisites.
            source.rows.forEach { row -> row.initial.completeExceptionally(error); row.failure(error) }
        }
    }
    fun invalidate() = synchronized(gate) {
        failMatching({ true }, java.util.concurrent.CancellationException("等待状态来源已退出"))
        sources.clear()
    }
    companion object {
        fun key(user: Long, source: String) = "$user:$source"
    }
}

/** The IME process can belong to user 0 while its window is displayed to another user.
 * Preserve the trigger's existing owner filter, but sample waiting conditions for the
 * captured execution user through ImeVisibilityReader's actual displayed-user contract. */
internal class ImeObservationRoute(private val installedUser: Int, private val user: () -> Int,
    private val bus: WaitStateBus?, private val read: () -> Boolean) {
    data class Capture(val user: Int, val trigger: Boolean, val waitKey: String?)
    fun capture(display: Int, windowOwner: Int?): Capture? {
        val selected = user()
        val trigger = windowOwner == selected
        val key = if (selected == installedUser && display == 0)
            WaitStateBus.key(selected.toLong(), "ime").takeIf { bus?.has(it) == true } else null
        return if (trigger || key != null) Capture(selected, trigger, key) else null
    }
    fun publish(capture: Capture) {
        val key = capture.waitKey ?: return
        if (capture.user != installedUser || user() != installedUser || bus?.has(key) != true) return
        runCatching(read).fold({ visible ->
            bus.publish(key, ObservedCondition { node, input -> SystemControls.resolve(node, input).state(visible) })
        }, { error -> bus.fail(key, error) })
    }
}
