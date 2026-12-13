package com.hewei.hukori.screenshot

import java.util.concurrent.*
import org.junit.Assert.*
import org.junit.Test

class PreviewMemoryBudgetTest {
    @Test fun budgetCoversSharedMemoryScratchAndBitmapAndClosesOnce() {
        val budget = PreviewMemoryBudget(900)
        val first = requireNotNull(budget.acquire(200))
        assertEquals(600, budget.retainedBytes)
        assertNull(budget.acquire(101))
        val second = requireNotNull(budget.acquire(100))
        assertEquals(900, budget.retainedBytes)
        first.close(); first.close()
        assertEquals(300, budget.retainedBytes)
        second.close()
        assertEquals(0, budget.retainedBytes)
    }

    @Test fun invalidAndOverflowingSizesCannotReserveMemory() {
        val budget = PreviewMemoryBudget(Int.MAX_VALUE)
        listOf(0, -1, Int.MIN_VALUE, Int.MAX_VALUE, Int.MAX_VALUE / 3 + 1).forEach { assertNull(budget.acquire(it)) }
        assertEquals(0, budget.retainedBytes)
    }

    @Test fun concurrentDisplaysCannotOverbookAndEveryOwnerReturnsItsCharge() {
        val budget = PreviewMemoryBudget(2400)
        val workers = Executors.newFixedThreadPool(16)
        val start = CountDownLatch(1)
        val admitted = CountDownLatch(16)
        val release = CountDownLatch(1)
        val owners = ConcurrentLinkedQueue<AutoCloseable>()
        try {
            val futures = List(16) {
                workers.submit {
                    start.await()
                    val owner = budget.acquire(100)
                    owner?.let(owners::add)
                    admitted.countDown()
                    try { check(release.await(5, TimeUnit.SECONDS)) }
                    finally { owner?.close(); owner?.close() }
                }
            }
            start.countDown()
            assertTrue(admitted.await(3, TimeUnit.SECONDS))
            assertEquals(8, owners.size)
            assertEquals(2400, budget.retainedBytes)
            release.countDown()
            futures.forEach { it.get(3, TimeUnit.SECONDS) }
            assertEquals(0, budget.retainedBytes)
        } finally {
            start.countDown(); release.countDown(); workers.shutdownNow()
            assertTrue(workers.awaitTermination(3, TimeUnit.SECONDS))
        }
    }
}
