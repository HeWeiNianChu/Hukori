package com.hewei.hukori.data

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class PeerReadyNotifierTest {
    @Test fun blockedNotificationDoesNotBlockCallerAndBurstHasOnePendingInvalidation() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val completed = CountDownLatch(2)
        val calls = AtomicInteger()
        val caller = Thread.currentThread()
        val notifier = PeerReadyNotifier {
            assertNotSame(caller, Thread.currentThread())
            if (calls.incrementAndGet() == 1) {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
            completed.countDown()
        }
        try {
            notifier.signal()
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            repeat(1000) { notifier.signal() }
            assertEquals(1, calls.get())
            release.countDown()
            assertTrue(completed.await(2, TimeUnit.SECONDS))
        } finally { release.countDown(); notifier.close(); assertTrue(notifier.awaitClosed(2000)) }
        assertEquals(2, calls.get())
    }
}
