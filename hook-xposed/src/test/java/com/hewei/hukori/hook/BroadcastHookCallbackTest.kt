package com.hewei.hukori.hook

import com.hewei.hukori.ipc.GenerationGate
import io.github.libxposed.api.XposedInterface
import org.junit.Assert.*
import org.junit.Test
import java.lang.reflect.Proxy

class BroadcastHookCallbackTest {
    @Test fun missNeverCopiesArgumentsAndOriginalResultAndExceptionArePreserved() {
        val gate = GenerationGate()
        val trace = ArrayList<String>()
        var hit = false
        var failCapture = false
        var originalFailure: Throwable? = null
        val observer = object : BroadcastHookCallback.Observer {
            override fun before(chain: XposedInterface.Chain): Any? {
                assertEquals("action", chain.getArg(2))
                if (failCapture) error("capture")
                return if (hit) "captured" else null
            }
            override fun after(state: Any, result: Any?, error: Throwable?) {
                trace += "after"
                assertEquals("captured", state)
                assertSame(originalFailure, error)
            }
        }
        val hook = BroadcastHookCallback(gate, observer) { trace += "capture-error" }
        val chain = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(XposedInterface.Chain::class.java)) { _, method, _ ->
            when (method.name) {
                "getArg" -> "action"
                "getArgs" -> error("argument array copy forbidden")
                "proceed" -> { trace += "original"; originalFailure?.let { throw it }; 0 }
                else -> error(method.name)
            }
        } as XposedInterface.Chain
        assertEquals(0, hook.intercept(chain)); assertEquals(listOf("original"), trace)
        trace.clear(); hit = true
        assertEquals(0, hook.intercept(chain)); assertEquals(listOf("original", "after"), trace)
        trace.clear(); originalFailure = IllegalStateException("original")
        assertSame(originalFailure, assertThrows(IllegalStateException::class.java) { hook.intercept(chain) })
        assertEquals(listOf("original", "after"), trace)
        trace.clear(); originalFailure = null; failCapture = true
        assertEquals(0, hook.intercept(chain)); assertEquals(listOf("capture-error", "original"), trace)
        trace.clear(); gate.pause()
        assertEquals(0, hook.intercept(chain)); assertEquals(listOf("original"), trace)
        assertEquals(0L, gate.active)
    }
    @Test fun retirementSuppressesAfterWithoutChangingInFlightOriginal() {
        val resources = SourceResources()
        var delivered = false
        var cancelled = false
        val hook = BroadcastHookCallback(GenerationGate(), resources.observer(object : BroadcastHookCallback.Observer {
            override fun before(chain: XposedInterface.Chain): Any = Unit
            override fun after(state: Any, result: Any?, error: Throwable?) { delivered = true }
            override fun cancelled(state: Any) { cancelled = true }
        })) { throw AssertionError(it) }
        val chain = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(XposedInterface.Chain::class.java)) { _, method, _ ->
            when (method.name) { "proceed" -> { resources.close(); "result" }; else -> error(method.name) }
        } as XposedInterface.Chain
        assertEquals("result", hook.intercept(chain))
        assertFalse(delivered); assertTrue(cancelled)
    }
}
