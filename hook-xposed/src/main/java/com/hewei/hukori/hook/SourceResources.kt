package com.hewei.hukori.hook

/** One source owns its hooks/listeners. Retirement stops admission before releasing every resource. */
internal class SourceResources : AutoCloseable {
    companion object {
        /** Do not abandon later owners when one cancellation fails. Callers retain failed owners. */
        fun closeAll(vararg resources: AutoCloseable) {
            var failure: Throwable? = null
            resources.forEach { resource ->
                try { resource.close() }
                catch (error: Throwable) {
                    if (failure == null) failure = error else if (failure !== error) failure!!.addSuppressed(error)
                }
            }
            failure?.let { throw it }
        }
    }
    val handles = ArrayList<AutoCloseable>()
    @Volatile private var active = true
    private data class Frame(val value: Any?)
    private val emptyFrame = Frame(null)
    fun observer(delegate: SystemEventSources.Observer) = object : SystemEventSources.Observer {
        override fun before(receiver: Any?, args: Array<Any?>): Any? = if (active) delegate.before(receiver, args)?.let(::Frame) ?: emptyFrame else null
        override fun after(receiver: Any?, args: Array<Any?>, state: Any?, result: Any?, error: Throwable?) {
            if (state is Frame) {
                if (active) delegate.after(receiver, args, state.value, result, error)
                else delegate.cancelled(state.value)
            }
        }
    }
    fun observer(delegate: BroadcastHookCallback.Observer) = object : BroadcastHookCallback.Observer {
        override fun before(chain: io.github.libxposed.api.XposedInterface.Chain): Any? =
            if (active) delegate.before(chain)?.let(::Frame) else null
        override fun after(state: Any, result: Any?, error: Throwable?) {
            val value = (state as? Frame)?.value ?: return
            if (active) delegate.after(value, result, error) else delegate.cancelled(value)
        }
    }
    override fun close() {
        active = false
        var failure: Throwable? = null
        val failed = ArrayList<AutoCloseable>()
        handles.asReversed().forEach { resource ->
            try { resource.close() }
            catch (error: Throwable) {
                failed += resource
                if (failure == null) failure = error else if (failure !== error) failure!!.addSuppressed(error)
            }
        }
        handles.clear(); handles.addAll(failed.asReversed())
        failure?.let { throw it }
    }
}
