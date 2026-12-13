package com.hewei.hukori.runtime

/** Shared by every frame in one run. Late acquisitions after run exit are immediately released. */
class ExecutionResources : AutoCloseable {
    private val resources = ArrayList<AutoCloseable>()
    private val retained = HashMap<Any, java.util.concurrent.CompletableFuture<Unit>>()
    private var closed = false
    private var releasing = 0
    private var initializing = 0
    private var closeResult: java.util.concurrent.CompletableFuture<Unit>? = null
    private var cleanupFailure: Throwable? = null
    internal val unresolvedCount: Int get() = synchronized(this) { resources.size + releasing + initializing }
    private fun releaseOwned(resource: AutoCloseable) {
        try { resource.close() }
        catch (error: Throwable) {
            synchronized(this) {
                // Preserve the failed handle. Automatic completion never retries it; only an
                // explicit close/recovery can retry, and success requires actual release.
                resources += resource
                val previous = cleanupFailure
                if (previous == null) cleanupFailure = error
                else if (previous !== error) previous.addSuppressed(error)
            }
            throw error
        } finally {
            synchronized(this) { releasing-- }
            completeIfDrained()
        }
    }
    /** Reserve under the lock; source initialization and completion waits stay outside it. */
    internal fun retain(key: Any, token: RunToken, create: () -> AutoCloseable) {
        var initialize = false
        val ready = synchronized(this) {
            check(!closed) { "本次执行已结束" }
            retained[key] ?: java.util.concurrent.CompletableFuture<Unit>().also {
                check(retained.size < 128) { "本次执行共享资源过多" }
                retained[key] = it; initializing++; initialize = true
            }
        }
        if(initialize) try {
            own(create())
            synchronized(this) { check(!closed) { "本次执行已结束" } }
            ready.complete(Unit)
        } catch(t: Throwable) {
            synchronized(this) { retained.remove(key, ready) }
            ready.completeExceptionally(t)
        } finally {
            synchronized(this) { initializing-- }
            completeIfDrained()
        }
        token.awaitCompletion(ready, (token.deadlineNanos - System.nanoTime()).coerceAtLeast(0))
    }
    fun own(resource: AutoCloseable) {
        var rejection: Throwable? = null
        val release = synchronized(this) {
            if (closed || resources.size >= 128) {
                if (!closed) rejection = IllegalStateException("本次执行临时产物过多")
                if (closed && closeResult?.isDone == true) closeResult = null
                releasing++
                true
            } else { resources += resource; false }
        }
        if (release) try { releaseOwned(resource) } catch (cleanup: Throwable) {
            val error = rejection ?: throw cleanup
            if (error !== cleanup) error.addSuppressed(cleanup)
        }
        rejection?.let { throw it }
    }
    /** Completion includes initializers admitted before close and their late resource releases. */
    internal fun closeCompletion(retryFailed: Boolean = false): java.util.concurrent.CompletableFuture<Unit> {
        val owned: List<AutoCloseable>
        val result: java.util.concurrent.CompletableFuture<Unit>
        synchronized(this) {
            val retry = closed && retryFailed && releasing == 0 && initializing == 0 && resources.isNotEmpty()
            if (retry) {
                cleanupFailure = null
                closeResult = null
            }
            result = closeResult ?: java.util.concurrent.CompletableFuture<Unit>().also { closeResult = it }
            owned = if (closed && !retry) emptyList() else {
                closed = true
                retained.clear()
                resources.toList().also { resources.clear(); releasing += it.size }
            }
        }
        // One failed resource must not prevent the other independent resources closing.
        owned.asReversed().forEach { runCatching { releaseOwned(it) } }
        completeIfDrained()
        return result
    }
    private fun completeIfDrained() {
        val result = synchronized(this) {
            if (!closed || releasing != 0 || initializing != 0) return
            (closeResult ?: return) to cleanupFailure
        }
        // Completion may retire a plan or host lease. Never run it under the resource lock.
        val failure = result.second
        if (failure == null) result.first.complete(Unit) else result.first.completeExceptionally(failure)
    }
    override fun close() {
        closeCompletion(retryFailed = true)
        synchronized(this) {
            cleanupFailure?.let { throw it }
            check(releasing == 0 && initializing == 0) { "执行资源仍在初始化或关闭" }
        }
    }
}
