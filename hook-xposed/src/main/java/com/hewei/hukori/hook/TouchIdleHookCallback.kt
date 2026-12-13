package com.hewei.hukori.hook

import android.view.MotionEvent
import com.hewei.hukori.ipc.GenerationGate
import io.github.libxposed.api.XposedInterface

/** Observe borrowed input synchronously, before the dispatcher finishes/recycles it. */
internal class TouchIdleHookCallback(private val gate: GenerationGate,
    private val capture: (MotionEvent) -> Unit, private val failed: (Throwable) -> Unit) : XposedInterface.Hooker {
    override fun intercept(chain: XposedInterface.Chain): Any? {
        if(!gate.enter()) return chain.proceed()
        try {
            try { (chain.getArg(0) as? MotionEvent)?.let(capture) }
            catch(failure: Throwable) { runCatching { failed(failure) } }
            return chain.proceed()
        } finally { gate.leave() }
    }
}
