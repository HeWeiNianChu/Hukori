package com.hewei.hukori.runtime

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean

class CancellableWaitTest {
    @Test fun cancellationWakesAnUnlimitedWaitWithoutCancellingPhysicalWork() {
        val token=RunToken();val entered=CountDownLatch(1);val release=CountDownLatch(1)
        val retired=CountDownLatch(1)
        val query=OwnedDeviceQuery({ entered.countDown();release.await();42 }) { retired.countDown() }
        val platform=Executors.newSingleThreadExecutor();val caller=Executors.newSingleThreadExecutor()
        try {
            platform.execute(query);assertTrue(entered.await(2,TimeUnit.SECONDS))
            val waiting=caller.submit<Boolean> {
                try { token.awaitCompletion(query.future);false }
                catch(_:CancellationException) { !Thread.currentThread().isInterrupted }
            }
            token.cancelled=true
            assertTrue(waiting.get(2,TimeUnit.SECONDS))
            assertFalse(query.cancelQueued());assertFalse(query.future.isDone)
            assertEquals(1L,retired.count)
            release.countDown();assertTrue(retired.await(2,TimeUnit.SECONDS));assertEquals(42,query.future.get())
            assertFalse(caller.submit<Boolean> { Thread.currentThread().isInterrupted }.get())
        } finally { release.countDown();platform.shutdownNow();caller.shutdownNow() }
    }
    @Test fun deadlineAndLocalTimeoutRemainDifferentAndDoNotCancelFuture() {
        val task=CompletableFuture<Int>()
        assertThrows(TimeoutException::class.java) { RunToken().awaitCompletion(task,TimeUnit.MILLISECONDS.toNanos(10)) }
        val deadline=RunToken().apply { deadlineNanos=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(10) }
        assertThrows(DeadlineExceeded::class.java) { deadline.awaitCompletion(task) }
        assertFalse(task.isDone)
    }
    @Test fun cancellationAfterCompletionNeverInterruptsTheReusedThread() {
        val worker=Executors.newSingleThreadExecutor()
        try {
            repeat(1000) {
                val token=RunToken()
                assertEquals(42,worker.submit<Int> { token.awaitCompletion(CompletableFuture.completedFuture(42)) }.get())
                token.cancelled=true
                assertFalse(worker.submit<Boolean> { Thread.currentThread().isInterrupted }.get())
            }
        } finally { worker.shutdownNow() }
    }
    @Test fun cancellingQueuedQueryRetiresItAndNeverRunsTheBody() {
        val ran=AtomicBoolean();val retired=CountDownLatch(1)
        val query=OwnedDeviceQuery({ ran.set(true) }) { retired.countDown() }
        assertTrue(query.cancelQueued());query.run()
        assertEquals(0L,retired.count);assertFalse(ran.get());assertTrue(query.future.isCancelled)
    }
}
