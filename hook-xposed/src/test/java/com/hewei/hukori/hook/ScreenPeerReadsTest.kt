package com.hewei.hukori.hook

import com.hewei.hukori.runtime.RunToken
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean

class ScreenPeerReadsTest {
    @Test fun cancellationReturnsBeforeEnteredCallExitsAndDoesNotReleaseItsResourceEarly() {
        val worker=ScreenPeerReads();val caller=Executors.newSingleThreadExecutor();val token=RunToken()
        val entered=CountDownLatch(1);val exit=CountDownLatch(1);val released=CountDownLatch(1)
        try {
            val call=caller.submit<Boolean> {
                try {worker.read(token,Long.MAX_VALUE) {
                    try {entered.countDown();check(exit.await(5,TimeUnit.SECONDS));"result"}finally{released.countDown()}
                };false}catch(_:CancellationException){true}
            }
            assertTrue(entered.await(1,TimeUnit.SECONDS));token.cancelled=true
            assertTrue(call.get(1,TimeUnit.SECONDS));assertEquals(1L,released.count);assertFalse(worker.isIdle())
            exit.countDown();assertTrue(released.await(1,TimeUnit.SECONDS))
            assertEquals("next",worker.read(RunToken(),System.nanoTime()+TimeUnit.SECONDS.toNanos(1)){"next"})
        }finally{exit.countDown();caller.shutdownNow();worker.close()}
    }
    @Test fun queuedTimeoutDoesNotExecuteAndFailureStillReleasesOwnedWork() {
        val worker=ScreenPeerReads();val caller=Executors.newSingleThreadExecutor()
        val entered=CountDownLatch(1);val exit=CountDownLatch(1);val executed=AtomicBoolean()
        try {
            val active=caller.submit<Unit>{worker.read(RunToken(),Long.MAX_VALUE){entered.countDown();exit.await(5,TimeUnit.SECONDS);Unit}}
            assertTrue(entered.await(1,TimeUnit.SECONDS))
            assertThrows(TimeoutException::class.java){worker.read(RunToken(),System.nanoTime()){executed.set(true)}}
            exit.countDown();active.get(1,TimeUnit.SECONDS)
            assertThrows(ExecutionException::class.java){worker.read(RunToken(),Long.MAX_VALUE){error("peer failure")}}
            assertFalse(executed.get())
        }finally{exit.countDown();caller.shutdownNow();worker.close()}
    }
}
