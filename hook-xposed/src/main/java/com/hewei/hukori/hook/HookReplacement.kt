package com.hewei.hukori.hook

import com.hewei.hukori.runtime.HookMethodKey
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method
import java.lang.reflect.Constructor
import java.lang.reflect.Executable
import java.util.concurrent.CopyOnWriteArrayList

/** Shared by production and the isolated API 102 lifecycle verifier. */
class HookReplacement(private val api: XposedInterface) {
    private val inherited = CopyOnWriteArrayList<XposedInterface.HookHandle>()
    private class Slot { val lock = Any(); var users = 0 }
    private val slots = HashMap<Executable, Slot>()
    internal val retainedHandles: Int get() = inherited.size
    internal val pendingTargets: Int get() = synchronized(slots) { slots.size }

    // Management locks never surround framework work. Equal default-method copies may share a
    // lock, but matching below uses their real dispatch identity and never merges their hooks.
    private fun <T> locked(target: Executable, work: () -> T): T {
        val slot = synchronized(slots) { slots.getOrPut(target) { Slot() }.also { it.users++ } }
        try { return synchronized(slot.lock) { work() } }
        finally { synchronized(slots) { if (--slot.users == 0) slots.remove(target) } }
    }
    @Synchronized fun inherit(handles: List<XposedInterface.HookHandle>) {
        check(inherited.isEmpty())
        inherited.addAll(handles)
    }
    fun install(method: Method, id: String, callback: XposedInterface.Hooker): XposedInterface.HookHandle =
        installTarget(method, id, callback) { api.hook(method) }
    /** Input interception owns admission before the ordinary policy chain. */
    fun installAtPriority(method: Method, id: String, priority: Int, callback: XposedInterface.Hooker): XposedInterface.HookHandle =
        installTarget(method, id, callback) { api.hook(method).setPriority(priority) }
    fun installConstructor(constructor: Constructor<*>, id: String, callback: XposedInterface.Hooker): XposedInterface.HookHandle =
        installTarget(constructor, id, callback) { api.hook(constructor) }

    private fun sameTarget(a: Executable, b: Executable): Boolean =
        a.declaringClass.classLoader === b.declaringClass.classLoader &&
            if (a is Method && b is Method) HookMethodKey.of(a) == HookMethodKey.of(b) else a == b

    private fun installTarget(target: Executable, id: String, callback: XposedInterface.Hooker,
        builder: () -> XposedInterface.HookBuilder): XposedInterface.HookHandle = locked(target) {
        val previous = inherited.firstOrNull { it.id == id && sameTarget(it.executable, target) }
        val handle = if (previous != null) previous.replaceHook(callback).also { inherited.remove(previous) }
            else builder().setExceptionMode(XposedInterface.ExceptionMode.PASSTHROUGH).setId(id).intercept(callback)
        ManagedHandle(handle)
    }

    /** Wrapping does not wrap callbacks: in-flight snapshots and exception mode stay in API 102. */
    private inner class ManagedHandle(private val delegate: XposedInterface.HookHandle) : XposedInterface.HookHandle {
        private var active = true
        override fun getExecutable(): Executable = delegate.executable
        override fun getId(): String? = delegate.id
        override fun unhook() = locked(executable) {
            if (active) { delegate.unhook(); active = false }
        }
        override fun replaceHook(callback: XposedInterface.Hooker): XposedInterface.HookHandle = locked(executable) {
            check(active) { "hook_handle_retired" }
            val next = delegate.replaceHook(callback)
            active = false
            ManagedHandle(next)
        }
    }
    fun removeRemaining() {
        var failure: Throwable? = null
        inherited.toList().forEach { handle ->
            try { locked(handle.executable) { if (handle in inherited) { handle.unhook(); inherited.remove(handle) } } }
            catch (error: Throwable) {
                if (failure == null) failure = error else if (failure !== error) failure!!.addSuppressed(error)
            }
        }
        failure?.let { throw it }
    }
    // Explicit retries retain failed ownership. No timer or periodic cleanup is introduced.
    fun cleanup() = removeRemaining()
}
