package com.hewei.hukori.hook

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn

import org.junit.Assert.*
import org.junit.Test
import java.net.URLClassLoader
import java.util.ArrayDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.intrinsics.startCoroutineUninterceptedOrReturn

class QuickSettingsForeignCallsTest {
    private class Queue : CoroutineDispatcher() {
        val work = ArrayDeque<Runnable>()
        override fun dispatch(context: CoroutineContext, block: Runnable) { work.addLast(block) }
        fun drain() {
            repeat(100) { if (work.isEmpty()) return else work.removeFirst().run() }
            error("test coroutine queue did not drain")
        }
    }
    private fun operation(body: suspend () -> Any?): (Any) -> Any? = { continuation ->
        @Suppress("UNCHECKED_CAST")
        body.startCoroutineUninterceptedOrReturn(continuation as Continuation<Any?>)
    }
    private class World(capacity: Int = 32) {
        val queue = Queue()
        var leases = 0
        val calls = QuickSettingsForeignCalls(SystemBarMembers(requireNotNull(javaClass.classLoader)),
            { leases++; AutoCloseable { leases-- } }, capacity)
        fun clean() { assertTrue("owned calls still active", calls.idle); assertEquals(0, leases); assertTrue("owned dispatcher still queued", queue.work.isEmpty()) }
    }
    @Test fun immediateAndSuspendedResultsUseRealForeignJobCompletion() {
        val w = World()
        val immediate = w.calls.submit(w.queue, operation { "ready" })
        assertFalse(immediate.result.isDone); assertEquals(1, w.leases)
        w.queue.drain(); assertEquals("ready", immediate.result.get()); w.clean()
        val source = CompletableDeferred<String>()
        val suspended = w.calls.submit(w.queue, operation { source.await() })
        w.queue.drain(); assertFalse(suspended.result.isDone); assertEquals(1, w.leases)
        source.complete("resumed"); w.queue.drain()
        assertEquals("resumed", suspended.result.get()); w.clean()
    }
    @Test fun synchronousAndSuspendedFailuresStayInOwnedDeferred() {
        val w = World()
        val original = IllegalStateException("owned failure")
        val first = w.calls.submit(w.queue, operation { throw original })
        w.queue.drain()
        assertSame(original, assertThrows(ExecutionException::class.java) { first.result.get() }.cause)
        val source = CompletableDeferred<String>()
        val second = w.calls.submit(w.queue, operation { source.await() })
        w.queue.drain(); source.completeExceptionally(original); w.queue.drain()
        val resumedError = requireNotNull(assertThrows(ExecutionException::class.java) { second.result.get() }.cause)
        // Debug stacktrace recovery may copy the original exception and retain it as cause.
        assertEquals(original.javaClass, resumedError.javaClass)
        assertEquals(original.message, resumedError.message)
        assertTrue(resumedError === original || resumedError.cause === original)
        val third = w.calls.submit(w.queue, operation { 42 }); w.queue.drain()
        assertEquals(42, third.result.get()); w.clean()
    }
    @Test fun cancellationBeforeDispatchSkipsBodyAndReleasesOnlyAfterExit() {
        val w = World(); var entered = 0
        val call = w.calls.submit(w.queue, operation { entered++; 7 })
        call.cancel(); assertFalse(w.calls.idle); assertEquals(1, w.leases)
        w.queue.drain(); assertEquals(0, entered); assertTrue(call.result.isCompletedExceptionally); w.clean()
    }
    @Test fun cancellationWaitsForNonCancellableChildBeforeReleasingItsGeneration() {
        val w = World(); val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val call = w.calls.submit(w.queue, operation {
            coroutineScope {
                launch { withContext(NonCancellable) { entered.complete(Unit); release.await() } }
                "body finished but child remains"
            }
        })
        w.queue.drain(); assertTrue(entered.isCompleted)
        call.cancel(); w.calls.close(); w.queue.drain()
        assertFalse(call.result.isDone); assertFalse(w.calls.idle); assertEquals(1, w.leases)
        assertFalse(w.calls.awaitClosed(0))
        release.complete(Unit); w.queue.drain()
        assertTrue(call.result.isCompletedExceptionally); assertTrue(w.calls.awaitClosed(0)); w.clean()
    }
    @Test fun capacityAndCloseKeepBorrowedDispatcherReusable() {
        val w = World(capacity = 1); val blocker = CompletableDeferred<String>()
        val call = w.calls.submit(w.queue, operation { blocker.await() }); w.queue.drain()
        assertThrows(RejectedExecutionException::class.java) { w.calls.submit(w.queue, operation { 2 }) }
        assertEquals(1, w.leases)
        w.calls.close(); w.queue.drain(); assertTrue(call.result.isCompletedExceptionally); w.clean()
        assertThrows(RejectedExecutionException::class.java) { w.calls.submit(w.queue, operation { 3 }) }
        var ran = false; w.queue.dispatch(kotlin.coroutines.EmptyCoroutineContext, Runnable { ran = true }); w.queue.drain()
        assertTrue(ran); w.clean()
    }
    @Test fun failedGenerationReleasePreservesOriginalErrorAndNeverBlindlyRetries() {
        for (failOperation in listOf(false, true)) {
            val queue = Queue(); var attempts = 0
            val original = IllegalArgumentException("original failure")
            val release = IllegalStateException("release result unknown")
            val calls = QuickSettingsForeignCalls(SystemBarMembers(requireNotNull(javaClass.classLoader)), {
                AutoCloseable { attempts++; throw release }
            }, capacity = 1)
            val call = calls.submit(queue, operation { if (failOperation) throw original else 2 }); queue.drain()
            val failure = assertThrows(ExecutionException::class.java) { call.result.get() }.cause
            assertSame(if (failOperation) original else release, failure)
            if (failOperation) assertTrue(original.suppressed.any { it === release })
            assertFalse(calls.idle)
            assertThrows(RejectedExecutionException::class.java) { calls.submit(queue, operation { 3 }) }
            calls.close(); call.cancel(); calls.close(); queue.drain()
            assertFalse(calls.idle); assertEquals(1, attempts); assertFalse(calls.awaitClosed(0))
            assertTrue(queue.work.isEmpty())
        }
    }
    @Test fun reservationCoversRetainAndRejectionsAcquireNoLease() {
        val queue = Queue(); val entered = CountDownLatch(1); val resume = CountDownLatch(1)
        var retains = 0; var releases = 0; var invocations = 0
        val error = AtomicReference<Throwable?>()
        val calls = QuickSettingsForeignCalls(SystemBarMembers(requireNotNull(javaClass.classLoader)), {
            retains++; entered.countDown(); check(resume.await(5, TimeUnit.SECONDS))
            AutoCloseable { releases++ }
        }, capacity = 1)
        val thread = Thread { try { calls.submit(queue, operation { invocations++; 2 }) } catch (t: Throwable) { error.set(t) } }
        thread.start()
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS)); assertFalse(calls.idle)
            assertThrows(RejectedExecutionException::class.java) { calls.submit(queue, operation { 3 }) }
            assertEquals(1, retains); calls.close(); assertFalse(calls.awaitClosed(0))
            assertThrows(RejectedExecutionException::class.java) { calls.submit(queue, operation { 4 }) }
        } finally { resume.countDown(); thread.join(5000) }
        assertFalse(thread.isAlive); assertNull(error.get()); queue.drain()
        assertEquals(0, invocations); assertEquals(1, releases); assertTrue(calls.awaitClosed(0))
    }
    @Test fun retainingFailureRestoresCapacityWithoutStartingACoroutine() {
        val queue = Queue(); var reject = true; var releases = 0; var invocations = 0
        val original = IllegalStateException("retain failed")
        val calls = QuickSettingsForeignCalls(SystemBarMembers(requireNotNull(javaClass.classLoader)), {
            if (reject) throw original else AutoCloseable { releases++ }
        }, capacity = 1)
        assertSame(original, assertThrows(IllegalStateException::class.java) {
            calls.submit(queue, operation { invocations++; 2 })
        })
        assertTrue(calls.idle); assertTrue(queue.work.isEmpty()); assertEquals(0, invocations)
        reject = false; val call = calls.submit(queue, operation { invocations++; 3 }); queue.drain()
        assertEquals(3, call.result.get()); assertEquals(1, invocations); assertEquals(1, releases); assertTrue(calls.idle)
    }
    @Test fun repeatedLeaseIdentityCountsEachForeignCall() {
        val queue = Queue(); var retains = 0; var releases = 0
        val lease = AutoCloseable { releases++ }
        val calls = QuickSettingsForeignCalls(SystemBarMembers(requireNotNull(javaClass.classLoader)), {
            retains++; lease
        }, capacity = 2)
        val first = calls.submit(queue, operation { 1 }); val second = calls.submit(queue, operation { 2 })
        assertThrows(RejectedExecutionException::class.java) { calls.submit(queue, operation { 3 }) }
        assertEquals(2, retains); queue.drain()
        assertEquals(1, first.result.get()); assertEquals(2, second.result.get()); assertEquals(2, releases); assertTrue(calls.idle)
    }
    @Test fun blockedLeaseReleaseStillOwnsCapacityAndCannotBeClosedTwice() {
        val queue = Queue(); val entered = CountDownLatch(1); val resume = CountDownLatch(1)
        var releases = 0; val error = AtomicReference<Throwable?>()
        val calls = QuickSettingsForeignCalls(SystemBarMembers(requireNotNull(javaClass.classLoader)), {
            AutoCloseable { releases++; entered.countDown(); check(resume.await(5, TimeUnit.SECONDS)) }
        }, capacity = 1)
        val call = calls.submit(queue, operation { 1 })
        val thread = Thread { try { queue.drain() } catch (t: Throwable) { error.set(t) } }; thread.start()
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS)); assertFalse(call.result.isDone); assertFalse(calls.idle)
            assertThrows(RejectedExecutionException::class.java) { calls.submit(queue, operation { 2 }) }
            calls.close(); call.cancel(); assertFalse(calls.awaitClosed(0)); assertEquals(1, releases)
        } finally { resume.countDown(); thread.join(5000) }
        assertFalse(thread.isAlive); assertNull(error.get()); assertEquals(1, releases)
        assertTrue(call.result.isCompletedExceptionally); assertTrue(calls.awaitClosed(0)); assertTrue(queue.work.isEmpty())
    }
    @Test fun inlineDispatcherKeepsInitializationOwnedUntilStartReturns() {
        var leases = 0
        var observedAfterExecution = false
        val calls = QuickSettingsForeignCalls(SystemBarMembers(requireNotNull(javaClass.classLoader)), {
            leases++; AutoCloseable { leases-- }
        })
        val inline = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                block.run()
                assertEquals(1, leases)
                assertFalse(calls.idle)
                observedAfterExecution = true
            }
        }
        val call = calls.submit(inline, operation { "inline" })
        assertTrue(observedAfterExecution)
        assertEquals("inline", call.result.get())
        assertEquals(0, leases); assertTrue(calls.idle)
        calls.close(); assertTrue(calls.awaitClosed(0))
    }
    @Test fun coldFlowCannotCreateASecondOriginalProducer() {
        val w = World(); var entered = false
        val cold = flow { entered = true; emit(1) }
        assertThrows(IllegalArgumentException::class.java) { w.calls.collect(w.queue, cold) {} }
        assertFalse(entered); w.clean()
    }
    @Test fun sharedFlowSubscriptionUsesExistingProducerAndReleasesOnlyItsOwnCollector() {
        val w = World(); val sharedOwner = SupervisorJob(); val scope = CoroutineScope(sharedOwner + w.queue)
        var starts = 0; var exits = 0
        val source = MutableStateFlow(1)
        val shared = flow {
            starts++
            try { source.collect { emit(it) } } finally { exits++ }
        }.stateIn(scope, SharingStarted.WhileSubscribed(), 0)
        val foreignValues = mutableListOf<Any?>(); val ordinaryValues = mutableListOf<Int>()
        val ordinary = scope.launch { shared.collect { ordinaryValues += it } }
        val borrowed = w.calls.collect(w.queue, shared) { foreignValues += it }
        w.queue.drain(); assertEquals(1, starts)
        assertEquals(1, foreignValues.last()); assertEquals(1, ordinaryValues.last())
        borrowed.cancel(); w.queue.drain()
        assertTrue(borrowed.result.isCompletedExceptionally); assertEquals(0, exits); w.clean()
        source.value = 2; w.queue.drain()
        assertEquals(1, foreignValues.last()); assertEquals(2, ordinaryValues.last())
        ordinary.cancel(); w.queue.drain(); assertEquals(1, exits)
        sharedOwner.cancel(); w.queue.drain(); assertTrue(sharedOwner.isCompleted)
    }
    @Test fun collectorFailureDoesNotFailTheBorrowedSharedOwnerOrOtherCollector() {
        val w = World(); val source = MutableStateFlow(1); val values = mutableListOf<Any?>()
        val good = w.calls.collect(w.queue, source) { values += it }
        val bad = w.calls.collect(w.queue, source) { error("owned collector rejected value") }
        w.queue.drain()
        assertTrue(bad.result.isCompletedExceptionally); assertFalse(good.result.isDone)
        source.value = 2; w.queue.drain(); assertEquals(listOf(1, 2), values)
        good.cancel(); w.queue.drain(); w.clean()
    }
    @Test fun firstReturnsOnlyAfterOriginalProducerFinallyAndChildrenExit() {
        val w = World(); val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        var factories = 0; var closed = 0
        val call = w.calls.first(w.queue) {
            factories++
            kotlinx.coroutines.flow.channelFlow {
                try { send(7); awaitCancellation() }
                finally { withContext(NonCancellable) { entered.complete(Unit); release.await(); closed++ } }
            }
        }
        assertEquals(0, factories)
        w.queue.drain(); assertEquals(1, factories); assertTrue(entered.isCompleted)
        assertFalse(call.result.isDone); assertEquals(1, w.leases)
        release.complete(Unit); w.queue.drain()
        assertEquals(7, call.result.get()); assertEquals(1, closed); w.clean()
    }
    @Test fun firstPreservesNullEmptyAndProducerFailuresWithoutLeakingSubscriptions() {
        val w = World()
        val nullable = w.calls.first(w.queue) { kotlinx.coroutines.flow.flowOf<String?>(null) }
        w.queue.drain(); assertNull(nullable.result.get()); w.clean()
        val empty = w.calls.first(w.queue) { kotlinx.coroutines.flow.emptyFlow<Int>() }
        w.queue.drain()
        assertTrue(assertThrows(ExecutionException::class.java) { empty.result.get() }.cause is NoSuchElementException)
        val original = IllegalStateException("source factory failed")
        val failed = w.calls.first(w.queue) { throw original }
        w.queue.drain(); assertSame(original, assertThrows(ExecutionException::class.java) { failed.result.get() }.cause)
        w.clean()
    }
    @Test fun cancellingFirstBeforeDispatchNeverStartsTheSource() {
        val w = World(); var factories = 0
        val call = w.calls.first(w.queue) { factories++; kotlinx.coroutines.flow.flowOf(1) }
        call.cancel(); w.queue.drain()
        assertTrue(call.result.isCompletedExceptionally); assertEquals(0, factories); w.clean()
    }
    @Test fun separateKotlinLoaderSuspendsResumesAndRejectsWrongDispatcherIdentity() {
        val urls = arrayOf(requireNotNull(kotlin.Unit::class.java.protectionDomain).codeSource.location,
            requireNotNull(Job::class.java.protectionDomain).codeSource.location)
        val loader = object : URLClassLoader(urls, javaClass.classLoader) {
            // This owned test loader is not registered as parallel capable. Android API stubs
            // do not expose the JDK-specific getClassLoadingLock helper.
            override fun loadClass(name: String, resolve: Boolean): Class<*> = synchronized(this) {
                val type = findLoadedClass(name) ?: if (name.startsWith("kotlin.") || name.startsWith("kotlinx.coroutines."))
                    try { findClass(name) } catch (_: ClassNotFoundException) { super.loadClass(name, false) }
                    else super.loadClass(name, false)
                if (resolve) resolveClass(type)
                type
            }
        }
        val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "hukori-owned-foreign-coroutine") }
        var calls: QuickSettingsForeignCalls? = null
        try {
            assertNotSame(kotlin.Unit::class.java, loader.loadClass("kotlin.Unit"))
            val dispatcher = requireNotNull(loader.loadClass("kotlinx.coroutines.ExecutorsKt")
                .getMethod("from", java.util.concurrent.ExecutorService::class.java).invoke(null, executor))
            val active = QuickSettingsForeignCalls(SystemBarMembers(loader)).also { calls = it }
            assertThrows(IllegalArgumentException::class.java) { active.submit(Queue(), { 1 }) }
            val type = loader.loadClass("kotlinx.coroutines.CompletableDeferred")
            val source = loader.loadClass("kotlinx.coroutines.CompletableDeferredKt")
                .getMethod("CompletableDeferred", loader.loadClass("kotlinx.coroutines.Job")).invoke(null, null)
            val await = type.getMethod("await", loader.loadClass("kotlin.coroutines.Continuation"))
            val entered = java.util.concurrent.CountDownLatch(1)
            val call = active.submit(dispatcher) { continuation ->
                entered.countDown(); await.invoke(requireNotNull(source), continuation)
            }
            assertTrue(entered.await(2, TimeUnit.SECONDS)); assertFalse(call.result.isDone)
            type.getMethod("complete", Any::class.java).invoke(source, "cross-loader")
            assertEquals("cross-loader", call.result.get(2, TimeUnit.SECONDS))
            active.close(); assertTrue(active.awaitClosed(2000)); assertTrue(active.idle)
        } finally {
            calls?.close()
            assertTrue(calls?.awaitClosed(2000) != false)
            executor.shutdown(); assertTrue(executor.awaitTermination(2, TimeUnit.SECONDS)); loader.close()
        }
    }
}
