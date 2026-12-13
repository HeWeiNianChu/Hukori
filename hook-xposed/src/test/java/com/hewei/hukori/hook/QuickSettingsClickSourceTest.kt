package com.hewei.hukori.hook

import org.junit.Assert.*
import org.junit.Test

class QuickSettingsClickSourceTest {
    @Test fun emitterCompletionInsideTakeCannotRetireUndeliveredInput() {
        val source = QuickSettingsClickSource({}); val flow = Any(); val slot = Any(); val request = Any(); val action = Any()
        source.add(flow, request)
        assertSame(action, source.take(flow, slot, { if (it === action) request else null }) {
            assertFalse(source.retireIfQuiet(flow, request)); action
        })
        assertFalse(source.retireIfQuiet(flow, request))
        source.take(flow, slot, { null }) { Any() }
        assertTrue(source.retireIfQuiet(flow, request)); assertTrue(source.idle)
    }
    @Test fun cancellationBeforeCollectorEntryNeedsActualSuccessfulSlotRelease() {
        val source = QuickSettingsClickSource({}); val flow = Any(); val slot = Any(); val request = Any(); val action = Any()
        source.add(flow, request); source.take(flow, slot, { request }) { action }
        source.free(flow, slot) { assertFalse(source.retireIfQuiet(flow, request)); null }
        assertTrue(source.retireIfQuiet(flow, request)); assertTrue(source.idle)
    }
    @Test fun concurrentCollectorsRetainIndependentDeliveryOwnership() {
        val source = QuickSettingsClickSource({}); val flow = Any(); val a = Any(); val b = Any(); val request = Any()
        source.add(flow, request)
        source.take(flow, a, { request }) { Any() }; source.take(flow, b, { request }) { Any() }
        source.free(flow, a) { null }; assertFalse(source.retireIfQuiet(flow, request))
        source.take(flow, b, { null }) { Any() }; assertTrue(source.retireIfQuiet(flow, request))
    }
    @Test fun requestAddedInsideEarlierNativeTakeStillGetsItsDeliveryIdentity() {
        val source = QuickSettingsClickSource({}); val flow = Any(); val slot = Any(); val request = Any(); val action = Any()
        source.take(flow, slot, { if (it === action) request else null }) { source.add(flow, request); action }
        assertFalse(source.retireIfQuiet(flow, request))
        source.free(flow, slot) { null }; assertTrue(source.retireIfQuiet(flow, request))
    }
    @Test fun cancelledInputWaitsForEveryPreexistingSlotToCrossAnObservedBoundary() {
        val source = QuickSettingsClickSource({}); val flow = Any(); val a = Any(); val b = Any(); val request = Any()
        source.add(flow, request, listOf(a, b))
        assertFalse(source.retireIfQuiet(flow, request))
        source.take(flow, a, { null }) { Any() }; assertFalse(source.retireIfQuiet(flow, request))
        source.free(flow, b) { null }; assertTrue(source.retireIfQuiet(flow, request)); assertTrue(source.idle)
    }
    @Test fun knownNeverEmittedRequestDoesNotWaitForBorrowedCollectors() {
        val source = QuickSettingsClickSource({}); val flow = Any(); val request = Any()
        source.add(flow, request, listOf(Any()))
        assertTrue(source.retireIfQuiet(flow, request, neverDelivered = true)); assertTrue(source.idle)
    }
    @Test fun earlierNativeTakeReturningNoOwnedValueSealsItsPreexistingSlot() {
        val source = QuickSettingsClickSource({}); val flow = Any(); val slot = Any(); val request = Any()
        source.take(flow, slot, { null }) { source.add(flow, request, listOf(slot)); Any() }
        assertTrue(source.retireIfQuiet(flow, request)); assertTrue(source.idle)
    }
    @Test fun slotReusedDuringFreePreservesItsNewDeliveryEvenForTheSameRequest() {
        val source = QuickSettingsClickSource({}); val flow = Any(); val slot = Any(); val request = Any()
        source.add(flow, request); source.take(flow, slot, { request }) { Any() }
        source.free(flow, slot) { source.take(flow, slot, { request }) { Any() }; null }
        assertFalse(source.retireIfQuiet(flow, request))
        source.take(flow, slot, { null }) { Any() }; assertTrue(source.retireIfQuiet(flow, request))
    }
    @Test fun requestAdmittedAfterOldSlotWasFreedStillWaitsForItsReusedSlot() {
        val source = QuickSettingsClickSource({}); val flow = Any(); val slot = Any(); val request = Any()
        source.free(flow, slot) { source.add(flow, request, listOf(slot)); null }
        assertFalse(source.retireIfQuiet(flow, request))
        source.take(flow, slot, { null }) { Any() }; assertTrue(source.retireIfQuiet(flow, request))
    }
    @Test fun originalFreeFailureIsPreservedAndDoesNotInventExit() {
        val source = QuickSettingsClickSource({}); val flow = Any(); val slot = Any(); val request = Any()
        source.add(flow, request); source.take(flow, slot, { request }) { Any() }
        val error = IllegalStateException("original release")
        assertSame(error, assertThrows(IllegalStateException::class.java) { source.free(flow, slot) { throw error } })
        assertSame(error, source.failure(flow)); assertFalse(source.retireIfQuiet(flow, request)); assertFalse(source.idle)
    }
    @Test fun unrelatedFlowsNeverAcquireOwnershipAndOverflowStaysBounded() {
        var changed = 0; val source = QuickSettingsClickSource({ changed++ }, capacity = 1)
        val value = Any(); assertSame(value, source.take(Any(), Any(), { null }) { value }); assertEquals(0, changed)
        val flow = Any(); val request = Any(); source.add(flow, request)
        source.take(flow, Any(), { request }) { value }; source.take(flow, Any(), { request }) { value }
        assertNotNull(source.failure(flow)); assertFalse(source.retireIfQuiet(flow, request))
    }
}
