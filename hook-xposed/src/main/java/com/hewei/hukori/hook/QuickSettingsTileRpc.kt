package com.hewei.hukori.hook

import android.os.BadParcelableException
import android.os.NetworkOnMainThreadException
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.ExecutionException

/** Parcel only transports known exception types (AOSP 8/16 Parcel.writeException).
 * Keep unavailable/unknown tile results exceptional without changing the shared runtime exception.
 */
internal object QuickSettingsTileRpc {
    inline fun <T> serve(block: () -> T): T = try {
        block()
    } catch (failure: Exception) {
        throw transportFailure(failure)
    }

    @PublishedApi
    internal fun transportFailure(failure: Exception): RuntimeException {
        var cause: Throwable = failure
        // Reflection and task wrappers are transport details, not an operation result.
        // Bound the walk even if an unexpected exception graph contains a cycle.
        for (ignored in 0 until 8) {
            val next = when (cause) {
                is InvocationTargetException -> cause.targetException
                is ExecutionException -> cause.cause
                else -> null
            } ?: break
            if (next === cause) break
            cause = next
        }
        if (cause is Error) throw cause
        if (cause is InterruptedException) Thread.currentThread().interrupt()
        if (cause is SecurityException || cause is IllegalArgumentException ||
            cause is IllegalStateException || cause is NullPointerException ||
            cause is UnsupportedOperationException || cause is BadParcelableException ||
            cause is NetworkOnMainThreadException) return cause as RuntimeException
        val detail = cause.message?.take(512) ?: cause.javaClass.name.take(128)
        return IllegalStateException("磁贴请求失败：$detail", failure)
    }
}
