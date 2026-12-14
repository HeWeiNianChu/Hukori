package com.hewei.hukori.runtime

import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** A pending external action owns its cancellation; awaiting never occupies an engine worker. */
class PendingAction(
    val future: CompletableFuture<Any?>,
    /** Present only when the producer supplies a separate, actual resource retirement barrier. */
    val retirement: CompletableFuture<Unit>?,
    private val cancel: () -> Unit,
) {
    constructor(future: CompletableFuture<Any?>, cancel: () -> Unit) : this(future, null, cancel)
    private val cancelled = AtomicBoolean()
    suspend fun await(): Any? {
        val resumed = suspendCancellableCoroutine<Any?> { continuation ->
        continuation.invokeOnCancellation { if(cancelled.compareAndSet(false,true)) cancel() }
        future.whenComplete { value,error ->
            if(error == null) continuation.resume(value, onCancellation = { _, abandoned, _ -> (abandoned as? ResumedActionResult)?.close() })
            else continuation.resumeWithException(if(error is CompletionException) error.cause ?: error else error)
        }
        }
        return if(resumed is ResumedActionResult) try { resumed.value } finally { resumed.close() } else resumed
    }
}
