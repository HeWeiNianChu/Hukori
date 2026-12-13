package com.hewei.hukori.runtime

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test

class BoundedEventWorkerTest {
    @Test fun blockedConsumerKeepsByteBudgetAndCloseWaitsForActualExit() {
        val entered = CountDownLatch(1); val interrupted = CountDownLatch(1); val release = CountDownLatch(1)
        val consumed = AtomicInteger()
        val worker = BoundedEventWorker<Int>("hukori-worker-test", 2, 20, {
            consumed.incrementAndGet(); entered.countDown()
            try { release.await() } catch (_: InterruptedException) { interrupted.countDown(); release.await() }
        }, { throw AssertionError(it) })
        try {
            assertTrue(worker.offer(1, 10)); assertTrue(entered.await(3, TimeUnit.SECONDS))
            assertTrue(worker.offer(2, 10)); assertFalse(worker.offer(3, 1)); assertEquals(20, worker.retainedBytes())
            worker.close(); assertTrue(interrupted.await(3, TimeUnit.SECONDS))
            assertEquals(10, worker.retainedBytes()); assertFalse(worker.idle()); assertFalse(worker.awaitClosed(1))
            assertFalse(worker.offer(4, 1))
        } finally { release.countDown(); worker.close(); assertTrue(worker.awaitClosed(3_000)) }
        assertEquals(1, consumed.get()); assertEquals(0, worker.retainedBytes()); assertTrue(worker.idle())
    }
    @Test fun callbackFailureDoesNotStopFollowingEventsAndOversizedItemsAreRejectedWhole() {
        val failed = CountDownLatch(1); val delivered = CountDownLatch(1)
        val worker = BoundedEventWorker<Int>("hukori-worker-failure", 4, 32, { if (it == 1) error("decode") else delivered.countDown() }, { failed.countDown() })
        try {
            assertFalse(worker.offer(0, 33)); assertTrue(worker.offer(1, 8)); assertTrue(worker.offer(2, 8))
            assertTrue(failed.await(3, TimeUnit.SECONDS)); assertTrue(delivered.await(3, TimeUnit.SECONDS))
        } finally { worker.close(); assertTrue(worker.awaitClosed(3_000)) }
        assertEquals(0, worker.retainedBytes()); assertEquals(1L, worker.overflow.get())
    }
}
