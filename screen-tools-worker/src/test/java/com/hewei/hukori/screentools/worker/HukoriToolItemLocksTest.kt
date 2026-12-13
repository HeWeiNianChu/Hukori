package com.hewei.hukori.screentools.worker

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class HukoriToolItemLocksTest {
    @Test fun independentItemsProceedAndEntriesDisappearAfterTheLastOwner() {
        val entered = CountDownLatch(1); val leave = CountDownLatch(1); val other = CountDownLatch(1)
        val first = Thread { HukoriToolItemLocks.withItem("pin:first") { entered.countDown(); check(leave.await(3, TimeUnit.SECONDS)) } }.also(Thread::start)
        try {
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            val second = Thread { HukoriToolItemLocks.withItem("pin:other") { other.countDown() } }.also(Thread::start)
            assertTrue(other.await(3, TimeUnit.SECONDS)); second.join(3000)
            assertEquals(1, HukoriToolItemLocks.retainedKeys)
        } finally { leave.countDown(); first.join(3000) }
        assertEquals(0, HukoriToolItemLocks.retainedKeys)
    }
    @Test fun nestedOwnershipAndExceptionsDoNotDropTheOuterOwnersLock() {
        assertThrows(IllegalStateException::class.java) {
            HukoriToolItemLocks.withItem("pin:shared") {
                HukoriToolItemLocks.withItem("pin:shared") { assertEquals(1, HukoriToolItemLocks.retainedKeys) }
                assertEquals(1, HukoriToolItemLocks.retainedKeys); error("owned failure")
            }
        }
        assertEquals(0, HukoriToolItemLocks.retainedKeys)
    }
}
