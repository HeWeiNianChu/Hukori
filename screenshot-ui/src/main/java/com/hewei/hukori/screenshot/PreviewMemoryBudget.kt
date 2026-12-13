package com.hewei.hukori.screenshot

import java.util.concurrent.atomic.AtomicBoolean

/** Covers queued shared memory, decode scratch and displayed thumbnails across all displays. */
class PreviewMemoryBudget(private val limit: Int = 8 * 1024 * 1024) {
    var retainedBytes: Int = 0
        private set
        @Synchronized get
    @Synchronized fun acquire(pixelBytes: Int): AutoCloseable? {
        // Decode may temporarily hold shared memory, an IntArray and the final Bitmap together.
        if (pixelBytes <= 0 || pixelBytes.toLong() * 3 > limit - retainedBytes) return null
        val cost = pixelBytes * 3
        retainedBytes += cost
        val released = AtomicBoolean()
        return AutoCloseable {
            if (released.compareAndSet(false, true)) synchronized(this) { retainedBytes -= cost }
        }
    }
}
