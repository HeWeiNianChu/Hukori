package com.hewei.hukori.hook

import org.junit.Assert.*
import org.junit.Test
import java.util.ArrayDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.ExecutionException
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeoutException

class QuickSettingsTileWorkTest {
    private class Queue : QuickSettingsTileWork.Queue {
        val pending = ArrayDeque<Runnable>()
        var accepting = true
        override fun post(work: Runnable): Boolean = accepting.also { if (it) pending.add(work) }
        fun next() { pending.removeFirst().run() }
    }
    private class World(val old: Boolean = false) {
        val worker = Queue(); val ui = Queue()
        var leases = 0
        val owner = QuickSettingsTileWork({ leases++; AutoCloseable { leases-- } }, capacity = 2)
        val foreign = Any()
        val listeners = mutableSetOf(foreign)
        var source = 1; var state = 0; var calls = 0; var clickCalls = 0
        var acquireFailure = false; var performFailure = false; var releaseFailure = false
        var releases = 0
        val events = mutableListOf<String>()
        fun plan(click: Boolean = false) = QuickSettingsTileWork.Plan(worker, ui, if (old) ui else worker,
            acquire = { token ->
                listeners += token; events += "acquire"
                if (acquireFailure) error("acquire failed after registration")
                worker.post(Runnable { events += "setListening"; ui.post(Runnable {
                    events += "lifecycle"; worker.post(Runnable { state = source; events += "initial-refresh" })
                }) })
            },
            release = { token ->
                releases++; events += "release"
                if (releaseFailure) error("release failed")
                listeners -= token
                worker.post(Runnable { ui.post(Runnable { events += "stopped" }) })
            },
            perform = {
                calls++; events += "perform"
                if (performFailure) error("refresh failed")
                state = source
                state
            },
            submitOnUi = if (!click) null else ({
                events += "click-wrapper"
                worker.post(Runnable {
                    assertEquals(2, listeners.size); clickCalls++; events += "click-handled"
                })
            }))
        fun drain() {
            // Finite deterministic test event loop, not a product state poll.
            repeat(100) {
                if (worker.pending.isEmpty() && ui.pending.isEmpty()) return
                if (worker.pending.isNotEmpty()) worker.next()
                if (ui.pending.isNotEmpty()) ui.next()
            }
            fail("queue traversal did not terminate")
        }
        fun assertClean() {
            assertTrue(owner.idle); assertEquals(setOf(foreign), listeners)
            assertEquals(0, leases); assertTrue(worker.pending.isEmpty()); assertTrue(ui.pending.isEmpty())
        }
    }
    @Test fun bothListenerLayoutsRefreshAfterUserSwitchAndPreserveForeignOwner() {
        for (old in listOf(false, true)) {
            val w = World(old)
            w.worker.post(Runnable { w.source = 2; w.events += "user-switch" })
            val request = w.owner.submit(w.plan())
            assertEquals(1, w.leases)
            w.drain()
            assertEquals(2, request.result.get())
            assertEquals(1, w.calls); assertEquals(1, w.releases)
            assertTrue(w.events.indexOf("user-switch") < w.events.indexOf("perform"))
            assertTrue(w.events.indexOf("stopped") >= 0)
            w.assertClean()
        }
    }
    @Test fun clickDispatchRunsOnceBeforeOwnListeningTokenIsRemoved() {
        for (old in listOf(false, true)) {
            val w = World(old); val request = w.owner.submit(w.plan(click = true)); w.drain()
            assertEquals(1, request.result.get()); assertEquals(1, w.clickCalls)
            assertTrue(w.events.indexOf("click-handled") < w.events.indexOf("release"))
            w.assertClean()
        }
    }
    @Test fun cancelledBeforeAcquireDoesNoBusinessWorkAndReleasesGeneration() {
        val w = World(); val request = w.owner.submit(w.plan()); request.cancel(); w.drain()
        assertTrue(request.result.isCompletedExceptionally)
        assertEquals(0, w.calls); assertEquals(0, w.releases); assertTrue(w.events.isEmpty())
        w.assertClean()
    }
    @Test fun cancelledAfterAcquireWaitsForCleanupAndDoesNotClick() {
        val w = World(); val request = w.owner.submit(w.plan(click = true))
        w.worker.next(); request.cancel()
        assertFalse(w.owner.idle); assertEquals(1, w.leases)
        w.drain(); assertTrue(request.result.isCompletedExceptionally)
        assertEquals(0, w.calls); assertEquals(0, w.clickCalls); w.assertClean()
    }
    @Test fun partialAcquireAndRefreshFailuresAreNotFalseStateOrLeakedListeners() {
        for (acquire in listOf(true, false)) {
            val w = World(); w.acquireFailure = acquire; w.performFailure = !acquire
            val request = w.owner.submit(w.plan()); w.drain()
            val error = assertThrows(ExecutionException::class.java) { request.result.get() }
            assertEquals(if (acquire) "acquire failed after registration" else "refresh failed", error.cause!!.message)
            assertEquals(1, w.releases); w.assertClean()
        }
    }
    @Test fun failedCleanupRetainsLeaseUntilExplicitCloseSuccessfullyRetriesIt() {
        val w = World(); w.releaseFailure = true
        val request = w.owner.submit(w.plan()); w.drain()
        assertTrue(request.result.isCompletedExceptionally)
        assertFalse(w.owner.idle); assertEquals(1, w.leases); assertEquals(2, w.listeners.size)
        w.releaseFailure = false; w.owner.close(); w.drain()
        assertTrue(w.owner.awaitClosed(1)); assertTrue(request.result.isCompletedExceptionally)
        w.assertClean()
    }
    @Test fun fullQueueAndClosedOwnerDoNotLeakTheirAdmissionLease() {
        val w = World(); w.owner.submit(w.plan()); w.owner.submit(w.plan())
        assertThrows(RejectedExecutionException::class.java) { w.owner.submit(w.plan()) }
        assertEquals(2, w.leases)
        w.owner.close()
        assertThrows(RejectedExecutionException::class.java) { w.owner.submit(w.plan()) }
        w.drain(); assertTrue(w.owner.awaitClosed(1)); w.assertClean()
    }
    @Test fun timeoutCancelsQueuedWorkWithoutAssumingItHasAlreadyExited() {
        val w = World()
        assertThrows(TimeoutException::class.java) { w.owner.execute(w.plan(click = true), 0) }
        assertFalse(w.owner.idle); assertEquals(1, w.leases)
        w.drain(); assertEquals(0, w.clickCalls); w.assertClean()
    }
    @Test fun rejectionBeforeAcquireIsTerminalButLostCleanupQueueRetainsOwnership() {
        val w = World(); w.worker.accepting = false
        val request = w.owner.submit(w.plan()); assertTrue(request.result.isCompletedExceptionally); w.assertClean()
        w.worker.accepting = true
        val second = w.owner.submit(w.plan()); w.worker.next()
        w.ui.accepting = false
        // Stage 1 is already queued; reject its startup UI barrier and retain the exact stage.
        w.drain()
        assertTrue(second.result.isCompletedExceptionally); assertFalse(w.owner.idle); assertEquals(1, w.leases)
        w.ui.accepting = true; w.owner.close(); w.drain(); w.assertClean()
    }
    @Test fun cancellationDuringRunningWorkRetainsLeaseUntilItReturnsAndCleanupDrains() {
        val worker = Queue(); val ui = Queue()
        val entered = java.util.concurrent.CountDownLatch(1)
        val finish = java.util.concurrent.CountDownLatch(1)
        var leases = 0; var releases = 0
        val owner = QuickSettingsTileWork({ leases++; AutoCloseable { leases-- } })
        val plan = QuickSettingsTileWork.Plan(worker, ui, worker, {}, { releases++ }, {
            entered.countDown(); check(finish.await(2, java.util.concurrent.TimeUnit.SECONDS)); 2
        })
        val request = owner.submit(plan)
        worker.next(); worker.next(); ui.next()
        val running = Thread({ worker.next() }, "hukori-owned-tile-inflight").apply { start() }
        try {
            assertTrue(entered.await(2, java.util.concurrent.TimeUnit.SECONDS))
            request.cancel(); owner.close()
            assertEquals(1, leases); assertFalse(owner.idle); assertFalse(request.result.isDone)
        } finally { finish.countDown(); running.join(2000) }
        assertFalse(running.isAlive)
        repeat(8) { if (worker.pending.isNotEmpty()) worker.next(); if (ui.pending.isNotEmpty()) ui.next() }
        assertTrue(request.result.isCompletedExceptionally); assertTrue(owner.idle)
        assertEquals(1, releases); assertEquals(0, leases); assertTrue(owner.awaitClosed(1))
    }

