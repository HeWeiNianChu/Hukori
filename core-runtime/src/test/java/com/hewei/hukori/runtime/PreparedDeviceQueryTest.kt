package com.hewei.hukori.runtime

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger

class PreparedDeviceQueryTest {
    private class Ui:DeviceQueryDispatcher {
        val queue=LinkedBlockingQueue<Runnable>()
        var reject=false;var failRemove=false
        override fun isCurrentThread()=false
        override fun post(task:Runnable):Boolean { if(reject)return false;queue.add(task);return true }
        override fun remove(task:Runnable) { check(!failRemove) { "remove failed" };queue.remove(task) }
    }
    @Test fun preparationAndUiExecutionRetainOneOwnerAndDeliverOnlyOneValue() {
        val ui=Ui();val retired=AtomicInteger();var reads=0
        val q=PreparedDeviceQuery({ { reads++;42L } },ui) { retired.incrementAndGet() }
        q.run();assertEquals(0,reads);assertFalse(q.future.isDone);assertEquals(0,retired.get())
        val delivery=ui.queue.remove();delivery.run();delivery.run()
        assertEquals(42L,q.future.get());assertEquals(1,reads);assertEquals(1,retired.get())
    }
    @Test fun cancelledUiAndFailedRemovalAreNotConfusedWithActualRetirement() {
        val ui=Ui();val retired=AtomicInteger()
        val q=PreparedDeviceQuery<Long>({ { error("cancelled UI must not run") } },ui) { retired.incrementAndGet() }
        q.run();ui.failRemove=true
        assertThrows(IllegalStateException::class.java) { q.cancel {} };assertEquals(0,retired.get())
        ui.failRemove=false;q.cancel {};assertTrue(ui.queue.isEmpty());assertEquals(1,retired.get())
        q.cancel {};assertEquals(1,retired.get())
    }
    @Test fun failedRemovalKeepsOwnershipUntilLateDeliveryWithoutRunningTheCancelledRead() {
        val ui=Ui().apply { failRemove=true };val retired=AtomicInteger();var reads=0
        val q=PreparedDeviceQuery({ { reads++;7L } },ui) { retired.incrementAndGet() }
        q.run()
        assertThrows(IllegalStateException::class.java) { q.cancel {} }
        assertTrue(q.future.isCancelled);assertEquals(0,retired.get())
        val delivery=ui.queue.remove();delivery.run();delivery.run()
        assertEquals(0,reads);assertEquals(1,retired.get())
    }
    @Test fun failedPreparationRemovalRejectsLateWorkAndRetiresOnlyOnce() {
        val ui=Ui();val retired=AtomicInteger();var prepares=0
        val q=PreparedDeviceQuery({ prepares++;{ 7L } },ui) { retired.incrementAndGet() }
        assertThrows(IllegalStateException::class.java) { q.cancel { error("prepare removal failed") } }
        assertTrue(q.future.isCancelled);assertEquals(0,retired.get())
        q.run();q.run()
        assertEquals(0,prepares);assertTrue(ui.queue.isEmpty());assertEquals(1,retired.get())
    }
    @Test fun cancelDuringPreparationRetainsOwnerUntilActualReturnAndNeverPostsUi() {
        val ui=Ui();val entered=CountDownLatch(1);val release=CountDownLatch(1);val retired=CountDownLatch(1)
        val q=PreparedDeviceQuery({ entered.countDown();check(release.await(3,TimeUnit.SECONDS));{ 1L } },ui) { retired.countDown() }
        val worker=Executors.newSingleThreadExecutor()
        try {
            val running=worker.submit(q);assertTrue(entered.await(1,TimeUnit.SECONDS));q.cancel {}
            assertEquals(1L,retired.count);assertTrue(q.future.isCancelled)
            release.countDown();running.get(2,TimeUnit.SECONDS);assertEquals(0L,retired.count);assertTrue(ui.queue.isEmpty())
        } finally { release.countDown();worker.shutdownNow() }
    }
    @Test fun cancellationOfRunningUiDoesNotReleaseItsBorrowedInputs() {
        val ui=Ui();val entered=CountDownLatch(1);val release=CountDownLatch(1);val retired=CountDownLatch(1)
        val q=PreparedDeviceQuery({ { entered.countDown();check(release.await(3,TimeUnit.SECONDS));7L } },ui) { retired.countDown() }
        val worker=Executors.newSingleThreadExecutor()
        try {
            q.run();val running=worker.submit(ui.queue.remove());assertTrue(entered.await(1,TimeUnit.SECONDS))
            q.cancel {};assertEquals(1L,retired.count);release.countDown();running.get(2,TimeUnit.SECONDS)
            assertEquals(0L,retired.count);assertTrue(q.future.isCancelled)
        } finally { release.countDown();worker.shutdownNow() }
    }
    @Test fun rejectedDeliveryAndPreparationFailureRetireWithoutLeakingClosures() {
        val ui=Ui().apply { reject=true };val retired=AtomicInteger()
        val q=PreparedDeviceQuery({ { 0L } },ui) { retired.incrementAndGet() }
        q.run();assertTrue(q.future.isCompletedExceptionally);assertEquals(1,retired.get());assertTrue(ui.queue.isEmpty())
        val bad=PreparedDeviceQuery<Long>({ error("prepare failed") },ui) { retired.incrementAndGet() }
        bad.run();assertTrue(bad.future.isCompletedExceptionally);assertEquals(2,retired.get())
    }
}
