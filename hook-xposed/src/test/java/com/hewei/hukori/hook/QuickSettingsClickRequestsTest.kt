package com.hewei.hukori.hook

import kotlinx.coroutines.Job
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.flow.MutableSharedFlow
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.RejectedExecutionException

class QuickSettingsClickRequestsTest {
    private class Emission : QuickSettingsClickRequests.Emission {
        override val result = CompletableFuture<Any?>()
        override val exited = CompletableFuture<Unit>()
        var autoExit = true
        init { result.whenComplete { _, _ -> if (autoExit) exited.complete(Unit) } }
        var cancellations = 0
        var cancellationFailure: Throwable? = null
        override fun cancel() { cancellations++; cancellationFailure?.let { throw it } }
    }
    private class World(val capacity: Int = 16, val retainBody: (() -> AutoCloseable)? = null) {
        val loader = QuickSettingsClickContractsTest.Loader(QuickSettingsClickContractsTest().source, hostCoroutines = true)
        val members = SystemBarMembers(loader, { it })
        val contracts = QuickSettingsClickContracts(members)
        val jobs = QuickSettingsClickJobs(members)
        val flow = MutableSharedFlow<Any>()
        val queue = ArrayDeque<() -> Unit>()
        val emitted = ArrayList<Emission>()
        var held = 0
        var beforeEmissionReturned: (() -> Unit)? = null
        val requests = QuickSettingsClickRequests(contracts, { _, _, _, check ->
            check(); Emission().also { emitted += it; beforeEmissionReturned?.invoke() }
        }, jobs, { retainBody?.invoke() ?: run { held++; AutoCloseable { held-- } } }, { queue.addLast(it) }, capacity)
        val model: Any = run {
            val type = Class.forName("sun.misc.Unsafe")
            val field = type.getDeclaredField("theUnsafe").apply { isAccessible = true }
            type.getMethod("allocateInstance", Class::class.java).invoke(field.get(null), contracts.model)
        }
        fun submit() = requests.submit(model, 0, flow, Any()) {}
        fun drain() { var count = 0; while (queue.isNotEmpty()) { check(++count < 100) { "unexpected self-rescheduling" }; queue.removeFirst()() } }
        fun take(request: QuickSettingsClickRequests.Request, slot: Any = Any()): Any {
            requests.source.take(flow, slot, requests::find) { request.action }
            return slot
        }
        fun next(slot: Any) { requests.source.take(flow, slot, requests::find) { Any() } }
        fun done() { drain(); assertTrue(requests.idle); assertEquals(0, held); requests.close(); assertTrue(requests.awaitClosed(0)) }
    }
    /** Uses the production foreign-coroutine adapter and a live original input collector. */
    private class OriginalEmitterWorld(val holdCollector: Boolean = false) : AutoCloseable {
        val fixture = World()
        private val queue = ArrayDeque<() -> Unit>()
        val calls = QuickSettingsForeignCalls(fixture.members)
        var held = 0
        var consumed = 0
        val borrowedScope = Job()
        val releaseCollector = CompletableDeferred<Unit>()
        private val collector = CoroutineScope(borrowedScope + Dispatchers.Unconfined).launch {
            fixture.flow.collect { consumed++; if (holdCollector) releaseCollector.await() }
        }
        init {
            if (holdCollector) {
                // An unrelated native input owns the original collector before our request.
                val native = CoroutineScope(borrowedScope + Dispatchers.Unconfined).launch { fixture.flow.emit(Any()) }
                check(native.isCompleted && consumed == 1)
            }
        }
        val requests = QuickSettingsClickRequests(fixture.contracts, calls, fixture.jobs,
            { held++; AutoCloseable { held-- } }, { queue.addLast(it) })
        fun submit(dispatcher: CoroutineDispatcher, validate: () -> Unit = {}) =
            requests.submit(fixture.model, 0, fixture.flow, dispatcher, validate)
        fun drain() {
            var count = 0
            while (queue.isNotEmpty()) {
                check(++count < 100) { "unexpected self-rescheduling" }
                queue.removeFirst()()
            }
        }
        override fun close() {
            requests.close(); drain(); assertTrue(requests.awaitClosed(0))
            calls.close(); assertTrue(calls.awaitClosed(0))
            assertEquals(0, held); assertEquals(if (holdCollector) 1 else 0, consumed); assertTrue(borrowedScope.isActive)
            collector.cancel(); borrowedScope.complete(); fixture.done()
        }
    }
    @Test fun targetFailureBeforeOriginalEmitReleasesWithoutWaitingForSourceDelivery() = OriginalEmitterWorld().use { w ->
        val failure = IllegalStateException("target changed before original emit")
        val request = w.submit(Dispatchers.Unconfined) { throw failure }
        w.drain()
        assertSame(failure, assertThrows(ExecutionException::class.java) { request.result.get() }.cause)
        assertTrue(request.exited.isDone); assertTrue(w.requests.idle)
        assertEquals(1, w.fixture.flow.subscriptionCount.value)
    }
    @Test fun cancellationBeforeEmissionDispatchWaitsForRealExitThenReleasesWithoutDelivery() = OriginalEmitterWorld().use { w ->
        val work = ArrayDeque<Runnable>()
        val dispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) { work.addLast(block) }
        }
        val request = w.submit(dispatcher)
        assertEquals(1, work.size)
        val failure = IllegalStateException("cancel before original emit")
        request.cancel(failure); w.drain()
        assertSame(failure, assertThrows(ExecutionException::class.java) { request.result.get() }.cause)
        assertFalse(request.exited.isDone); assertEquals(1, w.held)
        work.removeFirst().run(); assertTrue(work.isEmpty()); w.drain()
        assertTrue(request.exited.isDone); assertTrue(w.requests.idle)
        assertEquals(1, w.fixture.flow.subscriptionCount.value)
    }
    @Test fun queuedEmitterCancellationIsReleasedAfterAnObservedOriginalSlotBoundary() = OriginalEmitterWorld(holdCollector = true).use { w ->
        val request = w.submit(Dispatchers.Unconfined)
        assertFalse(request.result.isDone); assertEquals(1, w.held)
        request.cancel(IllegalStateException("cancel queued emitter")); w.drain()
        assertTrue(w.calls.idle); assertFalse(request.exited.isDone)
        // The real cancellation removes the queued emitter. Simulate only the installed
        // take Hook around the real collector's next take; the native consumer stays active.
        val slots = synchronized(w.fixture.flow) { w.fixture.contracts.activeInputSlots(w.fixture.flow) }
        assertEquals(1, slots.size)
        w.requests.source.take(w.fixture.flow, slots.single(), w.requests::find) { w.releaseCollector.complete(Unit); Any() }
        w.drain(); assertTrue(request.exited.isDone); assertTrue(w.requests.idle)
        assertEquals(1, w.fixture.flow.subscriptionCount.value); assertEquals(1, w.consumed)
    }
    @Test fun noConsumerCompletesAsUnavailableAndReleasesOnlyAfterEmitterExit() {
        val w = World(); val request = w.submit(); request.noConsumer(); w.drain()
        assertFalse(request.result.isDone); assertEquals(1, w.held)
        w.emitted.single().result.complete(Unit); w.drain()
        assertThrows(ExecutionException::class.java) { request.result.get() }; w.done()
    }
    @Test fun emitterCompletingInsideOriginalTakeCannotHidePendingDelivery() {
        val w = World(); val r = w.submit(); val slot = Any()
        w.requests.source.take(w.flow, slot, w.requests::find) {
            w.emitted.single().result.complete(Unit); w.drain()
            assertFalse(r.result.isDone); assertEquals(1, w.held); r.action
        }
        w.drain(); assertFalse(r.result.isDone)
        w.requests.source.free(w.flow, slot) { null }; w.drain()
        assertTrue(r.result.isCompletedExceptionally); w.done()
    }
    @Test fun submittedResultDoesNotReleaseLiveOriginalHandlerOrPendingSlot() {
        val w = World(); val r = w.submit(); val slot = w.take(r)
        r.entered(QuickSettingsClickContracts.Kind.HANDLER); r.submitted()
        w.emitted.single().result.complete(Unit); w.drain()
        r.result.get(); assertEquals(1, w.held); assertSame(r, w.requests.find(r.action))
        r.exited(QuickSettingsClickContracts.Kind.HANDLER, null); w.drain(); assertEquals(1, w.held)
        w.next(slot); w.done()
    }
    @Test fun cancellationKeepsLateInputIdentityUntilTheOriginalCollectorMovesOn() {
        val w = World(); val r = w.submit(); val slot = w.take(r); val error = IllegalStateException("cancelled owned request")
        r.cancel(error); w.drain()
        assertSame(error, assertThrows(IllegalStateException::class.java) { r.check() })
        assertEquals(1, w.emitted.single().cancellations); assertSame(r, w.requests.find(r.action))
        w.emitted.single().result.complete(Unit); w.drain(); assertEquals(1, w.held)
        w.next(slot); w.done()
    }
    @Test fun producerCompletionDoesNotProveBufferedChannelConsumption() {
        val w = World(); val r = w.submit(); val slot = w.take(r)
        val collectScope = Job(); val producer = Job(collectScope)
        r.entered(QuickSettingsClickContracts.Kind.THROTTLE); r.producer(producer)
        r.exited(QuickSettingsClickContracts.Kind.THROTTLE, null)
        w.emitted.single().result.complete(Unit); w.next(slot); producer.complete(); w.drain()
        assertFalse(r.result.isDone); assertEquals(1, w.held); assertTrue(collectScope.isActive)
        r.entered(QuickSettingsClickContracts.Kind.MAP); r.entered(QuickSettingsClickContracts.Kind.HANDLER); r.submitted()
        r.exited(QuickSettingsClickContracts.Kind.HANDLER, null); r.exited(QuickSettingsClickContracts.Kind.MAP, null)
        w.done(); r.result.get(); assertTrue(collectScope.isActive); collectScope.complete()
    }
    @Test fun cancelledBufferedInputIsReleasedAfterItsActualMapArrival() {
        val w = World(); val r = w.submit(); val slot = w.take(r)
        val collectScope = Job(); val producer = Job(collectScope)
        r.entered(QuickSettingsClickContracts.Kind.THROTTLE); r.producer(producer)
        r.exited(QuickSettingsClickContracts.Kind.THROTTLE, null)
        w.emitted.single().result.complete(Unit); w.next(slot)
        r.cancel(IllegalStateException("cancel")); w.drain(); assertEquals(1, w.held)
        r.arrived(QuickSettingsClickContracts.Kind.MAP); w.requests.sourceCallbackExited(); w.done()
        assertTrue(producer.isActive); producer.complete(); collectScope.complete()
    }
    @Test fun originalCollectScopeExitDiscardsUnconsumedBufferedValue() {
        val w = World(); val r = w.submit(); val slot = w.take(r)
        val collectScope = Job(); val producer = Job(collectScope)
        r.entered(QuickSettingsClickContracts.Kind.THROTTLE); r.producer(producer)
        r.exited(QuickSettingsClickContracts.Kind.THROTTLE, null)
        w.emitted.single().result.complete(Unit); w.next(slot); w.drain(); assertFalse(r.result.isDone)
        collectScope.cancel(); w.drain(); assertTrue(r.result.isCompletedExceptionally); w.done()
    }
    @Test fun originalDelayCancelledBeforeBodyStartsIsAProvenDiscard() {
        val w = World(); val r = w.submit(); val slot = w.take(r)
        val collectScope = Job(); val producer = Job(collectScope); val delay = Job(producer)
        r.entered(QuickSettingsClickContracts.Kind.THROTTLE); r.producer(producer)
        r.queued(QuickSettingsClickContracts.Kind.DELAY, delay)
        r.exited(QuickSettingsClickContracts.Kind.THROTTLE, null)
        w.emitted.single().result.complete(Unit); w.next(slot); w.drain(); assertFalse(r.result.isDone)
        delay.cancel(); w.drain(); assertTrue(r.result.isCompletedExceptionally)
        w.done(); assertTrue(producer.isActive); assertTrue(collectScope.isActive)
        producer.complete(); collectScope.complete()
    }
    @Test fun detachedSendChildRemainsOwnedAfterDelayAndHandlerReturn() {
        val w = World(); val r = w.submit(); val slot = w.take(r)
        val collectScope = Job(); val producer = Job(collectScope); val delay = Job(producer); val send = Job(collectScope)
        r.entered(QuickSettingsClickContracts.Kind.THROTTLE); r.producer(producer); r.queued(QuickSettingsClickContracts.Kind.DELAY, delay)
        r.entered(QuickSettingsClickContracts.Kind.SEND); r.queued(QuickSettingsClickContracts.Kind.SEND, send)
        r.exited(QuickSettingsClickContracts.Kind.THROTTLE, null); delay.complete()
        r.entered(QuickSettingsClickContracts.Kind.MAP); r.submitted(); r.exited(QuickSettingsClickContracts.Kind.MAP, null)
        w.emitted.single().result.complete(Unit); w.next(slot); w.drain(); r.result.get(); assertEquals(1, w.held)
        r.exited(QuickSettingsClickContracts.Kind.SEND, null); w.drain(); assertEquals(1, w.held)
        send.complete(); w.done(); assertTrue(producer.isActive); producer.complete(); collectScope.complete()
    }
    @Test fun inputAndHandlerAdmissionNeverReplayTheSameOwnedAction() {
        val w = World(); val r = w.submit()
        assertTrue(r.admit(QuickSettingsClickContracts.Kind.FALSE_FILTER)); assertFalse(r.admit(QuickSettingsClickContracts.Kind.FALSE_FILTER))
        assertTrue(r.admit(QuickSettingsClickContracts.Kind.HANDLER)); assertFalse(r.admit(QuickSettingsClickContracts.Kind.HANDLER))
        r.noConsumer(); w.emitted.single().result.complete(Unit); w.done()
    }
    @Test fun earlyEmissionFailureCannotSealAnOwnerWhoseCancellationFailed() {
        val w = World(); val r = w.submit(); val emission = w.emitted.single()
        emission.autoExit = false; r.noConsumer()
        emission.result.completeExceptionally(IllegalStateException("cancel failed before coroutine exit")); w.drain()
        assertTrue(r.result.isCompletedExceptionally); assertEquals(1, w.held); assertSame(r, w.requests.find(r.action))
        emission.exited.complete(Unit); w.done()
    }
    @Test fun shutdownDuringEmissionCreationCancelsTheLatePublishedOwnedCoroutine() {
        val w = World()
        w.beforeEmissionReturned = { w.requests.close() }
        val r = w.submit(); w.drain()
        assertTrue(r.result.isCompletedExceptionally); assertEquals(1, w.emitted.single().cancellations)
        assertFalse(r.exited.isDone); assertEquals(1, w.held)
        w.emitted.single().result.complete(Unit); w.done(); assertTrue(r.exited.isDone)
    }
    @Test fun lateCancellationFailureDoesNotPretendThePublishedEmitterHasExited() {
        val w = World()
        w.beforeEmissionReturned = {
            w.emitted.single().cancellationFailure = IllegalStateException("owned cancellation failed")
            w.requests.close()
        }
        val r = w.submit(); w.drain()
        assertTrue(r.result.isCompletedExceptionally); assertEquals(1, w.emitted.single().cancellations)
        assertFalse(r.exited.isDone); assertEquals(1, w.held)
        w.emitted.single().result.complete(Unit); w.done(); assertTrue(r.exited.isDone)
    }
    @Test fun retainFailureNeverStartsEmissionAndReturnsCapacity() {
        var attempts = 0
        val error = IllegalStateException("retain")
        val w = World(capacity = 1) { attempts++; throw error }
        val r = w.submit(); w.drain(); assertTrue(w.emitted.isEmpty()); assertTrue(w.requests.idle)
        assertSame(error, assertThrows(ExecutionException::class.java) { r.result.get() }.cause)
        w.submit(); w.drain(); assertEquals(2, attempts); w.done()
    }
    @Test fun unknownReleaseFailureKeepsIdentityCapacityAndDoesNotReplayClose() {
        var closes = 0
        val w = World(capacity = 1) { AutoCloseable { closes++; error("release unknown") } }
        val r = w.submit(); r.noConsumer(); w.emitted.single().result.complete(Unit); w.drain()
        assertEquals(1, closes); assertFalse(w.requests.idle); assertSame(r, w.requests.find(r.action))
        assertThrows(RejectedExecutionException::class.java) { w.submit() }
        w.requests.close(); w.drain(); assertEquals(1, closes); assertFalse(w.requests.awaitClosed(0))
    }
}
