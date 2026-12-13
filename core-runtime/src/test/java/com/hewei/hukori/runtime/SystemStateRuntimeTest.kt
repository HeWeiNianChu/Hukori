package com.hewei.hukori.runtime

import com.hewei.hukori.model.SystemStateCapabilities as S
import java.util.ArrayDeque
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeoutException
import org.junit.Assert.*
import org.junit.Test

class SystemStateRuntimeTest {
    @Test fun networkDeadlinesBoundPreparationAndSubmissionWithoutChangingOtherCapabilities() {
        for(provider in listOf(S.CONNECT, S.DATA_SIM)) {
            assertEquals(30_000_000_007L, SystemStateRuntime.deadlineNanos(provider, Long.MAX_VALUE, 7L))
            assertEquals(50L, SystemStateRuntime.deadlineNanos(provider, 50L, 7L))
        }
        for(provider in S.providers - setOf(S.CONNECT, S.DATA_SIM))
            assertEquals(Long.MAX_VALUE, SystemStateRuntime.deadlineNanos(provider, Long.MAX_VALUE, 7L))
    }
    @Test fun displayedOrientationHandlesLandscapeNaturalDisplaysAndReverseRotations() {
        for(rotation in 0..3) {
            val portrait = SystemStateRuntime.Display(rotation, 1080, 1920)
            assertTrue(SystemStateRuntime.orientation(portrait, "PORTRAIT"))
            assertTrue(SystemStateRuntime.orientation(portrait, (rotation * 90).toString()))
            assertFalse(SystemStateRuntime.orientation(portrait, ((rotation + 1) % 4 * 90).toString()))
        }
        assertTrue(SystemStateRuntime.orientation(SystemStateRuntime.Display(0, 2560, 1600), "LANDSCAPE"))
        for(sample in listOf(SystemStateRuntime.Display(-1, 10, 20), SystemStateRuntime.Display(0, 0, 20), SystemStateRuntime.Display(0, 20, 20)))
            assertThrows(CapabilityUnavailable::class.java) { SystemStateRuntime.orientation(sample, "PORTRAIT") }
    }
    @Test fun grantedFocusDistinguishesLossMultiFocusUserAndUnknowablePolicy() {
        val owner = SystemStateRuntime.Focus(10123, "com.hewei.fixture", 1, 0)
        fun matches(top: SystemStateRuntime.Focus?, multi: List<SystemStateRuntime.Focus> = emptyList(), external: Boolean = false) =
            SystemStateRuntime.focus(top, multi, external, "com.hewei.fixture", 0)
        assertTrue(matches(owner)); assertFalse(matches(null))
        for(loss in -3..-1) assertFalse(matches(owner.copy(loss = loss)))
        assertFalse(matches(owner.copy(uid = 1010123)))
        assertThrows(CapabilityUnavailable::class.java) { matches(owner.copy(gain = 0)) }
        assertThrows(CapabilityUnavailable::class.java) { matches(owner.copy(uid = -1)) }
        assertThrows(CapabilityUnavailable::class.java) { matches(null, listOf(owner.copy(uid = -100000))) }
        assertThrows(CapabilityUnavailable::class.java) { matches(owner.copy(packageName = "")) }
        assertTrue(matches(null, listOf(owner)))
        assertFalse(matches(owner.copy(packageName = "com.other")))
        assertThrows(CapabilityUnavailable::class.java) { matches(owner, external = true) }
    }
    @Test fun playbackRequiresStartedPlayerAndUnknownIdentityIsNotFalse() {
        val uid = 10123
        fun player(state: Int) = SystemStateRuntime.Player(uid, state)
        assertTrue(SystemStateRuntime.playing(listOf(player(3), player(2)), uid, true))
        for(state in listOf(0, 1, 3, 4)) assertFalse(SystemStateRuntime.playing(listOf(player(state)), uid, true))
        assertThrows(CapabilityUnavailable::class.java) { SystemStateRuntime.playing(listOf(player(-1)), uid, true) }
        assertFalse(SystemStateRuntime.playing(listOf(SystemStateRuntime.Player(1010123, 2)), uid, true))
        assertThrows(CapabilityUnavailable::class.java) { SystemStateRuntime.playing(listOf(SystemStateRuntime.Player(-1, 2)), uid, true) }
        assertThrows(CapabilityUnavailable::class.java) { SystemStateRuntime.playing(listOf(player(2)), uid, false) }
    }
    @Test fun foregroundStopRechecksIdentityAndNeverRetriesSubmittedFailure() {
        var reads = 0; var writes = 0
        assertThrows(CapabilityUnavailable::class.java) {
            SystemStateRuntime.stopForeground<String>({ if(reads++ == 0) "old" else "new" }, {}, {}) { writes++ }
        }
        assertEquals(0, writes)
        assertThrows(IllegalStateException::class.java) {
            SystemStateRuntime.stopForeground<String>({ "desktop" }, { error("protected") }, {}) { writes++ }
        }
        assertEquals(0, writes)
        assertThrows(IllegalStateException::class.java) {
            SystemStateRuntime.stopForeground<String>({ "app" }, {}, {}) { writes++; error("remote result unknown") }
        }
        assertEquals(1, writes)
    }
    @Test fun processPresenceIncludesCachedAndServiceProcessesButSeparatesUsers() {
        val p = SystemStateRuntime.Process(10123, listOf("com.hewei.fixture"))
        assertTrue(SystemStateRuntime.running(listOf(p), "com.hewei.fixture", 0))
        assertFalse(SystemStateRuntime.running(listOf(p), "com.hewei.fixture", 10))
        assertFalse(SystemStateRuntime.running(emptyList(), "com.hewei.fixture", 0))
    }
    @Test fun subscriptionsResolveAtExecutionWithoutGuessingAmbiguousSlots() {
        val first = SystemStateRuntime.Sim(37, 0); val second = SystemStateRuntime.Sim(81, 1)
        assertEquals(second, SystemStateRuntime.selectSim(listOf(second, first), 37, "NEXT", 1))
        assertEquals(first, SystemStateRuntime.selectSim(listOf(second, first), 81, "NEXT", 1))
        assertEquals(first, SystemStateRuntime.selectSim(listOf(first), 37, "NEXT", 1))
        assertEquals(first, SystemStateRuntime.selectSim(listOf(second, first), -1, "NEXT", 1))
        assertEquals(second, SystemStateRuntime.selectSim(listOf(second, first), 37, "SLOT", 2))
        for(list in listOf(emptyList(), listOf(first, first.copy(id = 38))))
            assertThrows(CapabilityUnavailable::class.java) { SystemStateRuntime.selectSim(list, 37, "SLOT", 1) }
        assertThrows(CapabilityUnavailable::class.java) { SystemStateRuntime.selectSim(listOf(first), 37, "SLOT", 2) }
    }
    @Test fun slowNetworkWaitsHaveIndependentDomainsFromStateReads() {
        assertNotEquals(ControlDomain.of(S.CONNECT), ControlDomain.of(S.DATA_SIM))
        assertNotEquals(ControlDomain.of(S.CONNECT), ControlDomain.of(S.RUNNING))
        assertNotEquals(ControlDomain.of(S.DATA_SIM), ControlDomain.of(S.PLUGGED))
        assertEquals(ControlDomain.APP_CONTROL, ControlDomain.of(S.STOP))
        assertEquals(ControlDomain.APP_AUDIO, ControlDomain.of(S.FOCUS))
    }
    @Test fun observationCleansOnSuccessCancellationTimeoutAndPartialStartupAndIgnoresLateEvents() {
        for(exit in listOf("success", "cancel", "timeout", "startup")) {
            val queue = ArrayDeque<() -> Unit>(); val closed = mutableListOf<String>(); var retired = 0; var events = 0
            val observation = ControlObservation({ queue.add(it) }, {}, { retired++ })
            observation.own(AutoCloseable { closed += "receiver" })
            observation.event { events++ }
            when(exit) {
                "success" -> observation.success("CONNECTED")
                "cancel" -> observation.pending().cancel()
                "timeout" -> observation.fail(TimeoutException())
                else -> observation.fail(IllegalStateException("register failure"))
            }
            while(queue.isNotEmpty()) queue.removeFirst().invoke()
            val count = events
            observation.event { events++ }; observation.fail(TimeoutException())
            while(queue.isNotEmpty()) queue.removeFirst().invoke()
            assertEquals(count, events); assertEquals(1, retired)
            assertEquals(listOf("receiver"), closed)
            if(exit == "success") assertEquals("CONNECTED", observation.future.get()) else assertTrue(observation.future.isCompletedExceptionally)
        }
    }
    @Test fun callbackRejectionUsesCleanupLaneAndRetainsResourcesIfBothLanesReject() {
        var retired = 0; var closed = 0
        val observation = ControlObservation({ throw java.util.concurrent.RejectedExecutionException() }, {}, { retired++ }, { it() })
        observation.own(AutoCloseable { closed++ })
        observation.event { error("not dispatched") }
        assertTrue(observation.future.isCompletedExceptionally); assertEquals(1, closed); assertEquals(1, retired)
        val retained = ControlObservation({ throw java.util.concurrent.RejectedExecutionException() }, {}, { retired++ }, { throw java.util.concurrent.RejectedExecutionException() })
        retained.own(AutoCloseable { closed++ }); retained.event {}
        assertTrue(retained.future.isCompletedExceptionally); assertEquals(1, closed); assertEquals(1, retired)
        retained.close(); assertEquals(2, closed); assertEquals(2, retired)
    }
    @Test fun startupFailureWaitsForLateRegisteredResourcesBeforeRetiring() {
        var retired = 0; var closes = 0
        val observation = ControlObservation({ it() }, {}, { retired++ }, initiallyReady = false)
        observation.fail(IllegalStateException("callback during registration"))
        assertFalse(observation.future.isDone); assertEquals(0, retired)
        observation.own(AutoCloseable { closes++ })
        observation.initialized()
        assertTrue(observation.future.isCompletedExceptionally); assertEquals(1, closes); assertEquals(1, retired)
        observation.close(); assertEquals(1, retired)
    }
    @Test fun failedCleanupRetainsHandleAndDoesNotClaimSuccessfulAction() {
        var attempts = 0; var retired = 0; var independent = 0
        val observation = ControlObservation({ it() }, {}, { retired++ })
        observation.own(AutoCloseable { if(++attempts == 1) throw IllegalStateException("unregister failed") })
        observation.own(AutoCloseable { independent++ })
        observation.success("CONNECTED")
        assertTrue(observation.future.isCompletedExceptionally); assertEquals(0, retired); assertEquals(1, independent)
        observation.close(); assertEquals(1, retired); assertEquals(2, attempts); assertEquals(1, independent)
    }
}
