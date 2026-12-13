package com.hewei.hukori.screentools.worker

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class HukoriToolJobTest {
    @Test fun cancelledRunningWorkDoesNotReleaseUntilItReallyReturns() {
        val entered = CountDownLatch(1); val finish = CountDownLatch(1)
        val released = AtomicInteger(); val retired = AtomicInteger()
        val outcomes = java.util.concurrent.CopyOnWriteArrayList<HukoriToolOutcome<String>>()
        val resources = HukoriToolResources().apply { own(AutoCloseable { released.incrementAndGet() }) }
        val job = HukoriToolJob({ control, _ -> entered.countDown(); check(finish.await(3, TimeUnit.SECONDS)); control.ensureActive(); "result" },
            resources, outcomes::add, { retired.incrementAndGet() }, { throw AssertionError(it) })
        val worker = Thread(job::run).also(Thread::start)
        try {
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            job.cancel()
            assertEquals(HukoriToolOutcome.State.CANCELLED, outcomes.single().state)
            assertTrue(outcomes.single().started)
            assertEquals(0, released.get()); assertFalse(job.isRetired)
        } finally { finish.countDown(); worker.join(3000) }
        assertFalse(worker.isAlive); assertTrue(job.isRetired)
        assertEquals(1, released.get()); assertEquals(1, retired.get()); assertEquals(1, outcomes.size)
    }
    @Test fun cancelledQueueEntryNeverRunsAndDropsItsPayload() {
        val released = AtomicInteger(); val ran = AtomicInteger(); val replies = AtomicInteger()
        val job = HukoriToolJob({ _, _ -> ran.incrementAndGet() },
            HukoriToolResources().apply { own(AutoCloseable { released.incrementAndGet() }) },
            { replies.incrementAndGet() }, {}, {})
        job.cancel(); assertEquals(0, released.get())
        job.notStarted(IllegalStateException("removed")); job.notStarted(IllegalStateException("duplicate")); job.run()
        assertTrue(job.isRetired); assertEquals(0, ran.get()); assertEquals(1, released.get()); assertEquals(1, replies.get())
    }
    @Test fun failedCloseRetainsOnlyFailedOwnersAndCanBeExplicitlyRetried() {
        val attempts = AtomicInteger(); val other = AtomicInteger(); val retired = AtomicInteger(); val errors = ArrayList<Throwable>()
        val resources = HukoriToolResources().apply {
            own(AutoCloseable { if (attempts.incrementAndGet() == 1) error("injected close failure") })
            own(AutoCloseable { other.incrementAndGet() })
        }
        val job = HukoriToolJob({ _, _ -> "value" }, resources, {}, { retired.incrementAndGet() }, errors::add)
        job.run()
        assertFalse(job.isRetired); assertNotNull(job.releaseFailure); assertEquals(1, resources.remaining)
        assertEquals(1, other.get()); assertEquals(0, retired.get())
        job.cancel()
        assertTrue(job.isRetired); assertNull(job.releaseFailure); assertEquals(2, attempts.get())
        assertEquals(1, other.get()); assertEquals(1, retired.get()); assertEquals(1, errors.size)
    }
    @Test fun earlyCancellationIsForwardedWhenNativeTerminationHandleArrives() {
        val cancellation = HukoriToolCancellation { throw AssertionError(it) }; val calls = AtomicInteger()
        cancellation.cancel(); cancellation.attach { calls.incrementAndGet() }; cancellation.detach(); cancellation.cancel()
        assertEquals(1, calls.get())
    }
    @Test fun callbackFailureIsRecordedButCannotSkipPayloadRetirement() {
        val errors = ArrayList<Throwable>(); val closed = AtomicInteger(); val retired = AtomicInteger()
        val job = HukoriToolJob({ _, _ -> "value" }, HukoriToolResources().apply { own(AutoCloseable { closed.incrementAndGet() }) },
            { error("dead callback") }, { retired.incrementAndGet() }, errors::add)
        job.run(); job.cancel()
        assertEquals(1, closed.get()); assertEquals(1, retired.get()); assertEquals("dead callback", errors.single().message)
    }
}
