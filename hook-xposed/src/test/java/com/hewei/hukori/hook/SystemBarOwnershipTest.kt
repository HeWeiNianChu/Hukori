package com.hewei.hukori.hook

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class SystemBarOwnershipTest {
    @Test fun restoreRetainsLatestAuthoredValueAndRetriesFailedSetter() {
        val value = SystemBarOwnedValue(24)
        var current = 24
        value.force(0) { current = it }
        value.authored(current) // Reading back our own override does not destroy the saved height.
        assertEquals(24, value.original)
        value.authored(30)
        value.force(0) { current = it }
        assertThrows(IllegalStateException::class.java) { value.restore { error("setter failed") } }
        assertTrue(value.active)
        value.restore { current = it }
        assertEquals(30, current)
        assertFalse(value.active)
        value.force(0) { current = it }
        value.authored(0, replacement = true) // A newly authored layout is intentionally zero.
        value.restore { current = it }
        assertEquals(0, current)
    }
    @Test fun everyIndependentRestoreRunsAndOnlyFailuresRemainOwned() {
        val restores = SystemBarRestorations()
        val order = ArrayList<Int>()
        var fail = true
        restores.remember { order += 1 }
        restores.remember { order += 2; if (fail) error("restore failed") }
        restores.remember { order += 3 }
        assertNotNull(restores.restore())
        assertEquals(listOf(3,2,1), order)
        assertFalse(restores.empty)
        fail = false
        assertNull(restores.restore())
        assertEquals(listOf(3,2,1,2), order)
        assertTrue(restores.empty)
    }
    @Test fun queueCancellationRemovesWorkWithoutTouchingSubmittedAction() {
        val queue = LinkedBlockingQueue<Runnable>()
        val tasks = SystemBarTasks({ queue.add(it) }, { queue.remove(it) }, 2)
        val submitted = AtomicBoolean()
        val first = tasks.submit { submitted.set(true) }
        val second = tasks.submit { error("cancelled work ran") }
        assertThrows(RejectedExecutionException::class.java) { tasks.submit {} }
        second.cancelQueued()
        assertEquals(1, queue.size)
        queue.remove().run()
        assertTrue(submitted.get()); assertFalse(first.cancelQueued())
        tasks.close(); assertTrue(tasks.awaitClosed(200))
    }
    @Test fun closeDuringPostWaitsForPostAndRemovalToActuallyFinish() {
        val posting = CountDownLatch(1); val allowPost = CountDownLatch(1)
        val queue = LinkedBlockingQueue<Runnable>()
        val tasks = SystemBarTasks({ posting.countDown(); check(allowPost.await(2,TimeUnit.SECONDS)); queue.add(it) }, { queue.remove(it) })
        val failure = AtomicReference<Throwable?>()
        val producer = Thread { try { tasks.submit { error("closed task ran") } } catch (t:Throwable) { failure.set(t) } }
        producer.start(); assertTrue(posting.await(2,TimeUnit.SECONDS))
        tasks.close(); assertFalse(tasks.idle); assertFalse(tasks.awaitClosed(1))
        allowPost.countDown(); producer.join(2000)
        assertFalse(producer.isAlive); assertNull(failure.get()); assertTrue(queue.isEmpty())
        assertTrue(tasks.awaitClosed(200))
    }
    @Test fun futureCompletionCallbackStillOwnsTheWorkerAndCannotWaitForItself() {
        val executor = Executors.newSingleThreadExecutor()
        val tasks = SystemBarTasks({ executor.execute(it); true }, {})
        val started = CountDownLatch(1); val finish = CountDownLatch(1)
        val callback = CountDownLatch(1); val leaveCallback = CountDownLatch(1)
        val observed = CompletableFuture<Boolean>()
        val task = tasks.submit { started.countDown(); check(finish.await(2,TimeUnit.SECONDS)); 5 }
        assertTrue(started.await(2,TimeUnit.SECONDS))
        task.future.whenComplete { _, _ ->
            tasks.close()
            observed.complete(runCatching { tasks.awaitClosed(1) }.exceptionOrNull() is IllegalStateException)
            callback.countDown(); check(leaveCallback.await(2,TimeUnit.SECONDS))
        }
        finish.countDown(); assertTrue(callback.await(2,TimeUnit.SECONDS))
        assertTrue(observed.get()); assertFalse(tasks.idle); assertFalse(tasks.awaitClosed(1))
        leaveCallback.countDown(); assertTrue(tasks.awaitClosed(1000))
        executor.shutdown(); assertTrue(executor.awaitTermination(1,TimeUnit.SECONDS))
    }
    @Test fun failedRemovalRetainsOwnerUntilExplicitCloseRetries() {
        val queue = LinkedBlockingQueue<Runnable>()
        var fail = true
        val tasks = SystemBarTasks({ queue.add(it) }, { if (fail) error("remove failed"); queue.remove(it) })
        val task = tasks.submit { error("must not execute") }
        assertThrows(IllegalStateException::class.java) { task.cancelQueued() }
        assertFalse(tasks.idle)
        fail = false; tasks.close()
        assertTrue(tasks.awaitClosed(200)); assertTrue(queue.isEmpty())
    }
    @Test fun closeNotificationWaitsForResultCallbacksAndQueueRemoval() {
        val executor = Executors.newSingleThreadExecutor()
        val tasks = SystemBarTasks({ executor.execute(it); true }, {})
        val started = CountDownLatch(1); val returnValue = CountDownLatch(1)
        val callback = CountDownLatch(1); val leaveCallback = CountDownLatch(1)
        val closed = CountDownLatch(1)
        tasks.whenClosed { closed.countDown() }
        val task = tasks.submit { started.countDown(); check(returnValue.await(5,TimeUnit.SECONDS)); 1 }
        assertTrue(started.await(5,TimeUnit.SECONDS))
        task.future.whenComplete { _, _ -> callback.countDown(); check(leaveCallback.await(5,TimeUnit.SECONDS)) }
        try {
            returnValue.countDown(); assertTrue(callback.await(5,TimeUnit.SECONDS)); tasks.close()
            assertEquals(1L, closed.count); assertFalse(tasks.idle)
            leaveCallback.countDown(); assertTrue(closed.await(5,TimeUnit.SECONDS)); assertTrue(tasks.idle)
        } finally { returnValue.countDown(); leaveCallback.countDown(); tasks.close(); executor.shutdown(); assertTrue(executor.awaitTermination(5,TimeUnit.SECONDS)) }
    }

}
