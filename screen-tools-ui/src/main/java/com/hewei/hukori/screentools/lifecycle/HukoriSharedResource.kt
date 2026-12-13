package com.hewei.hukori.screentools.lifecycle

/** A handle is an owner, not a route for reviving a released owner through another handle. */
class HukoriSharedResource<T : Any> private constructor(private val state: State<T>) : AutoCloseable {
    private class State<T : Any>(val dispose: (T) -> Unit, var value: T?) {
        var owners = 1
        var disposing = false
        var failure: Throwable? = null
    }
    private var closed = false
    val valueOrNull: T? get() = synchronized(state) { if (closed) null else state.value }
    val isReleased: Boolean get() = synchronized(state) { state.value == null }
    val releaseFailure: Throwable? get() = synchronized(state) { state.failure }
    fun acquire(): HukoriSharedResource<T>? = synchronized(state) {
        if (closed || state.owners == 0 || state.value == null) null
        else { check(state.owners < Int.MAX_VALUE); state.owners++; HukoriSharedResource(state) }
    }
    override fun close() {
        val value = synchronized(state) {
            if (!closed) { closed = true; state.owners-- }
            if (state.owners != 0 || state.disposing) return
            state.value?.also { state.disposing = true } ?: return
        }
        // No shared lock surrounds a platform/native release. A failed release remains owned
        // by this closed handle and can be retried explicitly; acquire() cannot resurrect it.
        try {
            state.dispose(value)
            synchronized(state) { state.value = null; state.failure = null }
        } catch (failure: Throwable) {
            synchronized(state) { state.failure = failure }
            throw failure
        } finally { synchronized(state) { state.disposing = false } }
    }
    companion object {
        fun <T : Any> own(value: T, dispose: (T) -> Unit): HukoriSharedResource<T> = HukoriSharedResource(State(dispose, value))
    }
}

/** Byte reservations charge an image once; acquired handles share its reservation. */
class HukoriResourceBudget(val limit: Long) {
    init { require(limit > 0) }
    private var used = 0L
    val retainedBytes get() = synchronized(this) { used }
    fun reserve(bytes: Long): AutoCloseable {
        require(bytes > 0)
        synchronized(this) { require(bytes <= limit - used) { "屏幕工具图片内存已达到上限，请先关闭不再需要的图片" }; used += bytes }
        return object : AutoCloseable {
            private var open = true
            override fun close() = synchronized(this@HukoriResourceBudget) { if (open) { open = false; used -= bytes } }
        }
    }
}
