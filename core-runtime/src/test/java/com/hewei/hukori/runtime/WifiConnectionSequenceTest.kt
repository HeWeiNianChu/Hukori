package com.hewei.hukori.runtime

import org.junit.Assert.*
import org.junit.Test

class WifiConnectionSequenceTest {
    private class Port : WifiConnectionSequence.Port {
        var phase = WifiConnectionSequence.State.DISABLED
        var joined = false; var saved = true; var accepted = true; var enableCount = 0; var connects = 0
        override fun connected() = joined
        override fun state() = phase
        override fun stillSaved() = saved
        override fun enable(): Boolean { enableCount++; return accepted }
        override fun connect() { connects++ }
    }
    @Test fun enablesOnceThenConnectsOnceAndWaitsForObservedTargetRatherThanSuccessCallback() {
        val port = Port(); var completed = 0
        val sequence = WifiConnectionSequence(port, {}) { completed++ }
        sequence.changed(); sequence.changed() // queued initial state can still be disabled
        assertEquals(1, port.enableCount); assertEquals(0, port.connects)
        port.phase = WifiConnectionSequence.State.ENABLING; sequence.changed()
        port.phase = WifiConnectionSequence.State.ENABLED; sequence.changed()
        sequence.changed() // successful request acknowledgement, actual target not yet connected
        assertEquals(1, port.connects); assertEquals(0, completed)
        port.joined = true; sequence.changed(); sequence.changed()
        assertEquals(1, completed)
    }
    @Test fun alreadyConnectedDoesNotWriteAndUnknownOrRejectedEnableDoesNotConnect() {
        val connected = Port().apply { joined = true }; var done = 0
        WifiConnectionSequence(connected, {}) { done++ }.changed()
        assertEquals(1, done); assertEquals(0, connected.enableCount); assertEquals(0, connected.connects)
        for(unknown in listOf(true, false)) {
            val port = Port().apply { if(unknown) phase = WifiConnectionSequence.State.UNKNOWN else accepted = false }
            assertThrows(CapabilityUnavailable::class.java) { WifiConnectionSequence(port, {}) { error("not joined") }.changed() }
            assertEquals(0, port.connects)
        }
    }
    @Test fun deletedSavedNetworkAndCancellationStopBeforeSubmission() {
        val port = Port().apply { phase = WifiConnectionSequence.State.ENABLED; saved = false }
        assertThrows(CapabilityUnavailable::class.java) { WifiConnectionSequence(port, {}) {}.changed() }
        port.saved = true
        assertThrows(IllegalStateException::class.java) { WifiConnectionSequence(port, { error("cancelled") }) {}.changed() }
        assertEquals(0, port.connects)
    }
    @Test fun disconnectDuringPendingConnectionFailsWithoutRetry() {
        val port = Port().apply { phase = WifiConnectionSequence.State.ENABLED }
        val sequence = WifiConnectionSequence(port, {}) {}
        sequence.changed(); port.phase = WifiConnectionSequence.State.DISABLED
        assertThrows(CapabilityUnavailable::class.java) { sequence.changed() }
        assertEquals(1, port.connects); assertEquals(0, port.enableCount)
    }
}
