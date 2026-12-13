package com.hewei.hukori.hook

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Production preparation/foreign emission/retirement, with controlled Hook handles only.
 * JVM tests do not install ART hooks and do not assert real SystemUI dispatch or system effects.
 */
class QuickSettingsModernClickTest {
    private class World(val installFailure: Boolean = false) : AutoCloseable {
        val loader = QuickSettingsClickContractsTest.Loader(QuickSettingsClickContractsTest().source, hostCoroutines = true)
        val members = SystemBarMembers(loader, { it })
        val held = AtomicInteger()
        val installs = AtomicInteger()
        val removals = AtomicInteger()
        val dispatcher = Executors.newSingleThreadExecutor()
        val calls = QuickSettingsForeignCalls(members, { held.incrementAndGet(); AutoCloseable { held.decrementAndGet() } })
        val scopeJob = Job()
        var failRemove = false
        val click = QuickSettingsModernClick(members, calls, { held.incrementAndGet(); AutoCloseable { held.decrementAndGet() } }, { _, _, _ ->
            val count = installs.incrementAndGet()
            if (installFailure && count == 4) error("injected install failure")
            AutoCloseable { check(!failRemove) { "injected remove failure" }; removals.incrementAndGet() }
        }, { dispatcher.execute(it) })
        private val contracts = QuickSettingsClickContracts(SystemBarMembers(loader, { it }))
        val input = MutableSharedFlow<Any>()
        val collector = CoroutineScope(scopeJob + Dispatchers.Unconfined).launch { input.collect {} }
        private val model = allocate(contracts.model).also {
            contracts.inputs.set(it, input)
            val kindField = loader.loadClass("com.android.systemui.qs.tiles.base.shared.model.QSTileState\$UserAction").getField("CLICK")
            val kind = allocate(kindField.type); kindField.set(null, kind)
            val state = allocate(contracts.supportedActions.declaringClass)
            contracts.supportedActions.set(state, setOf(kind))
            contracts.state.set(it, MutableStateFlow(state).asStateFlow())
            contracts.background.set(it, Dispatchers.Unconfined)
            contracts.tileScope.set(it, CoroutineScope(scopeJob))
        }
        val tile = allocate(contracts.tileModel.declaringClass).also { contracts.tileModel.set(it, model) }
        fun plan(before: () -> Unit = {}) = click.capture(tile, 0, before)
        override fun close() {
            click.close(); assertTrue(click.awaitClosed(2_000)); calls.close(); assertTrue(calls.awaitClosed(2_000))
            assertEquals(0, held.get()); assertTrue(scopeJob.isActive); collector.cancel(); scopeJob.complete()
            dispatcher.shutdown(); assertTrue(dispatcher.awaitTermination(2, TimeUnit.SECONDS))
        }
    }
    companion object {
        private fun allocate(type: Class<*>): Any {
            val unsafe = Class.forName("sun.misc.Unsafe")
            val field = unsafe.getDeclaredField("theUnsafe").apply { isAccessible = true }
            return requireNotNull(unsafe.getMethod("allocateInstance", Class::class.java).invoke(field.get(null), type))
        }
    }
    @Test fun originalEmptyFlowDoesNotReportClickSuccessAndIdleHandlesRetire() = World().use { w ->
        var validated = 0
        assertThrows(Exception::class.java) { w.plan { validated++; assertEquals(11, w.installs.get()); w.collector.cancel() }.execute() }
        assertEquals(1, validated); assertEquals(11, w.installs.get())
        w.click.close(); assertTrue(w.click.awaitClosed(2_000)); assertEquals(11, w.removals.get())
        assertTrue(w.scopeJob.isActive)
    }
    @Test fun partialInstallKeepsEveryAcquiredHandleUntilRemovalAndNeverEmits() = World(installFailure = true).use { w ->
        var targetChecks = 0
        val error = assertThrows(IllegalStateException::class.java) { w.plan { targetChecks++ }.execute() }
        assertEquals("injected install failure", error.message); assertEquals(0, targetChecks)
        w.click.close(); assertTrue(w.click.awaitClosed(2_000)); assertEquals(4, w.installs.get()); assertEquals(3, w.removals.get())
    }
    @Test fun targetRevalidationAfterInstallCanRejectWithoutSubmittingAnInput() = World().use { w ->
        val error = IllegalStateException("host replaced selected tile")
        assertSame(error, assertThrows(IllegalStateException::class.java) { w.plan { throw error }.execute() })
        assertEquals(0, w.held.get()); assertTrue(w.calls.idle)
    }
    @Test fun originalTileScopeCancellationInvalidatesCapturedPlanWithoutCancellingAnythingElse() {
        val w = World(); val plan = w.plan(); w.scopeJob.cancel()
        try {
            assertThrows(Exception::class.java) { plan.execute() }
            assertTrue(w.calls.idle); w.click.close(); assertTrue(w.click.awaitClosed(2_000))
            assertEquals(0, w.held.get())
        } finally { w.calls.close(); w.dispatcher.shutdown(); assertTrue(w.dispatcher.awaitTermination(2, TimeUnit.SECONDS)) }
    }
}
