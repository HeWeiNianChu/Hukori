package com.hewei.hukori.screentools.worker.ocr

import java.util.concurrent.CancellationException

/**
 * Cancellation handle for a single OCR request.
 *
 * The IPC handler can cancel a request from another thread without closing native or remote
 * extension resources underneath an active call. Future OCR extension providers can attach a
 * termination hook via [onCancel].
 */
internal class OcrRequest : AutoCloseable {
    @Volatile
    var isCancelled = false
        private set

    @Volatile
    private var closed = false

    private val cancelHooks = ArrayList<() -> Unit>()

    fun ensureActive() {
        if (isCancelled || closed) throw CancellationException("OCR request cancelled")
    }

    @Synchronized
    fun onCancel(hook: () -> Unit) {
        if (isCancelled || closed) {
            hook()
            return
        }
        cancelHooks.add(hook)
    }

    @Synchronized
    fun cancel() {
        if (isCancelled) return
        isCancelled = true
        val hooks = cancelHooks.toList()
        cancelHooks.clear()
        hooks.forEach { hook -> runCatching(hook) }
    }

    @Synchronized
    override fun close() {
        closed = true
        cancelHooks.clear()
    }
}
