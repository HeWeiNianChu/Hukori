package com.hewei.hukori.ipc

import java.util.concurrent.atomic.AtomicBoolean

/** Process-local descriptor admission, shared by image and vector-scene transports. */
internal class HukoriScreenToolBufferBudget(private val maximum: Long) {
    private var bytes = 0L
    val retained: Long get() = synchronized(this) { bytes }
    fun reserve(size: Int): AutoCloseable {
        synchronized(this) {
            require(size > 0 && size.toLong() <= maximum - bytes) { "屏幕工具在途缓冲区超过预算" }
            bytes += size
        }
        val released = AtomicBoolean()
        return AutoCloseable {
            if (released.compareAndSet(false, true)) synchronized(this) { bytes -= size }
        }
    }
}
