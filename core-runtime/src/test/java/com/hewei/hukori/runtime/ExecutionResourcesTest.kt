package com.hewei.hukori.runtime

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class ExecutionResourcesTest {
    @Test fun retainedInitializationIsSharedAndRunsOutsideTheScopeLock() {
        val scope=ExecutionResources();val token=RunToken(executionResources=scope)
        val executor=Executors.newSingleThreadExecutor();val entered=CountDownLatch(1);val finish=CountDownLatch(1)
        val closes=AtomicInteger()
        try {
            val acquisition=executor.submit {scope.retain("screen",token) {entered.countDown();check(finish.await(2,TimeUnit.SECONDS));AutoCloseable {closes.incrementAndGet()}}}
            assertTrue(entered.await(2,TimeUnit.SECONDS))
            // Must not wait for a blocked source initializer while holding the resource lock.
            val retired = scope.closeCompletion()
            assertFalse(retired.isDone)
            assertThrows(IllegalStateException::class.java) { scope.close() }
            finish.countDown()
            assertThrows(java.util.concurrent.ExecutionException::class.java) {acquisition.get(2,TimeUnit.SECONDS)}
            retired.get(2, TimeUnit.SECONDS)
            assertEquals(1,closes.get())
        } finally {finish.countDown();scope.close();executor.shutdownNow()}
        val shared=ExecutionResources();val creates=AtomicInteger()
        try {repeat(3){shared.retain("screen",RunToken()){creates.incrementAndGet();AutoCloseable{}}};assertEquals(1,creates.get())}
        finally {shared.close()}
    }
    @Test fun retainsOutputsUntilRunEndsAndReleasesLateArrivals() {
        val scope=ExecutionResources();val closes=AtomicInteger()
        val root=RunToken(executionResources=scope);val child=RunToken(executionResources=root.executionResources)
        child.ownUntilExecutionEnds(AutoCloseable { closes.incrementAndGet() })
        child.cancelled=true
        assertEquals(0,closes.get())
        scope.close();scope.close();assertEquals(1,closes.get())
        root.ownUntilExecutionEnds(AutoCloseable { closes.incrementAndGet() });assertEquals(2,closes.get())
    }
    @Test fun racingRunExitAndCaptureCompletionReleaseExactlyOnce() {
        val executor=Executors.newFixedThreadPool(2)
        try { repeat(100) {
            val scope=ExecutionResources();val start=CountDownLatch(1);val closes=AtomicInteger()
            val own=executor.submit { start.await();scope.own(AutoCloseable { closes.incrementAndGet() }) }
            val exit=executor.submit<java.util.concurrent.CompletableFuture<Unit>> { start.await();scope.closeCompletion() }
            start.countDown();own.get(2,TimeUnit.SECONDS);exit.get(2,TimeUnit.SECONDS).get(2,TimeUnit.SECONDS)
            assertEquals(1,closes.get())
        } } finally { executor.shutdownNow() }
    }
    @Test fun capacityAndFailureDoNotLeakOtherOutputs() {
        val scope=ExecutionResources();val closes=AtomicInteger()
        repeat(128) { scope.own(AutoCloseable { closes.incrementAndGet() }) }
        assertThrows(IllegalStateException::class.java) { scope.own(AutoCloseable { closes.incrementAndGet() }) }
        assertEquals(1,closes.get());scope.close();assertEquals(129,closes.get())
        val failing=ExecutionResources();failing.own(AutoCloseable { closes.incrementAndGet() });failing.own(AutoCloseable { error("fixture failure") })
        assertThrows(IllegalStateException::class.java) { failing.close() };assertEquals(130,closes.get())
    }
    @Test fun failedCloseKeepsItsHandleAndOnlyExplicitRecoveryRetries() {
        val resources = ExecutionResources()
        val successful = AtomicInteger()
        val attempted = AtomicInteger()
        val failure = IllegalStateException("owned close failed")
        resources.own(AutoCloseable { successful.incrementAndGet() })
        resources.own(AutoCloseable { attempted.incrementAndGet(); throw failure })
        assertSame(failure, assertThrows(IllegalStateException::class.java) { resources.close() })
        assertEquals(1, successful.get())
        assertEquals(1, resources.unresolvedCount)
        assertSame(failure, assertThrows(java.util.concurrent.ExecutionException::class.java) {
            resources.closeCompletion().get(2, TimeUnit.SECONDS)
        }.cause)
        assertEquals(1, attempted.get())
        assertSame(failure, assertThrows(IllegalStateException::class.java) { resources.close() })
        assertEquals(2, attempted.get())
        assertEquals(1, resources.unresolvedCount)
    }
    @Test fun lateFailedCloseRetainsItsHandle() {
        val resources = ExecutionResources()
        resources.close()
        val failure = IllegalStateException("late cleanup failed")
        assertSame(failure, assertThrows(IllegalStateException::class.java) {
            resources.own(AutoCloseable { throw failure })
        })
        assertEquals(1, resources.unresolvedCount)
        assertSame(failure, assertThrows(IllegalStateException::class.java) { resources.close() })
    }

    @Test fun initializationThatFinishesAfterClosePublishesItsActualCleanupFailure() {
        val resources = ExecutionResources()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val worker = Executors.newSingleThreadExecutor()
        val failure = IllegalStateException("late initialized resource failed to close")
        try {
            val acquired = worker.submit {
                resources.retain("late", RunToken()) {
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                    AutoCloseable { throw failure }
                }
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val retired = resources.closeCompletion()
            assertFalse(retired.isDone)
            assertEquals(1, resources.unresolvedCount)
            release.countDown()
            assertThrows(java.util.concurrent.ExecutionException::class.java) { acquired.get(5, TimeUnit.SECONDS) }
            assertSame(failure, assertThrows(java.util.concurrent.ExecutionException::class.java) {
                retired.get(5, TimeUnit.SECONDS)
            }.cause)
            assertEquals(1, resources.unresolvedCount)
            assertSame(failure, assertThrows(IllegalStateException::class.java) { resources.close() })
        } finally { release.countDown(); worker.shutdownNow() }
    }

    @Test fun concurrentCloseSharesOneCompletionUntilTheActualResourceReturns() {
        val resources = ExecutionResources()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val closes = AtomicInteger()
        val worker = Executors.newSingleThreadExecutor()
        resources.own(AutoCloseable {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            closes.incrementAndGet()
        })
        try {
            val first = worker.submit<java.util.concurrent.CompletableFuture<Unit>> { resources.closeCompletion() }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val second = resources.closeCompletion()
            assertFalse(second.isDone)
            assertThrows(IllegalStateException::class.java) { resources.close() }
            release.countDown()
            assertSame(second, first.get(5, TimeUnit.SECONDS))
            second.get(5, TimeUnit.SECONDS)
            assertEquals(1, closes.get())
            assertEquals(0, resources.unresolvedCount)
        } finally { release.countDown(); worker.shutdownNow() }
    }

}