    @Test fun uiSubmissionRevalidatesTargetAndCancellationBeforeSubmitNeverClicks() {
        for (cancel in listOf(true, false)) {
            val worker = Queue(); val ui = Queue(); val listeners = mutableSetOf<Any>()
            var leases = 0; var submitted = 0; var targetValid = true
            val owner = QuickSettingsTileWork({ leases++; AutoCloseable { leases-- } })
            val request = owner.submit(QuickSettingsTileWork.Plan(worker, ui, worker,
                { listeners += it }, { listeners -= it }, { 2 }, {
                    check(targetValid) { "target replaced" }; submitted++
                }))
            worker.next(); worker.next(); ui.next(); worker.next()
            assertEquals(1, ui.pending.size); assertEquals(0, submitted)
            if (cancel) request.cancel() else targetValid = false
            ui.next()
            repeat(8) { if (worker.pending.isNotEmpty()) worker.next(); if (ui.pending.isNotEmpty()) ui.next() }
            assertTrue(request.result.isCompletedExceptionally); assertEquals(0, submitted)
            assertTrue(listeners.isEmpty()); assertEquals(0, leases); assertTrue(owner.idle)
        }
    }
    @Test fun uiWrapperFailureAfterPostingAndCancellationRetainTokenUntilWorkerDispatch() {
        for (old in listOf(false, true)) for (failAfterPost in listOf(false, true)) {
            val worker = Queue(); val ui = Queue(); val listeners = mutableSetOf<Any>()
            var leases = 0; var handled = 0; var released = false
            val owner = QuickSettingsTileWork({ leases++; AutoCloseable { leases-- } })
            val request = owner.submit(QuickSettingsTileWork.Plan(worker, ui, if (old) ui else worker,
                { listeners += it }, { assertEquals(1, handled); listeners -= it; released = true }, { 2 }, {
                    worker.post(Runnable { assertFalse(released); assertEquals(1, listeners.size); handled++ })
                    if (failAfterPost) error("wrapper failed after enqueue")
                }))
            if (old) ui.next() else worker.next()
            worker.next(); ui.next(); worker.next(); ui.next()
            request.cancel(); owner.close()
            assertFalse(released); assertEquals(1, leases); assertFalse(request.result.isDone)
            // Even the old public listener must not be removed on UI before the queued action.
            assertTrue(ui.pending.isEmpty())
            worker.next(); assertEquals(1, handled); assertFalse(released)
            repeat(8) { if (worker.pending.isNotEmpty()) worker.next(); if (ui.pending.isNotEmpty()) ui.next() }
            assertTrue(request.result.isCompletedExceptionally); assertTrue(released)
            assertEquals(0, leases); assertTrue(listeners.isEmpty()); assertTrue(owner.idle)
            assertTrue(owner.awaitClosed(1))
        }
    }

