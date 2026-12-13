package com.hewei.hukori.screentools.worker

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicInteger

class HukoriToolWorkPoolTest {
    @Test fun blockedInferenceDoesNotBlockIoAndCancellationRetiresOnlyQueuedPayloads() {
        val pool=HukoriToolWorkPool();val entered=CountDownLatch(1);val release=CountDownLatch(1);val io=CountDownLatch(1);val removed=AtomicInteger()
        try {
            pool.submit(true,{entered.countDown();check(release.await(3,TimeUnit.SECONDS))},{})
            assertTrue(entered.await(3,TimeUnit.SECONDS))
            val queued=pool.submit(true,{error("cancelled item ran")},{removed.incrementAndGet()})
            queued.removeQueued();queued.removeQueued();assertEquals(1,removed.get())
            pool.submit(false,{io.countDown()},{})
            assertTrue(io.await(3,TimeUnit.SECONDS));pool.close();assertFalse(pool.awaitClosed(0))
        } finally { release.countDown();pool.close();assertTrue(pool.awaitClosed(3000)) }
    }
    @Test fun overloadIsRejectedWithoutUnlimitedQueueOrWorkReplay() {
        val pool=HukoriToolWorkPool();val entered=CountDownLatch(1);val release=CountDownLatch(1)
        val rejected = AtomicInteger()
        try {
            pool.submit(true,{entered.countDown();check(release.await(3,TimeUnit.SECONDS))},{})
            assertTrue(entered.await(3,TimeUnit.SECONDS))
            repeat(4){pool.submit(true,{},{})}
            assertThrows(RejectedExecutionException::class.java){pool.submit(true,{},{rejected.incrementAndGet()})}
            assertEquals(1,rejected.get())
        } finally { release.countDown();pool.close();assertTrue(pool.awaitClosed(3000)) }
    }
    @Test fun cleanupFailureRetainsOwnerAndOnlyExplicitRetryCanFinish() {
        val attempts = AtomicInteger()
        val failed = CountDownLatch(1)
        val pool = HukoriToolWorkPool { failed.countDown() }
        pool.shutdown { if (attempts.incrementAndGet() == 1) error("injected native close failure") }
        assertTrue(failed.await(3, TimeUnit.SECONDS))
        assertFalse(pool.awaitClosed(3000))
        assertNotNull(pool.releaseFailure)
        assertEquals(1, attempts.get())
        assertTrue(pool.retryCleanup())
        assertTrue(pool.awaitClosed(3000))
        assertEquals(2, attempts.get())
        assertNull(pool.releaseFailure)
        assertFalse(pool.retryCleanup())
    }
    @Test fun submitAfterCloseReleasesTheRejectedPayloadOnce() {
        val pool = HukoriToolWorkPool()
        pool.close()
        val released = AtomicInteger()
        assertThrows(RejectedExecutionException::class.java) {
            pool.submit(false, { error("closed work ran") }, { released.incrementAndGet() })
        }
        assertEquals(1, released.get())
        assertTrue(pool.awaitClosed(3000))
    }
}
