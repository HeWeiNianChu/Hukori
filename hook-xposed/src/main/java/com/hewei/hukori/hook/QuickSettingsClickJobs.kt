package com.hewei.hukori.hook

import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy

/** Observes borrowed Job termination. No start/cancel/resume operation is exposed. */
internal class QuickSettingsClickJobs(m: SystemBarMembers) {
    private val job = m.type("kotlinx.coroutines.Job")
    private val function = m.type("kotlin.jvm.functions.Function1")
    private val completion = m.method(job.name, "invokeOnCompletion", "kotlinx.coroutines.DisposableHandle", function.name)
    private val dispose = m.method("kotlinx.coroutines.DisposableHandle", "dispose", "void")
    private val unit = requireNotNull(m.field("kotlin.Unit", "INSTANCE").get(null))
    private val parent = m.optional(job.name, "getParent", job.name)
    // The retained Android16 R8 build eliminates Job.getParent and retains this exact path.
    private val parentHandle = if (parent == null) m.field("kotlinx.coroutines.JobSupport", "_parentHandle", "kotlinx.atomicfu.AtomicRef") else null
    private val atomicValue = parentHandle?.let { m.field("kotlinx.atomicfu.AtomicRef", "value", "java.lang.Object") }
    private val childHandle = if (parent == null) m.type("kotlinx.coroutines.ChildHandleNode") else null
    private val childParent = childHandle?.let { m.method(it.name, "getParent", job.name) }

    fun parent(value: Any): Any {
        require(job.isInstance(value)) { "磁贴原生产任务归属不匹配" }
        val answer = if (parent != null) parent.call(value) else {
            val handle = atomicValue!!.get(parentHandle!!.get(value))
            check(childHandle!!.isInstance(handle)) { "磁贴原通道父任务已脱离或契约不匹配" }
            childParent!!.call(handle)
        }
        return requireNotNull(answer) { "磁贴原通道父任务缺失" }.also { check(job.isInstance(it)) }
    }

    inner class Watch(private var changed: (() -> Unit)?) : AutoCloseable {
        private var handle: Any? = null
        private var registered = false
        private var stopping = false
        private var callbacks = 0
        private var disposing = false
        private var disposed = false
        private var seen = false
        private var cause: Throwable? = null
        private var fault: Throwable? = null
        val completed: Boolean get() = synchronized(this) { registered && seen && callbacks == 0 && fault == null }
        val failure: Throwable? get() = synchronized(this) { fault }
        val outcome: Throwable? get() = synchronized(this) { cause }
        val released: Boolean get() = synchronized(this) { disposed && callbacks == 0 }

        fun attach(value: Any) {
            require(job.isInstance(value)) { "磁贴原任务加载归属不匹配" }
            val listener = Proxy.newProxyInstance(function.classLoader, arrayOf(function)) { self, method, args ->
                when (method.name) {
                    "equals" -> self === args?.get(0)
                    "hashCode" -> System.identityHashCode(self)
                    "toString" -> "Hukori borrowed click job observer"
                    "invoke" -> {
                        val notify = synchronized(this) {
                            if (stopping) null else { callbacks++; seen = true; cause = args?.get(0) as? Throwable; changed }
                        }
                        if (notify != null) {
                            try { notify() } catch (error: Throwable) { synchronized(this) { fault = error } }
                            finally { synchronized(this) { callbacks-- } }
                            // Wake again AFTER the actual callback exits our state use.
                            try { notify() } catch (error: Throwable) { synchronized(this) { fault = error } }
                        }
                        unit
                    }
                    else -> error("Unexpected borrowed Job callback: ${method.name}")
                }
            }
            try { handle = requireNotNull(completion.call(value, listener)) }
            catch (error: Throwable) { synchronized(this) { fault = error }; throw error }
            finally { synchronized(this) { registered = true }; changed?.invoke() }
        }
        override fun close() {
            val selected = synchronized(this) {
                if (disposed || disposing) return
                check(registered && fault == null) { "磁贴原任务观察注册或回调未确认" }
                stopping = true
                if (callbacks != 0) return
                disposing = true
                requireNotNull(handle)
            }
            try { dispose.call(selected) }
            catch (error: Throwable) { synchronized(this) { fault = error; disposing = false }; throw error }
            synchronized(this) { disposed = true; disposing = false; handle = null; changed = null }
        }
    }
    fun watch(changed: () -> Unit): Watch = Watch(changed)
}

private fun Method.call(receiver: Any?, vararg args: Any?): Any? = try { invoke(receiver, *args) }
catch (error: InvocationTargetException) { throw error.targetException }
