package com.hewei.hukori.hook

import com.hewei.hukori.ipc.GenerationGate
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class ManagerRegistrationTest {
    private fun await(latch: CountDownLatch) = assertTrue("Owned event did not arrive", latch.await(3, TimeUnit.SECONDS))
    private fun barrier(registration: ManagerRegistration) {
        val worker = ManagerRegistration::class.java.getDeclaredField("worker").apply { isAccessible = true }
            .get(registration) as ThreadPoolExecutor
        // Test-only completion barrier: wait for queue capacity, without retries or sleeps.
        val done = FutureTask { Unit }
        assertTrue(worker.queue.offer(done, 3, TimeUnit.SECONDS))
        done.get(3, TimeUnit.SECONDS)
    }

    @Test fun aBurstDuringABlockedRegistrationLeavesOneTailDemand() {
        val entered = CountDownLatch(1); val release = CountDownLatch(1); val tail = CountDownLatch(1)
        val calls = AtomicInteger(); val errors = AtomicInteger(); val gate = GenerationGate()
        val registration = ManagerRegistration(gate, {
            when (calls.incrementAndGet()) {
                1 -> { entered.countDown(); await(release) }
                2 -> tail.countDown()
                else -> error("Unbounded duplicate registration")
            }
        }, { errors.incrementAndGet() })
        try {
            registration.request(); await(entered)
            repeat(10000) { registration.request() }
            assertEquals(1, calls.get()); assertEquals(1L, gate.active)
            release.countDown(); await(tail); barrier(registration)
            assertEquals(2, calls.get()); assertEquals(0, errors.get()); assertEquals(0L, gate.active)
        } finally { release.countDown(); registration.close(); assertTrue(registration.awaitClosed(3000)) }
    }

    @Test fun pendingDemandSurvivesAnInFlightFailure() {
        val entered = CountDownLatch(1); val release = CountDownLatch(1); val recovered = CountDownLatch(1)
        val calls = AtomicInteger(); val failures = AtomicInteger(); val gate = GenerationGate()
        val registration = ManagerRegistration(gate, {
            if (calls.incrementAndGet() == 1) { entered.countDown(); await(release); error("Owned failure") }
            recovered.countDown()
        }, { failures.incrementAndGet(); error("Even reporting may fail") })
        try {
            registration.request(); await(entered); registration.request(); release.countDown()
            await(recovered); barrier(registration)
            assertEquals(2, calls.get()); assertEquals(1, failures.get()); assertEquals(0L, gate.active)
        } finally { release.countDown(); registration.close(); assertTrue(registration.awaitClosed(3000)) }
    }

    @Test fun pausedAdmissionDoesNotLeaveAStickyPendingFlag() {
        val gate = GenerationGate(); val connected = CountDownLatch(1); val calls = AtomicInteger()
        val registration = ManagerRegistration(gate, { calls.incrementAndGet(); connected.countDown() }, { throw it })
        try {
            gate.pause(); registration.request(); barrier(registration); assertEquals(0, calls.get())
            gate.resume(); registration.request(); await(connected); barrier(registration)
            assertEquals(1, calls.get()); assertEquals(0L, gate.active)
        } finally { registration.close(); assertTrue(registration.awaitClosed(3000)) }
    }

    @Test fun closeWaitsForRealExitAndDiscardsOnlyUnstartedDemand() {
        val entered = CountDownLatch(1); val release = CountDownLatch(1); val calls = AtomicInteger()
        val gate = GenerationGate()
        val registration = ManagerRegistration(gate, { calls.incrementAndGet(); entered.countDown(); await(release) }, { throw it })
        try {
            registration.request(); await(entered); registration.request(); registration.close()
            assertFalse(registration.awaitClosed(20)); assertEquals(1L, gate.active)
            release.countDown(); assertTrue(registration.awaitClosed(3000)); assertEquals(0L, gate.active)
            registration.request(); assertEquals(1, calls.get())
        } finally { release.countDown(); registration.close(); assertTrue(registration.awaitClosed(3000)) }
    }

    @Test fun failureDoesNotScheduleItsOwnRetry() {
        val failed = CountDownLatch(1); val calls = AtomicInteger()
        val registration = ManagerRegistration(GenerationGate(), { calls.incrementAndGet(); error("Owned rejection") }, { failed.countDown() })
        try {
            registration.request(); await(failed); barrier(registration); registration.close()
            assertTrue(registration.awaitClosed(3000)); assertEquals(1, calls.get())
        } finally { registration.close(); assertTrue(registration.awaitClosed(3000)) }
    }
}
