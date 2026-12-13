package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class TriggerDeliveryGateTest {
    private fun plan(revision: Long) = TriggerRouter.Plan(revision, emptyMap(), emptySet(), emptyMap(), emptySet())
    @Test fun nfcOwnerTransitionsDoNotInvalidateTheRulePlanOrAcceptAnOldOwner() {
        val view=plan(3);var owner=7L
        val gate=TriggerDeliveryGate(Any(),{10},{view})
        val event=TriggerEvent(provider=NfcTriggers.ID,userId=10)
        assertTrue(gate.nfc(event,{owner==7L}){assertSame(view,it)})
        owner=8L
        assertFalse(gate.nfc(event,{owner==7L}){fail("retired capture owner")})
        assertTrue(gate.nfc(event,{owner==8L}){assertSame(view,it)})
        assertFalse(gate.nfc(event.copy(userId=0),{true}){fail("old user")})
        assertFalse(gate.nfc(event.copy(provider=Providers.BROADCAST),{true}){fail("wrong source")})
    }
    @Test fun rejectsOldUsersAndRevisionsAtFinalAdmission() {
        val gate = TriggerDeliveryGate(Any(), { 10 }, { plan(3) })
        assertFalse(gate.deliver(TriggerEvent(provider = Providers.BROADCAST, userId = 0), 3) { fail() })
        assertFalse(gate.deliver(TriggerEvent(provider = Providers.BROADCAST, userId = 10), 2) { fail() })
        assertTrue(gate.deliver(TriggerEvent(provider = Providers.BROADCAST, userId = 10), 3) { assertEquals(3L, it.revision) })
    }
    @Test fun passesTheValidatedPlanWithoutReadingItAgain() {
        val expected = plan(3)
        var reads = 0
        val gate = TriggerDeliveryGate(Any(), { 0 }, { reads++; if (reads == 1) expected else plan(4) })
        assertTrue(gate.deliver(TriggerEvent(provider = Providers.AUTHENTICATION, userId = 0), 3) { assertSame(expected, it) })
        assertEquals(1, reads)
    }
    @Test fun userAndPlanPublicationWaitUntilSubmissionHasCapturedItsExecutionScope() {
        val lock = Any()
        var user = 0
        var view = plan(1)
        val gate = TriggerDeliveryGate(lock, { user }, { view })
        val entered = CountDownLatch(1); val release = CountDownLatch(1); val updating = CountDownLatch(1)
        val changed = AtomicBoolean(); val failure = AtomicReference<Throwable?>()
        val delivery = Thread {
            try {
                assertTrue(gate.deliver(TriggerEvent(provider = Providers.BROADCAST, userId = 0), 1) { snapshot ->
                    entered.countDown()
                    check(release.await(3, TimeUnit.SECONDS))
                    assertEquals(0, user); assertEquals(1L, snapshot.revision)
                    assertFalse(changed.get())
                })
            } catch (e: Throwable) { failure.set(e) }
        }.apply { isDaemon = true }
        val update = Thread {
            updating.countDown()
            synchronized(lock) { user = 10; view = plan(2); changed.set(true) }
        }.apply { isDaemon = true }
        try {
            delivery.start(); assertTrue(entered.await(3, TimeUnit.SECONDS))
            update.start(); assertTrue(updating.await(3, TimeUnit.SECONDS))
            assertFalse(changed.get())
        } finally { release.countDown(); delivery.join(3000); if (update.state != Thread.State.NEW) update.join(3000) }
        assertFalse(delivery.isAlive); assertFalse(update.isAlive)
        failure.get()?.let { throw AssertionError("delivery failed", it) }
        assertTrue(changed.get())
        assertFalse(gate.deliver(TriggerEvent(provider = Providers.BROADCAST, userId = 0), 1) { fail() })
    }
    @Test fun failedSubmissionDoesNotRetainTheBorrowedLock() {
        val lock = Any()
        val gate = TriggerDeliveryGate(lock, { 0 }, { plan(1) })
        assertThrows(IllegalStateException::class.java) {
            gate.deliver(TriggerEvent(provider = Providers.BROADCAST, userId = 0), 1) { error("submission failed") }
        }
        assertTrue(gate.deliver(TriggerEvent(provider = Providers.BROADCAST, userId = 0), 1) {})
    }
}
