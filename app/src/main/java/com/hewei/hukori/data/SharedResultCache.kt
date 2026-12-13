package com.hewei.hukori.data

import kotlinx.coroutines.*

/** A cancelled viewer does not cancel a shared read; failed reads remain retryable. */
internal class SharedResultCache<K, V : Any>(
    private val scope: CoroutineScope,
    private val capacity: Long,
    private val sizeOf: (V) -> Long,
) {
    private val cached = LinkedHashMap<K, V>(16, .75f, true)
    private val loading = HashMap<K, Deferred<V?>>()
    private var bytes = 0L
    @Synchronized fun peek(key: K): V? = cached[key]
    suspend fun get(key: K, load: suspend () -> V?): V? {
        val read = synchronized(this) {
            cached[key]?.let { return it }
            loading[key] ?: scope.async(start = CoroutineStart.LAZY) {
                load()?.also { value -> synchronized(this@SharedResultCache) {
                    val size = sizeOf(value)
                    if (size <= capacity) {
                        cached.put(key, value)?.let { bytes -= sizeOf(it) }
                        bytes += size
                        while (bytes > capacity) {
                            val oldest = cached.entries.iterator()
                            bytes -= sizeOf(oldest.next().value); oldest.remove()
                        }
                    }
                } }
            }.also { job ->
                loading[key] = job
                job.invokeOnCompletion { synchronized(this) { loading.remove(key, job) } }
            }
        }
        read.start()
        return read.await()
    }
}
