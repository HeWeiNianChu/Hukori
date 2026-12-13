package com.hewei.hukori.hook

import com.hewei.hukori.runtime.RunToken
import com.hewei.hukori.runtime.awaitCompletion
import java.util.concurrent.CompletableFuture

/** Cleanup must attempt every owned value even if one release fails. */
internal fun <T> releaseScreenNodes(nodes: Collection<T>, release: (T) -> Unit) {
    val seen = java.util.IdentityHashMap<T, Boolean>()
    nodes.forEach { if(seen.put(it, true) == null) runCatching { release(it) } }
}

/** Local callbacks borrow their input; transfer only successfully cloned nodes. */
internal fun <T> copyScreenNodes(nodes: Collection<T>, copy: (T) -> T, release: (T) -> Unit): List<T> {
    val owned = ArrayList<T>(nodes.size)
    try { nodes.forEach { owned += copy(it) }; return owned }
    catch(t: Throwable) { releaseScreenNodes(owned, release); throw t }
}

/** Capture-owned optional prefetch. Dropped entries can still be read normally by node ID. */
internal class ScreenNodeBuffer<T>(private val key: (T) -> Long, private val size: (T) -> Long,
    private val release: (T) -> Unit, private val maxNodes: Int = 256, private val maxBytes: Long = 1024 * 1024) : AutoCloseable {
    init { require(maxNodes > 0 && maxBytes > 0) }
    private fun discard(node: T) { runCatching { release(node) } }
    private val values = LinkedHashMap<Long, Pair<T, Long>>()
    private var bytes = 0L
    private var closed = false
    @Synchronized fun offer(nodes: List<T>) {
        nodes.forEach { node ->
            if(closed) discard(node) else {
                val id: Long; val weight: Long
                try { id = key(node); weight = size(node).coerceAtLeast(1) }
                catch(_: Exception) { discard(node); return@forEach }
                if(values[id]?.first === node) return@forEach
                values.remove(id)?.let { bytes -= it.second; discard(it.first) }
                if(weight > maxBytes || values.size >= maxNodes || weight > maxBytes - bytes) discard(node)
                else { values[id] = node to weight; bytes += weight }
            }
        }
    }
    @Synchronized fun take(id: Long): T? = values.remove(id)?.also { bytes -= it.second }?.first
    @Synchronized fun retainedNodes() = values.size
    @Synchronized fun retainedBytes() = bytes
    @Synchronized override fun close() {
        if(closed) return
        closed = true
        val owned = values.values.map { it.first }; values.clear(); bytes = 0
        releaseScreenNodes(owned, release)
    }
}

/** One primary response; optional prefetch has no terminal/empty callback on Android 12. */
internal class ScreenNodeReply<T>(private val request: Int, private val release: (T) -> Unit,
    private val prefetch: ScreenNodeBuffer<T>?) : AutoCloseable {
    private val ready = CompletableFuture<Unit>()
    private var result: List<T>? = null
    private var primaryReceived = false
    private var abandoned = false
    @Synchronized fun receive(nodes: List<T>, received: Int, isPrefetch: Boolean = false) {
        if(received != request || abandoned || (!isPrefetch && primaryReceived)) { releaseScreenNodes(nodes, release); return }
        if(isPrefetch) {
            if(prefetch == null) releaseScreenNodes(nodes, release) else prefetch.offer(nodes)
        } else {
            primaryReceived = true
            result = nodes
            ready.complete(Unit)
        }
    }
    @Synchronized fun fail(error: Throwable) {
        abandoned = true
        result?.let { releaseScreenNodes(it, release) }; result = null
        ready.completeExceptionally(error)
    }
    fun await(token: RunToken, remainingNanos: Long): List<T> {
        token.awaitCompletion(ready, remainingNanos)
        return synchronized(this) {
            token.check()
            check(!abandoned) { "节点请求已经结束" }
            requireNotNull(result).also { result = null }
        }
    }
    /** Successful reads leave only optional capture-owned prefetch available; no node list retained. */
    @Synchronized override fun close() {
        abandoned = true
        val owned = result; result = null
        ready.cancel(false)
        owned?.let { releaseScreenNodes(it, release) }
    }
}

/** Consume one owned primary batch. Optional entries can be dropped and read again by ID. */
internal fun <T> selectScreenNode(nodes: List<T>, requested: Long, root: Boolean, key: (T) -> Long,
    buffer: ScreenNodeBuffer<T>, release: (T) -> Unit): T? {
    val selected = try { if(root) nodes.firstOrNull() else nodes.firstOrNull { key(it) == requested } }
    catch(t: Throwable) { releaseScreenNodes(nodes, release); throw t }
    buffer.offer(nodes.filter { it !== selected })
    return selected
}
