package com.hewei.hukori.hook

/** Capture identity travels from an event's entrance through after callbacks and queued work. */
internal class SourceEventScope(private val user: () -> Int, private val revision: () -> Long,
    private val clock: () -> Long = System::nanoTime) {
    data class Stamp internal constructor(internal val owner: Any, val user: Int, val revision: Long, val nanos: Long,
        internal val selections: Map<String, Any>? = null)
    private data class Capture(val stamp: Stamp, val value: Any?)
    @Volatile private var owner = Any()
    private val current = ThreadLocal<Stamp>()
    @Volatile private var selections: Map<String, Any>? = null
    /** Retained providers keep their identity when unrelated consumers are added or removed. */
    fun select(keys: Set<String>) {
        val previous = selections.orEmpty()
        selections = keys.associateWith { previous[it] ?: Any() }
    }

    fun capture(): Stamp {
        // Read ownership before invoking suppliers: a concurrent retirement must not give an
        // already-started capture the replacement owner's identity.
        val capturedOwner = owner
        val capturedSelections = selections
        return Stamp(capturedOwner, user(), revision(), clock(), capturedSelections)
    }
    fun activeOrCapture() = current.get() ?: capture()
    fun owns(stamp: Stamp) = stamp.owner === owner && stamp.user == user()
    fun owns(stamp: Stamp, key: String) = owns(stamp) &&
        ((stamp.selections == null && selections == null) || stamp.selections?.get(key)?.let { it === selections?.get(key) } == true)
    fun mayPublish(stamp: Stamp) = owns(stamp) && stamp.revision == revision()
    fun invalidate() { owner = Any() }

    private inline fun <T> during(stamp: Stamp, action: () -> T): T {
        val previous = current.get()
        current.set(stamp)
        try { return action() }
        finally { if (previous == null) current.remove() else current.set(previous) }
    }
    fun observer(delegate: SystemEventSources.Observer) = object : SystemEventSources.Observer {
        override fun before(receiver: Any?, args: Array<Any?>): Any {
            val stamp = capture()
            return Capture(stamp, during(stamp) { delegate.before(receiver, args) })
        }
        override fun after(receiver: Any?, args: Array<Any?>, state: Any?, result: Any?, error: Throwable?) {
            val capture = state as? Capture ?: return
            if (owns(capture.stamp)) during(capture.stamp) { delegate.after(receiver, args, capture.value, result, error) }
            else delegate.cancelled(capture.value)
        }
        override fun cancelled(state: Any?) { (state as? Capture)?.let { delegate.cancelled(it.value) } }
    }
}