    @Test fun rejectedDispatchBarrierDoesNotReleaseTokenBeforeUnknownQueuedClick() {
        val worker = Queue(); val ui = Queue(); val listeners = mutableSetOf<Any>()
        var leases = 0; var handled = 0
        val owner = QuickSettingsTileWork({ leases++; AutoCloseable { leases-- } })
        val request = owner.submit(QuickSettingsTileWork.Plan(worker, ui, ui,
            { listeners += it }, { assertEquals(1, handled); listeners -= it }, { 2 }, {
                worker.post(Runnable { assertEquals(1, listeners.size); handled++ })
                worker.accepting = false
            }))
        ui.next(); worker.next(); ui.next(); worker.next(); ui.next()
        assertTrue(request.result.isCompletedExceptionally); assertFalse(owner.idle)
        assertEquals(1, leases); assertEquals(1, listeners.size); assertTrue(ui.pending.isEmpty())
        worker.accepting = true; owner.close()
        // The retry must requeue the failed dispatch barrier, not release on UI immediately.
        assertTrue(ui.pending.isEmpty()); assertEquals(1, leases)
        worker.next(); assertEquals(1, handled)
        repeat(8) { if (worker.pending.isNotEmpty()) worker.next(); if (ui.pending.isNotEmpty()) ui.next() }
        assertTrue(owner.idle); assertEquals(0, leases); assertTrue(listeners.isEmpty())
        assertTrue(owner.awaitClosed(1)); assertTrue(request.result.isCompletedExceptionally)
    }


