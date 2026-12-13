package com.hewei.hukori.runtime

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class DeviceResourcesTest {
    @Test fun failedPowerCallDoesNotLeaveAppliedStateAndCanBeRetried() {
        val state = PanelPowerState()
        assertThrows(IllegalStateException::class.java) { state.forceOff(2) { error("native failure") } }
        assertFalse(state.overriding)
        val calls = mutableListOf<Int>()
        state.forceOff(2) { calls.add(it) }; assertTrue(state.overriding)
        state.restore { calls.add(it) }; assertEquals(listOf(0,2),calls)
    }

    @Test fun requestBeforeActivationWinsAndFinalReleaseRestoresLatestSystemMode() {
        val state=PanelPowerState();val applied=mutableListOf<Int>()
        state.systemRequest(1) { applied.add(it) } // an intervening system DOZE request
        state.forceOff(2) { applied.add(it) } // initial display info still said ON
        state.forceOff(2) { applied.add(it) } // no duplicate panel call
        state.systemRequest(3) { applied.add(it) }
        state.restore { applied.add(it) }
        state.systemRequest(2) { applied.add(it) }
        assertEquals(listOf(1,0,0,3,2),applied)
    }
    @Test fun systemSleepStopsOverrideAndNeverReplaysOldOnState() {
        val state=PanelPowerState();val applied=mutableListOf<Int>()
        state.forceOff(2) { applied.add(it) }
        state.systemSleep()
        state.restore { applied.add(it) }
        assertThrows(CapabilityUnavailable::class.java) { state.forceOff(2) { applied.add(it) } }
        state.systemRequest(1) { applied.add(it) }
        assertEquals(listOf(0,1),applied)
    }
    @Test fun failedRestoreRemainsRetryableAndOriginalFailurePassesThrough() {
        val state=PanelPowerState();state.forceOff(2) {}
        val original=IllegalStateException("native")
        assertSame(original,assertThrows(IllegalStateException::class.java) { state.systemRequest(4) { throw original } })
        assertThrows(IllegalStateException::class.java) { state.restore { throw original } }
        var restored=-1;state.restore { restored=it };assertEquals(4,restored)
    }
    @Test fun cancellingQueuedQueryRetiresOnceAndNeverExecutes() {
        val called=AtomicInteger();val retired=AtomicInteger()
        val query=OwnedDeviceQuery({called.incrementAndGet()}) { retired.incrementAndGet() }
        assertTrue(query.cancelQueued());query.run();assertFalse(query.cancelQueued())
        assertEquals(0,called.get());assertEquals(1,retired.get());assertTrue(query.future.isCancelled)
    }
    @Test fun runningQueryKeepsOwnershipAfterCallerCancelsUntilActualCompletion() {
        val started=CountDownLatch(1);val finish=CountDownLatch(1);val retired=AtomicInteger()
        val query=OwnedDeviceQuery({started.countDown();check(finish.await(3,TimeUnit.SECONDS));42}) { retired.incrementAndGet() }
        val thread=Thread(query).apply { start() }
        try {
            assertTrue(started.await(3,TimeUnit.SECONDS));assertFalse(query.cancelQueued());assertEquals(0,retired.get())
        } finally { finish.countDown();thread.join(3000) }
        assertEquals(42,query.future.get());assertEquals(1,retired.get());assertFalse(thread.isAlive)
    }
    @Test fun thrownQueryAlsoRetiresWithoutCrashingItsExecutor() {
        var retired=false;val query=OwnedDeviceQuery<Int>({error("input unavailable")}) { retired=true }
        query.run();assertTrue(retired);assertTrue(query.future.isDone)
        assertThrows(java.util.concurrent.ExecutionException::class.java) { query.future.get() }
    }
}
