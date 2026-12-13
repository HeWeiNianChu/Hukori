package com.hewei.hukori.hook

import com.hewei.hukori.model.ScriptNode
import com.hewei.hukori.model.SystemControls
import com.hewei.hukori.model.SystemStateCapabilities
import com.hewei.hukori.runtime.ControlObservation
import com.hewei.hukori.runtime.ControlPending
import com.hewei.hukori.runtime.RunToken
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class DefaultDataControlsTest {
    private class NoServiceLoader(parent: ClassLoader) : ClassLoader(parent) {
        var serviceLookups = 0
        override fun loadClass(name: String, resolve: Boolean): Class<*> {
            if (name == "android.os.ServiceManager") {
                serviceLookups++
                throw AssertionError("A rejected SIM request must not access a system service")
            }
            return super.loadClass(name, resolve)
        }
    }

    private val loader = NoServiceLoader(javaClass.classLoader!!)
    private fun controls() = DefaultDataControls(RuntimeEnvironment.getApplication(),
        SystemControlAccess(loader), { it() }, { it() })
    private fun plan() = SystemControls.parse(ScriptNode(provider = SystemStateCapabilities.DATA_SIM))

    // Begin a real production observation without registering a receiver or switching a SIM.
    // The inherited helper is protected; reflection keeps this fixture out of the product API.
    private fun pending(control: DefaultDataControls, resource: AutoCloseable? = null): ControlPending {
        val start: (ControlObservation) -> Unit = { observation -> resource?.let(observation::own) }
        val observe = ObservedSystemControls::class.java.getDeclaredMethod(
            "observe", RunToken::class.java, Function1::class.java).apply { isAccessible = true }
        return observe.invoke(control, RunToken(), start) as ControlPending
    }

    private fun assertBusy(control: DefaultDataControls) {
        val error = assertThrows(IllegalArgumentException::class.java) { control.execute(plan(), RunToken()) }
        assertEquals("同一系统资源已有操作正在等待或清理", error.message)
        assertEquals(0, loader.serviceLookups)
    }

    @Test fun pendingSwitchCannotBeBypassedByAnUnchangedRequest() {
        val control = controls()
        val first = pending(control)
        try {
            assertFalse(control.quiescent)
            assertBusy(control)
            assertFalse(first.future.isDone)
        } finally {
            first.cancel()
            control.close()
        }
        assertTrue(control.quiescent)
    }

    @Test fun failedCleanupStillBlocksAnotherSimRequestUntilItsResourceIsReleased() {
        val control = controls()
        var allowCleanup = false
        var closes = 0
        val first = pending(control, AutoCloseable {
            closes++
            check(allowCleanup) { "owned receiver cleanup failed" }
        })
        try {
            first.cancel()
            assertTrue(first.future.isCompletedExceptionally)
            assertEquals(1, closes)
            assertFalse(control.quiescent)
            assertBusy(control)
        } finally {
            allowCleanup = true
            control.close()
        }
        assertEquals(2, closes)
        assertTrue(control.quiescent)
    }

    @Test fun cancelledRequestDoesNotResolveTheSubscriptionService() {
        val control = controls()
        try {
            val token = RunToken().apply { cancelled = true }
            assertThrows(CancellationException::class.java) { control.execute(plan(), token) }
            assertEquals(0, loader.serviceLookups)
            assertTrue(control.quiescent)
        } finally {
            control.close()
        }
    }
}