    @Test fun cancellationAndPartialAcquireFailureDrainStartupBeforeRemovingListeningToken() {
        for (old in listOf(false, true)) for (failAcquire in listOf(false, true)) {
            val worker = Queue(); val ui = Queue(); val listeners = mutableSetOf<Any>()
            var leases = 0; var releases = 0; var refreshed = false; var businessCalls = 0
            val owner = QuickSettingsTileWork({ leases++; AutoCloseable { leases-- } })
            val request = owner.submit(QuickSettingsTileWork.Plan(worker, ui, if (old) ui else worker,
                acquire = { token ->
                    listeners += token
                    worker.post(Runnable { ui.post(Runnable {
                        worker.post(Runnable { assertEquals(1, listeners.size); refreshed = true })
                    }) })
                    if (failAcquire) error("startup failed after posting lifecycle")
                },
                release = { token -> assertTrue(refreshed); releases++; listeners -= token },
                perform = { businessCalls++; 2 },
                submitOnUi = { businessCalls++ }))
            if (old) ui.next() else worker.next()
            if (!failAcquire) request.cancel()
            // Run the worker ahead of UI, then UI ahead of worker. Startup must finish even when
            // cancellation/failure happens before either queue has processed its first barrier.
            repeat(8) { if (worker.pending.isNotEmpty()) worker.next() }
            assertEquals(0, releases); assertEquals(1, leases)
            repeat(8) { if (ui.pending.isNotEmpty()) ui.next() }
            assertEquals(0, releases); assertEquals(1, leases); assertFalse(refreshed)
            repeat(16) { if (worker.pending.isNotEmpty()) worker.next(); if (ui.pending.isNotEmpty()) ui.next() }
            assertTrue(refreshed); assertEquals(1, releases); assertEquals(0, businessCalls)
            assertTrue(request.result.isCompletedExceptionally); assertTrue(owner.idle)
            assertEquals(0, leases); assertTrue(listeners.isEmpty())
            assertTrue(worker.pending.isEmpty()); assertTrue(ui.pending.isEmpty())
        }
    }

    @Test fun rejectedStartupBarrierRetainsTokenAndResumesTheExactBarrierOnClose() {
        val worker = Queue(); val ui = Queue(); val listeners = mutableSetOf<Any>()
        var leases = 0; var releases = 0; var refreshed = false
        val owner = QuickSettingsTileWork({ leases++; AutoCloseable { leases-- } })
        val request = owner.submit(QuickSettingsTileWork.Plan(worker, ui, worker,
            acquire = { token ->
                listeners += token
                worker.post(Runnable { ui.post(Runnable { worker.post(Runnable { refreshed = true }) }) })
                worker.accepting = false
            },
            release = { token -> assertTrue(refreshed); releases++; listeners -= token },
            perform = { error("failed startup must never execute the request") }))
        worker.next()
        assertTrue(request.result.isCompletedExceptionally); assertFalse(owner.idle)
        assertEquals(0, releases); assertEquals(1, listeners.size); assertEquals(1, leases)
        worker.accepting = true; owner.close()
        repeat(8) { if (worker.pending.isNotEmpty()) worker.next() }
        assertEquals(0, releases)
        repeat(8) { if (ui.pending.isNotEmpty()) ui.next() }
        assertEquals(0, releases); assertFalse(refreshed)
        repeat(16) { if (worker.pending.isNotEmpty()) worker.next(); if (ui.pending.isNotEmpty()) ui.next() }
        assertTrue(refreshed); assertEquals(1, releases); assertEquals(0, leases)
        assertTrue(owner.idle); assertTrue(owner.awaitClosed(1)); assertTrue(listeners.isEmpty())
        assertTrue(request.result.isCompletedExceptionally)
    }

    private fun simplePlan(queue: Queue, perform: () -> Int = { 2 }) =
        QuickSettingsTileWork.Plan(queue, queue, queue, {}, {}, perform)
    private fun drain(queue: Queue) {
        repeat(32) { if (queue.pending.isEmpty()) return else queue.next() }
        error("finite queue did not drain")
    }

