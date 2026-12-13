package com.hewei.hukori.runtime

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** Lazy serial event lane, bounded by queued/in-flight bytes as well as item count. */
class BoundedEventWorker<T>(name: String, private val itemLimit: Int, private val byteLimit: Long,
    private val consume: (T) -> Unit, private val failure: (Throwable) -> Unit) : AutoCloseable {
    private val lock = Any()
    private var bytes = 0L
    private var count = 0
    private var closed = false
    val overflow = AtomicLong()
    private val executor = ThreadPoolExecutor(0, 1, 30, TimeUnit.SECONDS, ArrayBlockingQueue(itemLimit),
        { r -> Thread(r, name).apply { isDaemon = true } })
    private inner class Item(val value: T, val size: Long) : Runnable {
        override fun run() {
            try { if (!synchronized(lock) { closed }) consume(value) }
            catch (error: Throwable) { runCatching { failure(error) } }
            finally { release() }
        }
        fun release() = synchronized(lock) { count--; bytes -= size }
    }
    fun offer(value: T, size: Long): Boolean {
        val item = synchronized(lock) {
            if (closed || size < 0 || size > byteLimit || count >= itemLimit || bytes + size > byteLimit) {
                overflow.incrementAndGet(); return false
            }
            bytes += size; count++; Item(value, size)
        }
        return try { executor.execute(item); true } catch (_: java.util.concurrent.RejectedExecutionException) {
            item.release(); overflow.incrementAndGet(); false
        }
    }
    fun idle() = synchronized(lock) { count == 0 }
    fun retainedBytes() = synchronized(lock) { bytes }
    override fun close() {
        synchronized(lock) { closed = true }
        executor.shutdownNow().forEach { (it as BoundedEventWorker<*>.Item).release() }
    }
    fun awaitClosed(timeoutMillis: Long) = executor.awaitTermination(timeoutMillis, TimeUnit.MILLISECONDS)
}
