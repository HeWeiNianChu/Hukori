package com.hewei.hukori.hook

import com.hewei.hukori.ipc.GenerationGate
import io.github.libxposed.api.XposedInterface

/** A miss reads borrowed arguments directly and never copies the invocation array. */
internal class BroadcastHookCallback(private val gate: GenerationGate, private val observer: Observer,
    private val failed: (Throwable) -> Unit) : XposedInterface.Hooker {
    interface Observer {
        fun before(chain: XposedInterface.Chain): Any?
        fun after(state: Any, result: Any?, error: Throwable?)
        fun cancelled(state: Any) {}
    }
    override fun intercept(chain: XposedInterface.Chain): Any? {
        if (!gate.enter()) return chain.proceed()
        try {
            val state = try { observer.before(chain) }
                catch (failure: Throwable) { runCatching { failed(failure) }; null }
            var result: Any? = null
            var error: Throwable? = null
            try { result = chain.proceed(); return result }
            catch (failure: Throwable) { error = failure; throw failure }
            finally {
                if (state != null) try { observer.after(state, result, error) }
                    catch (failure: Throwable) { runCatching { failed(failure) } }
            }
        } finally { gate.leave() }
    }
}
