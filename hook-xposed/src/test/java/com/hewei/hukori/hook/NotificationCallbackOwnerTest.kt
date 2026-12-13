package com.hewei.hukori.hook

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.*

class NotificationCallbackOwnerTest {
    @Test fun nestedCallbacksPreventRetirementAndReportOnlyActualIdle() {
        var notifications = 0
        val owner = NotificationCallbackOwner { notifications++ }
        assertTrue(owner.enter()); assertTrue(owner.enter())
        assertFalse(owner.stopIfIdle()); owner.leave()
        assertFalse(owner.idle); assertEquals(0, notifications)
        owner.leave(); assertTrue(owner.stopIfIdle()); assertEquals(1, notifications)
        assertFalse(owner.enter()); assertTrue(owner.idle)
    }
    @Test fun staleGenerationCannotEnterAfterAnotherPreparationStarts() {
        val old = NotificationCallbackOwner {}; assertTrue(old.stopIfIdle())
        val next = NotificationCallbackOwner {}; assertTrue(next.enter())
        assertFalse(old.enter()); assertFalse(next.stopIfIdle()); next.leave(); assertTrue(next.stopIfIdle())
    }
    @Test fun borrowedScheduledExecutorRemovesOwnedWrapperAndKeepsOtherWork() {
        val executor = ScheduledThreadPoolExecutor(1).apply { removeOnCancelPolicy = true }
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        try {
            executor.execute { entered.countDown(); check(release.await(5, TimeUnit.SECONDS)) }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            val unrelated = executor.schedule({}, 1, TimeUnit.DAYS)
            val tasks = notificationRetirementTasks(executor)
            var ran = false; tasks.submit { ran = true }
            assertEquals(2, executor.queue.size)
            tasks.close(); assertTrue(tasks.awaitClosed(1000)); assertEquals(1, executor.queue.size)
            assertTrue(executor.queue.any { it === unrelated }); assertFalse(executor.isShutdown); assertFalse(ran)
            unrelated.cancel(false)
        } finally { release.countDown(); executor.shutdown(); assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS)) }
    }
}
