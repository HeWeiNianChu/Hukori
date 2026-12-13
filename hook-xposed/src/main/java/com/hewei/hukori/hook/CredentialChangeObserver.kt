package com.hewei.hukori.hook

/** One current-user source owns this type-only history. No credential data is retained. */
internal class CredentialHistory : AutoCloseable {
    data class Change(val change: String, val old: String, val next: String)
    private var version = 0L
    private var type: String? = null
    private var active = true

    @Synchronized fun baselineVersion() = version
    @Synchronized fun initialize(expectedVersion: Long, value: String?) {
        if (active && version == expectedVersion) type = value
    }
    @Synchronized fun commit(next: String): Change? {
        if (!active) return null
        version++
        val old = type
        type = next
        return old?.let { Change(if (next == "NONE") "REMOVE" else if (it == "NONE") "SET" else "CHANGE", it, next) }
    }
    @Synchronized override fun close() { active = false; version++; type = null }

    companion object {
        fun modernType(value: Int): String? = when (value) { -1 -> "NONE"; 1 -> "PATTERN"; 3 -> "PIN"; 4 -> "PASSWORD"; else -> null }
        fun quality(value: Int): String? = when (value) {
            0 -> "NONE"; 0x10000 -> "PATTERN"; 0x20000, 0x30000 -> "PIN"
            0x40000, 0x50000, 0x60000, 0x80000 -> "PASSWORD"; else -> null
        }
        fun legacyType(value: Int, requestedQuality: Int): String? = when (value) {
            -1 -> "NONE"; 1 -> "PATTERN"; 2 -> quality(requestedQuality)?.takeIf { it == "PIN" || it == "PASSWORD" }; else -> null
        }
    }
}

/** Correlates old public entry points with the service's synchronous success notification. */
internal class CredentialCommitObserver(
    private val history: CredentialHistory,
    private val scope: SourceEventScope,
    private val emit: (CredentialHistory.Change, Int, SourceEventScope.Stamp) -> Unit,
) {
    private class Entry(val previous: Entry?, val receiver: Any?, val user: Int?, val kind: String?, val stamp: SourceEventScope.Stamp) {
        var committed = false
    }
    private val current = ThreadLocal<Entry>()
    private fun restore(state: Any?) {
        val entry = state as? Entry ?: return
        if (entry.previous == null) current.remove() else current.set(entry.previous)
    }

    fun entry(userIndex: Int, type: (Array<Any?>) -> String?) = object : SystemEventSources.Observer {
        override fun before(receiver: Any?, args: Array<Any?>): Any {
            // An unrecognised nested request masks its parent until it returns.
            val entry = Entry(current.get(), receiver, args.getOrNull(userIndex) as? Int,
                runCatching { type(args) }.getOrNull(), scope.activeOrCapture())
            current.set(entry)
            return entry
        }
        override fun after(receiver: Any?, args: Array<Any?>, state: Any?, result: Any?, error: Throwable?) = restore(state)
        override fun cancelled(state: Any?) = restore(state)
    }

    val notification = object : SystemEventSources.Observer {
        override fun before(receiver: Any?, args: Array<Any?>): Any? = current.get()?.takeIf {
            it.receiver === receiver && receiver != null && it.user == args.getOrNull(0) && it.kind != null && !it.committed
        }
        override fun after(receiver: Any?, args: Array<Any?>, state: Any?, result: Any?, error: Throwable?) {
            val entry = state as? Entry ?: return
            if (error != null || entry.committed || !scope.owns(entry.stamp) || entry.user != entry.stamp.user) return
            entry.committed = true
            val change = history.commit(requireNotNull(entry.kind)) ?: return
            if (scope.mayPublish(entry.stamp)) emit(change, requireNotNull(entry.user), entry.stamp)
        }
    }
}
