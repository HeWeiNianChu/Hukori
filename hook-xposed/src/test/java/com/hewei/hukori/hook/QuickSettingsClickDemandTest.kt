package com.hewei.hukori.hook

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test

class QuickSettingsClickDemandTest {
    @Test fun existingSharedSourcesStaySubscribedUntilExplicitOwnedExit() {
        var held = 0
        val calls = QuickSettingsForeignCalls(SystemBarMembers(javaClass.classLoader!!), { held++; AutoCloseable { held-- } })
        val state = MutableStateFlow<Any?>(Any()); val inputCount = MutableStateFlow(1)
        val demand = QuickSettingsClickDemand(calls, Dispatchers.Unconfined, state, inputCount)
        demand.await(); assertEquals(2, held)
        assertEquals(1, state.subscriptionCount.value); assertEquals(1, inputCount.subscriptionCount.value)
        demand.close(); calls.close(); assertTrue(calls.awaitClosed(1000)); assertEquals(0, held)
        assertEquals(0, state.subscriptionCount.value); assertEquals(0, inputCount.subscriptionCount.value)
    }
    @Test fun invalidCountOrSecondRegistrationFailureReleasesOnlyOwnedSubscriptions() {
        val calls = QuickSettingsForeignCalls(SystemBarMembers(javaClass.classLoader!!))
        val state = MutableStateFlow<Any?>(Any()); val badCount = MutableStateFlow<Any>("unknown")
        val demand = QuickSettingsClickDemand(calls, Dispatchers.Unconfined, state, badCount)
        assertThrows(IllegalArgumentException::class.java) { demand.await() }; demand.close()
        assertThrows(IllegalArgumentException::class.java) { QuickSettingsClickDemand(calls, Dispatchers.Unconfined, state, Any()) }
        calls.close(); assertTrue(calls.awaitClosed(1000)); assertEquals(0, state.subscriptionCount.value)
    }
}
