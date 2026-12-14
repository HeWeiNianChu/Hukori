package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** No input was submitted because an editable, guarded target could not be acquired. */
class InputTargetUnavailable(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

fun interface InputTargetGuard { fun isReady(token: RunToken): Boolean }

/**
 * One latest snapshot, driven only by the initial read and real screen events.
 * The input worker checks Activity identity; the shared screen callback never
 * waits for ATM/Binder or holds an application source on behalf of this action.
 */
class InputTargetSnapshots(private val clock: () -> Long = System::nanoTime) : AutoCloseable {
    private var latest: ScreenSnapshot? = null
    private var stamp = Long.MIN_VALUE
    private var wake = CompletableFuture<Unit>()
    private var closed = false
    fun publish(snapshot: ScreenSnapshot) {
        val signal = synchronized(this) {
            if (closed || snapshot.capturedNanos < stamp) return
            stamp = snapshot.capturedNanos
            latest = snapshot
            wake
        }
        signal.complete(Unit)
    }
    fun await(spec: InputTargetSpec, editable: Boolean, token: RunToken, target: InputTargetGuard): Pair<ScreenSnapshot, ScreenNode> {
        val selector = InputTargetSelector(spec)
        return awaitSelected(spec, token, target) { selector.select(it, editable) }
    }
    fun awaitSelected(spec: InputTargetSpec, token: RunToken, target: InputTargetGuard,
                      select: (ScreenSnapshot) -> ScreenNode?): Pair<ScreenSnapshot, ScreenNode> {
        val started = clock()
        val until = started + TimeUnit.MILLISECONDS.toNanos(spec.waitMs)
        // A stream of superseding events cannot extend the operation forever. Zero-wait targets
        // still allow one bounded matching window, without waiting for a new event.
        val matchingUntil = started + TimeUnit.MILLISECONDS.toNanos(maxOf(spec.waitMs, 3000))
        while (true) {
            token.check()
            val (snapshot, signal) = synchronized(this) {
                check(!closed) { "输入目标等待已结束" }
                val value = latest
                if (value != null) { latest = null; wake = CompletableFuture() }
                value to wake
            }
            if (snapshot != null) {
                select(snapshot)?.let { node ->
                    if (target.isReady(token)) {
                        token.check()
                        val current = synchronized(this) {
                            check(!closed) { "输入目标等待已结束" }
                            latest == null
                        }
                        if (current) return snapshot to node
                    }
                }
            }
            // An event received while checking focus supersedes the copied node.
            if (synchronized(this) { latest != null }) {
                if (clock() >= matchingUntil) throw InputTargetUnavailable("输入目标持续变化，未提交操作")
                continue
            }
            if (spec.waitMs == 0L) throw InputTargetUnavailable("没有匹配的输入目标或目标 Activity")
            // A new event may have arrived during the identity check. Its signal
            // is already complete, so it cannot be lost between checking and waiting.
            try { token.awaitCompletion(signal, (until - clock()).coerceAtLeast(0)) }
            catch (timeout: java.util.concurrent.TimeoutException) {
                throw InputTargetUnavailable("没有匹配的输入目标或目标 Activity", timeout)
            }
        }
    }
    override fun close() {
        val signal = synchronized(this) { closed = true; latest = null; wake }
        signal.completeExceptionally(java.util.concurrent.CancellationException("输入目标等待已结束"))
    }
}

/** Same package plus GestureEVO's exact / dynamic suffix / short class-name match. */
object ScreenToolInputTarget {
    fun matches(current: AppInfoFocusedActivity?, packageName: String, activityName: String): Boolean {
        if (current?.packageName != packageName) return false
        if (activityName.isBlank()) return true
        val actual = current.activityName?.takeIf { it.isNotBlank() } ?: return false
        return actual == activityName || actual.contains(activityName) ||
            actual.substringAfterLast('.') == activityName.substringAfterLast('.')
    }
}
