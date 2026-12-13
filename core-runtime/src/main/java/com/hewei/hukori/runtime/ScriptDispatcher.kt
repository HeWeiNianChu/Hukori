package com.hewei.hukori.runtime

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.EmptyCoroutineContext

/** Cancelling the waiting engine worker must also interrupt the actual script thread. */
internal fun onScriptDispatcher(dispatcher: CoroutineDispatcher, token: RunToken, block: () -> Any?): Any? =
    runBlocking { runInterruptible(dispatcher) { token.check(); block() } }

/** A sequential batch already owns its dispatcher. Preserve the coroutine library's
 * interruption/cancellation scope without replacing the same context on every leaf. */
internal suspend fun onScriptDispatcherSuspending(dispatcher: CoroutineDispatcher, token: RunToken, block: () -> Any?): Any? {
    val context = if (currentCoroutineContext()[ContinuationInterceptor] == dispatcher) EmptyCoroutineContext else dispatcher
    return runInterruptible(context) { token.check(); block() }
}
