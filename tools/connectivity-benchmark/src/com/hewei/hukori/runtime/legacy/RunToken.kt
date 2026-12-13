// Frozen RunToken at b34a28b, unchanged benchmark companion.
package com.hewei.hukori.runtime.legacy
import com.hewei.hukori.runtime.DeadlineExceeded
import java.util.concurrent.CancellationException
class RunToken @JvmOverloads constructor(val jsAccelerationEnabled: Boolean = false) {
    var executionScope: Long = -1
        internal set
    internal val nativeSamples = HashMap<Any, Any>()
    internal var nativeCondition = false
    private class CancellationListener(callback: () -> Unit) {
        private val callback = java.util.concurrent.atomic.AtomicReference<(() -> Unit)?>(callback)
        fun notifyCancellation() { callback.getAndSet(null)?.invoke() }
        fun clear() { callback.set(null) }
    }
    // Allocated only for an event wait. Ordinary execution tokens retain no listener collection.
    private var cancellationListeners: MutableSet<CancellationListener>? = null
    @Volatile var cancelled = false
        set(value) {
            val listeners = synchronized(this) {
                field = value
                if(value) cancellationListeners?.toList().also { cancellationListeners = null } else null
            }
            listeners?.forEach { runCatching { it.notifyCancellation() } }
        }
    internal fun onCancellation(callback: () -> Unit): AutoCloseable {
        val listener = CancellationListener(callback)
        val notify = synchronized(this) {
            if(cancelled) true else {
                val listeners = cancellationListeners ?: LinkedHashSet<CancellationListener>().also { cancellationListeners = it }
                listeners += listener; false
            }
        }
        if(notify) listener.notifyCancellation()
        return AutoCloseable {
            listener.clear()
            synchronized(this) {
                cancellationListeners?.let { it.remove(listener); if(it.isEmpty()) cancellationListeners = null }
            }
        }
    }
    @Volatile var deadlineNanos = Long.MAX_VALUE
    fun check() {
        if (cancelled || Thread.currentThread().isInterrupted) throw CancellationException("执行已取消")
        if (System.nanoTime() >= deadlineNanos) throw DeadlineExceeded()
    }
}
