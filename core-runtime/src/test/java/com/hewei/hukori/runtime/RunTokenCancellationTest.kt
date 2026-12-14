package com.hewei.hukori.runtime

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CancellationException

class RunTokenCancellationTest {
    @Test fun independentOperationKeepsItsExplicitScope() {
        val token = RunToken.forScope(10)
        assertEquals(10L, token.executionScope)
        assertFalse(token.cancelled)
        assertThrows(IllegalArgumentException::class.java) { RunToken.forScope(-1) }
    }
    @Test fun cancellationNotifiesOnceAndClosingRemovesOnlyItsOwnListener() {
        val token=RunToken();var first=0;var second=0
        val a=token.onCancellation {first++};val b=token.onCancellation {second++}
        a.close();a.close();token.cancelled=true;token.cancelled=true
        assertEquals(0,first);assertEquals(1,second);b.close()
        assertThrows(CancellationException::class.java){token.check()}
    }
    @Test fun registrationAfterCancellationIsImmediatelyNotified() {
        val token=RunToken().apply {cancelled=true};var calls=0
        token.onCancellation {calls++}.use {assertEquals(1,calls)}
        assertEquals(1,calls)
    }
    @Test fun oneFailingListenerDoesNotPreventOtherWaitersOrTokenCancellation() {
        val token=RunToken();var calls=0
        token.onCancellation {error("listener")}.use {
            token.onCancellation {calls++}.use {token.cancelled=true}
        }
        assertEquals(1,calls);assertTrue(token.cancelled)
    }
    @Test fun deadlineAndNonCancelledTokensKeepTheirOriginalCheckSemantics() {
        val token=RunToken();token.check()
        token.deadlineNanos=System.nanoTime()-1
        assertThrows(DeadlineExceeded::class.java){token.check()};assertFalse(token.cancelled)
    }
    @Test fun concurrentRegistrationAndCancellationCannotLoseANotification() {
        val pool=java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            repeat(100) {
                val token=RunToken();val calls=java.util.concurrent.atomic.AtomicInteger()
                val ready=java.util.concurrent.CyclicBarrier(2)
                val register=pool.submit<AutoCloseable>{ready.await();token.onCancellation {calls.incrementAndGet()}}
                val cancel=pool.submit{ready.await();token.cancelled=true}
                val lease=register.get(2,java.util.concurrent.TimeUnit.SECONDS);cancel.get(2,java.util.concurrent.TimeUnit.SECONDS)
                assertEquals(1,calls.get());lease.close()
            }
        } finally {pool.shutdownNow()}
    }
}