    @Test fun admissionReservationPrecedesRetainAndRejectsWithoutAcquiringALease() {
        val queue = Queue(); var retains = 0; var closes = 0
        val entered = CountDownLatch(1); val resume = CountDownLatch(1)
        val error = AtomicReference<Throwable?>()
        val owner = QuickSettingsTileWork({
            retains++; entered.countDown(); check(resume.await(5, TimeUnit.SECONDS))
            AutoCloseable { closes++ }
        }, capacity = 1)
        val thread = Thread { try { owner.submit(simplePlan(queue)) } catch (t: Throwable) { error.set(t) } }
        thread.start()
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS)); assertFalse(owner.idle)
            assertThrows(RejectedExecutionException::class.java) { owner.submit(simplePlan(queue)) }
            assertEquals(1, retains)
            owner.close(); assertFalse(owner.awaitClosed(0))
            assertThrows(RejectedExecutionException::class.java) { owner.submit(simplePlan(queue)) }
        } finally { resume.countDown(); thread.join(5000) }
        assertFalse(thread.isAlive); assertNull(error.get()); drain(queue)
        assertEquals(1, closes); assertTrue(owner.awaitClosed(0))
    }

    @Test fun retainFailureReturnsReservationAndDoesNotStartOriginalWork() {
        val queue = Queue(); val failure = IllegalStateException("retain failed")
        var reject = true; var closes = 0; var calls = 0
        val owner = QuickSettingsTileWork({ if (reject) throw failure else AutoCloseable { closes++ } }, capacity = 1)
        assertSame(failure, assertThrows(IllegalStateException::class.java) {
            owner.submit(simplePlan(queue) { calls++; 2 })
        })
        assertTrue(owner.idle); assertTrue(queue.pending.isEmpty()); assertEquals(0, calls)
        reject = false; val request = owner.submit(simplePlan(queue) { calls++; 2 }); drain(queue)
        assertEquals(2, request.result.get()); assertEquals(1, calls); assertEquals(1, closes); assertTrue(owner.idle)
    }

    @Test fun repeatedLeaseIdentityStillCountsEveryLegacyRequest() {
        val queue = Queue(); var closes = 0; var retains = 0
        val shared = AutoCloseable { closes++ }
        val owner = QuickSettingsTileWork({ retains++; shared }, capacity = 2)
        val one = owner.submit(simplePlan(queue)); val two = owner.submit(simplePlan(queue))
        assertThrows(RejectedExecutionException::class.java) { owner.submit(simplePlan(queue)) }
        assertEquals(2, retains); drain(queue)
        assertEquals(2, one.result.get()); assertEquals(2, two.result.get()); assertEquals(2, closes); assertTrue(owner.idle)
    }

    @Test fun blockedGenerationReleaseKeepsCapacityAndObservesCancellation() {
        val queue = Queue(); val entered = CountDownLatch(1); val resume = CountDownLatch(1)
        val error = AtomicReference<Throwable?>(); var closes = 0
        val owner = QuickSettingsTileWork({ AutoCloseable {
            closes++; entered.countDown(); check(resume.await(5, TimeUnit.SECONDS))
        } }, capacity = 1)
        val request = owner.submit(simplePlan(queue))
        val thread = Thread { try { drain(queue) } catch (t: Throwable) { error.set(t) } }; thread.start()
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS)); assertFalse(owner.idle); assertFalse(request.result.isDone)
            assertThrows(RejectedExecutionException::class.java) { owner.submit(simplePlan(queue)) }
            owner.close(); assertFalse(owner.awaitClosed(0)); assertEquals(1, closes)
        } finally { resume.countDown(); thread.join(5000) }
        assertFalse(thread.isAlive); assertNull(error.get()); assertTrue(request.result.isCompletedExceptionally)
        assertEquals(1, closes); assertTrue(owner.awaitClosed(0))
    }

    @Test fun failedGenerationReleaseKeepsOwnerAndOriginalErrorWithoutUnknownRetry() {
        for (originalFailure in listOf(false, true)) {
            val queue = Queue(); val original = IllegalArgumentException("original failed")
            val release = IllegalStateException("release outcome unknown"); var closes = 0
            val owner = QuickSettingsTileWork({ AutoCloseable { closes++; throw release } }, capacity = 1)
            val request = owner.submit(simplePlan(queue) { if (originalFailure) throw original else 2 })
            drain(queue)
            val failure = assertThrows(ExecutionException::class.java) { request.result.get() }.cause
            assertSame(if (originalFailure) original else release, failure)
            if (originalFailure) assertArrayEquals(arrayOf(release), original.suppressed)
            assertFalse(owner.idle)
            assertThrows(RejectedExecutionException::class.java) { owner.submit(simplePlan(queue)) }
            owner.close(); owner.close(); assertFalse(owner.awaitClosed(0))
            assertEquals(1, closes); assertTrue(queue.pending.isEmpty())
        }
    }

    @Test fun completionNotificationStaysWithinRequestCapacity() {
        val queue = Queue(); val owner = QuickSettingsTileWork(capacity = 1)
        val request = owner.submit(simplePlan(queue)); var notified = false
        val observer = request.result.thenAccept {
            assertFalse(owner.idle)
            assertThrows(RejectedExecutionException::class.java) { owner.submit(simplePlan(queue)) }
            notified = true
        }
        drain(queue); observer.get(); assertTrue(notified); assertTrue(owner.idle)
    }

}
