package com.hewei.hukori.runtime

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class TimeExecutionLeaseTest {
    @Test fun synchronousRejectionReleasesOnlyAfterUserLockAndOnlyOnce() {
        val userLock=Any();val releases=AtomicInteger()
        val lease=TimeExecutionLease { assertFalse(Thread.holdsLock(userLock));releases.incrementAndGet() }
        synchronized(userLock) {lease.close();lease.close();assertEquals(0,releases.get())}
        lease.admissionFinished();lease.close();lease.admissionFinished()
        assertEquals(1,releases.get())
    }
    @Test fun asynchronousCompletionDuringAdmissionWaitsForHandoff() {
        val closed=CountDownLatch(1);val releases=AtomicInteger()
        val lease=TimeExecutionLease {releases.incrementAndGet()}
        val thread=Thread {lease.close();closed.countDown()}.apply {start()}
        assertTrue(closed.await(1,TimeUnit.SECONDS));assertEquals(0,releases.get())
        lease.admissionFinished();thread.join(1000);assertEquals(1,releases.get())
        val later=TimeExecutionLease {releases.incrementAndGet()}
        later.admissionFinished();assertEquals(1,releases.get());later.close();assertEquals(2,releases.get())
    }
}
