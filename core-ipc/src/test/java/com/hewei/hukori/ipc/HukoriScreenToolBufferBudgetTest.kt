package com.hewei.hukori.ipc

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class HukoriScreenToolBufferBudgetTest {
    @Test fun reservationFailureDoesNotConsumeCapacityAndReleaseIsIdempotent() {
        val budget = HukoriScreenToolBufferBudget(100)
        val first = budget.reserve(70)
        assertThrows(IllegalArgumentException::class.java) { budget.reserve(31) }
        assertEquals(70L, budget.retained)
        val second = budget.reserve(30)
        first.close(); first.close()
        assertEquals(30L, budget.retained)
        second.close(); assertEquals(0L, budget.retained)
        assertThrows(IllegalArgumentException::class.java) { budget.reserve(-1) }
    }
    @Test fun concurrentDescriptorOwnersShareOneCeiling() {
        val budget = HukoriScreenToolBufferBudget(16)
        val executor = Executors.newFixedThreadPool(8)
        val ready = CountDownLatch(8); val release = CountDownLatch(1)
        try {
            val futures = (0 until 8).map { executor.submit {
                budget.reserve(2).use { ready.countDown(); assertTrue(release.await(3, TimeUnit.SECONDS)) }
            } }
            assertTrue(ready.await(3, TimeUnit.SECONDS))
            assertEquals(16L, budget.retained)
            assertThrows(IllegalArgumentException::class.java) { budget.reserve(1) }
            release.countDown(); futures.forEach { it.get(3, TimeUnit.SECONDS) }
            assertEquals(0L, budget.retained)
        } finally { release.countDown(); executor.shutdown(); assertTrue(executor.awaitTermination(3, TimeUnit.SECONDS)) }
    }
}
