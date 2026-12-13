package com.hewei.hukori.screentools

import com.hewei.hukori.screentools.lifecycle.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class HukoriSharedResourceTest {
    @Test fun aClosedOwnerCannotReadOrAcquireAResourceStillUsedByAnotherOwner() {
        val disposed = AtomicInteger(); val original = HukoriSharedResource.own(Any()) { disposed.incrementAndGet() }
        val borrowed = requireNotNull(original.acquire())
        original.close(); original.close()
        assertNull(original.valueOrNull); assertNull(original.acquire()); assertNotNull(borrowed.valueOrNull)
        assertEquals(0, disposed.get()); borrowed.close(); assertEquals(1, disposed.get()); assertTrue(original.isReleased)
    }
    @Test fun failedDisposalIsRetainedAndOnlyExplicitCloseRetries() {
        var fail = true; var calls = 0
        val owner = HukoriSharedResource.own(Any()) { calls++; if (fail) error("release failed") }
        assertThrows(IllegalStateException::class.java) { owner.close() }
        assertFalse(owner.isReleased); assertNotNull(owner.releaseFailure); assertNull(owner.acquire()); assertEquals(1, calls)
        fail = false; owner.close(); owner.close(); assertEquals(2, calls); assertTrue(owner.isReleased)
    }
    @Test fun actualReleaseCanBlockWithoutHoldingTheManagementLockOrRevivingTheHandle() {
        val entered = CountDownLatch(1); val release = CountDownLatch(1); val finished = CountDownLatch(1)
        val owner = HukoriSharedResource.own(Any()) { entered.countDown(); check(release.await(3, TimeUnit.SECONDS)) }
        val thread = Thread { try { owner.close() } finally { finished.countDown() } }.also { it.start() }
        try {
            assertTrue(entered.await(3, TimeUnit.SECONDS)); assertNull(owner.acquire()); assertFalse(owner.isReleased)
        } finally { release.countDown(); assertTrue(finished.await(3, TimeUnit.SECONDS)); thread.join() }
        assertTrue(owner.isReleased)
    }
    @Test fun byteReservationsAreBoundedAndIdempotent() {
        val budget = HukoriResourceBudget(20)
        val first = budget.reserve(12); assertEquals(12, budget.retainedBytes)
        assertThrows(IllegalArgumentException::class.java) { budget.reserve(9) }
        val second = budget.reserve(8); first.close(); first.close(); assertEquals(8, budget.retainedBytes)
        second.close(); assertEquals(0, budget.retainedBytes)
        assertThrows(IllegalArgumentException::class.java) { budget.reserve(-1) }
    }
}
