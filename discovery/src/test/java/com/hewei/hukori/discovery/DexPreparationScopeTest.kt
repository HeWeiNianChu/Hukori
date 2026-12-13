package com.hewei.hukori.discovery

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean

class DexPreparationScopeTest {
    @Test fun oneFailedOperationDoesNotLetPreparationReturnBeforeOtherWorkExits() {
        val entered = CountDownLatch(2)
        val release = CountDownLatch(1)
        val exited = AtomicBoolean()
        val caller = Executors.newSingleThreadExecutor()
        val workers = DexPreparationWorkers()
        try {
            val result = caller.submit<Unit> {
                workers.map(listOf(0, 1)) { index ->
                    entered.countDown()
                    if (index == 0) error("owned failure")
                    try { check(release.await(5, TimeUnit.SECONDS)) } finally { exited.set(true) }
                }
            }
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            assertFalse(result.isDone)
            release.countDown()
            val failure = assertThrows(ExecutionException::class.java) { result.get(3, TimeUnit.SECONDS) }
            assertEquals("owned failure", failure.cause!!.message)
            assertTrue(exited.get())
        } finally { release.countDown();caller.shutdown();assertTrue(caller.awaitTermination(5, TimeUnit.SECONDS));workers.close();assertTrue(workers.awaitClosed(2000)) }
    }
    @Test fun interruptWaitsForRealExitAndRestoresTheInterruptFlag() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val preserved = AtomicBoolean()
        val workerExited = AtomicBoolean()
        val workers = DexPreparationWorkers()
        val caller = Thread {
            try {
                workers.map(listOf(0, 1)) { index ->
                    if (index == 0) {
                        entered.countDown()
                        try {
                            while (true) try { check(release.await(5, TimeUnit.SECONDS));break } catch (_: InterruptedException) { }
                        } finally { workerExited.set(true) }
                    }
                }
                error("interruption was lost")
            } catch (_: InterruptedException) { preserved.set(Thread.currentThread().isInterrupted && workerExited.get()) }
            finally { finished.countDown() }
        }
        caller.start()
        try {
            assertTrue(entered.await(3, TimeUnit.SECONDS));caller.interrupt()
            assertFalse(finished.await(25, TimeUnit.MILLISECONDS))
            release.countDown();assertTrue(finished.await(3, TimeUnit.SECONDS));assertTrue(preserved.get())
        } finally { release.countDown();caller.join(5000);assertFalse(caller.isAlive);workers.close();assertTrue(workers.awaitClosed(2000)) }
    }
}
