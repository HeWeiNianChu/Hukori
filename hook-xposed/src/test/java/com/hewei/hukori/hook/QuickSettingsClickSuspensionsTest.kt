package com.hewei.hukori.hook

import kotlinx.coroutines.Job
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.intrinsics.startCoroutineUninterceptedOrReturn
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class QuickSettingsClickSuspensionsTest {
    private class World(capacity: Int = 64, val release: (() -> Unit)? = null) {
        var held = 0
        val exits = ArrayList<Throwable?>()
        val delivered = ArrayList<Result<Any?>>()
        val tracker = QuickSettingsClickSuspensions(SystemBarMembers(requireNotNull(javaClass.classLoader)), {
            held++
            AutoCloseable { release?.invoke(); held-- }
        }, capacity)
        fun next(context: CoroutineContext = EmptyCoroutineContext, body: (Result<Any?>) -> Unit = { delivered += it }) =
            object : Continuation<Any?> {
                override val context = context
                override fun resumeWith(result: Result<Any?>) = body(result)
            }
        fun run(request: Any = Any(), next: Continuation<Any?> = next(), body: suspend () -> Any?): Any? =
            tracker.observe(request, next, { exits += it }) { completion ->
                @Suppress("UNCHECKED_CAST")
                body.startCoroutineUninterceptedOrReturn(completion as Continuation<Any?>)
            }
        fun clean() {
            assertTrue(tracker.idle); assertEquals(0, held)
            tracker.close(); assertTrue(tracker.awaitClosed(0))
        }
    }

    @Test fun directReturnAndThrowPreserveOriginalContractWithoutResumingCaller() {
        val w = World()
        val value = Any()
        assertSame(value, w.run { value })
        assertTrue(w.delivered.isEmpty()); assertEquals(listOf<Throwable?>(null), w.exits)
        val failure = IllegalArgumentException("original")
        assertSame(failure, assertThrows(IllegalArgumentException::class.java) { w.run { throw failure } })
        assertSame(failure, w.exits.last()); assertTrue(w.delivered.isEmpty()); w.clean()
    }

    @Test fun compilerContinuationKeepsRequestIdentityAcrossNullInputResume() {
        val w = World(); val request = Any(); lateinit var pending: Continuation<String>
        assertSame(COROUTINE_SUSPENDED, w.run(request) {
            val input = suspendCoroutineUninterceptedOrReturn<String> { pending = it; COROUTINE_SUSPENDED }
            "done:$input"
        })
        assertSame(request, w.tracker.token(pending)); assertFalse(w.tracker.idle); assertEquals(1, w.held)
        assertTrue(w.exits.isEmpty()); assertTrue(w.delivered.isEmpty())
        pending.resume("resumed")
        assertEquals("done:resumed", w.delivered.single().getOrThrow())
        assertNull(w.tracker.token(pending)); assertEquals(listOf<Throwable?>(null), w.exits); w.clean()
    }

    @Test fun unrelatedTrackerAndContinuationCannotBorrowRequestIdentity() {
        val w = World(); val other = World(); val request = Any(); lateinit var pending: Continuation<Unit>
        w.run(request) { suspendCoroutineUninterceptedOrReturn<Unit> { pending = it; COROUTINE_SUSPENDED }; "end" }
        assertSame(request, w.tracker.token(pending))
        assertNull(other.tracker.token(pending)); assertNull(w.tracker.token(w.next()))
        assertNull(w.tracker.token(null)); assertNull(w.tracker.token(Any()))
        pending.resume(Unit); w.clean(); other.clean()
    }

    @Test fun originalFailureIsForwardedAndLeaseIncludesDownstreamResume() {
        val w = World(); val error = IllegalStateException("original suspended failure")
        lateinit var pending: Continuation<Unit>
        val downstream = w.next { result ->
            assertSame(error, result.exceptionOrNull()); assertEquals(1, w.held)
            assertFalse(w.tracker.idle); assertTrue(w.exits.isEmpty()); w.delivered += result
        }
        w.run(next = downstream) { suspendCoroutineUninterceptedOrReturn<Unit> { pending = it; COROUTINE_SUSPENDED }; Unit }
        pending.resumeWithException(error)
        assertSame(error, w.exits.single()); assertSame(error, w.delivered.single().exceptionOrNull()); w.clean()
    }

    @Test fun inlineResumeCannotReleaseBeforeInitialInvocationReturns() {
        val w = World(); val request = Any()
        val returned = w.tracker.observe(request, w.next(), { w.exits += it }) { wrapper ->
            @Suppress("UNCHECKED_CAST") val continuation = wrapper as Continuation<Any?>
            assertSame(request, w.tracker.token(wrapper))
            continuation.resume("inline")
            assertEquals(1, w.held); assertFalse(w.tracker.idle); assertTrue(w.exits.isEmpty())
            COROUTINE_SUSPENDED
        }
        assertSame(COROUTINE_SUSPENDED, returned)
        assertEquals("inline", w.delivered.single().getOrThrow()); assertEquals(1, w.exits.size); w.clean()
    }

    @Test fun closeNeverCancelsBorrowedJobOrResumesOriginalStage() {
        val w = World(); val borrowed = Job(); lateinit var pending: Continuation<Unit>
        w.run(next = w.next(borrowed)) { suspendCoroutineUninterceptedOrReturn<Unit> { pending = it; COROUTINE_SUSPENDED }; "done" }
        w.tracker.close()
        assertTrue(borrowed.isActive); assertFalse(w.tracker.awaitClosed(0)); assertTrue(w.delivered.isEmpty())
        assertThrows(RejectedExecutionException::class.java) { w.run { fail("closed original ran") } }
        pending.resume(Unit)
        assertTrue(borrowed.isActive); w.clean(); borrowed.cancel()
    }

    @Test fun repeatedTokenStillReservesEveryStageBeforeRetain() {
        val w = World(capacity = 2); val request = Any(); val pending = ArrayList<Continuation<Unit>>()
        repeat(2) { w.run(request) { suspendCoroutineUninterceptedOrReturn<Unit> { pending += it; COROUTINE_SUSPENDED }; Unit } }
        assertEquals(2, w.held)
        assertThrows(RejectedExecutionException::class.java) { w.run(request) { fail("rejected original ran") } }
        assertEquals(2, w.held)
        pending[0].resume(Unit); assertEquals(1, w.held); assertFalse(w.tracker.idle)
        pending[1].resume(Unit); w.clean()
    }

    @Test fun retainFailureDoesNotInvokeOriginalOrLoseCapacity() {
        var attempts = 0
        val error = IllegalStateException("retain")
        val tracker = QuickSettingsClickSuspensions(SystemBarMembers(requireNotNull(javaClass.classLoader)), {
            attempts++; if (attempts == 1) throw error else AutoCloseable {}
        }, 1)
        val next = World().next()
        assertSame(error, assertThrows(IllegalStateException::class.java) {
            tracker.observe(Any(), next, { fail("unstarted exit") }) { fail("unstarted original"); Unit }
        })
        assertTrue(tracker.idle)
        assertEquals("next", tracker.observe(Any(), next, {}) { "next" })
        assertTrue(tracker.idle); tracker.close(); assertTrue(tracker.awaitClosed(0))
    }

    @Test fun failedReleaseKeepsOwnerOriginalFailureAndDoesNotReplayClose() {
        val releases = AtomicInteger(); val cleanup = IllegalStateException("release")
        val w = World(capacity = 1, release = { releases.incrementAndGet(); throw cleanup })
        val original = IllegalArgumentException("original")
        assertSame(original, assertThrows(IllegalArgumentException::class.java) { w.run { throw original } })
        assertSame(original, w.tracker.failures().single()); assertTrue(original.suppressed.contains(cleanup))
        assertFalse(w.tracker.idle); assertEquals(1, w.held)
        repeat(2) { w.tracker.close() }
        assertEquals(1, releases.get()); assertFalse(w.tracker.awaitClosed(0))
    }

    @Test fun blockedReleaseRemainsOwnedAndDoesNotBlockIndependentRequest() {
        val entered = CountDownLatch(1); val leave = CountDownLatch(1); val releases = AtomicInteger()
        val held = AtomicInteger(); val worker = Executors.newSingleThreadExecutor()
        val tracker = QuickSettingsClickSuspensions(SystemBarMembers(requireNotNull(javaClass.classLoader)), {
            held.incrementAndGet()
            AutoCloseable {
                if (releases.incrementAndGet() == 1) { entered.countDown(); check(leave.await(3, TimeUnit.SECONDS)) }
                held.decrementAndGet()
            }
        }, 2)
        try {
            val first = worker.submit<Any?> { tracker.observe(Any(), World().next(), {}) { "first" } }
            assertTrue(entered.await(2, TimeUnit.SECONDS)); assertFalse(tracker.idle); assertEquals(1, held.get())
            assertEquals("second", tracker.observe(Any(), World().next(), {}) { "second" })
            assertFalse(tracker.idle); assertEquals(1, held.get())
            tracker.close(); assertFalse(tracker.awaitClosed(0))
            leave.countDown(); assertEquals("first", first.get(2, TimeUnit.SECONDS))
            assertTrue(tracker.awaitClosed(0)); assertEquals(0, held.get())
        } finally { leave.countDown(); worker.shutdown(); assertTrue(worker.awaitTermination(3, TimeUnit.SECONDS)) }
    }

    @Test fun observerFailureStaysOwnedAndCannotThrowIntoOriginalContinuation() {
        val w = World(); val failure = IllegalStateException("observer")
        assertEquals("original result", w.tracker.observe(Any(), w.next(), { throw failure }) { "original result" })
        assertEquals(1, w.held); assertFalse(w.tracker.idle); assertSame(failure, w.tracker.failures().single())
        w.tracker.close(); assertFalse(w.tracker.awaitClosed(0))
    }
    @Test fun foreignKotlinLoaderKeepsItsContextResultAndContinuationIdentity() {
        val loader = object : java.net.URLClassLoader(arrayOf(kotlin.Unit::class.java.protectionDomain.codeSource.location), javaClass.classLoader) {
            override fun loadClass(name: String, resolve: Boolean): Class<*> = synchronized(this) {
                val type = findLoadedClass(name) ?: if (name.startsWith("kotlin."))
                    try { findClass(name) } catch (_: ClassNotFoundException) { super.loadClass(name, false) }
                    else super.loadClass(name, false)
                if (resolve) resolveClass(type)
                type
            }
        }
        try {
            val continuation = loader.loadClass("kotlin.coroutines.Continuation")
            assertNotSame(Continuation::class.java, continuation)
            val context = loader.loadClass("kotlin.coroutines.EmptyCoroutineContext").getField("INSTANCE").get(null)
            val marker = loader.loadClass("kotlin.coroutines.intrinsics.CoroutineSingletons").enumConstants
                .single { (it as Enum<*>).name == "COROUTINE_SUSPENDED" }
            val values = ArrayList<Any?>(); var held = 0; var exits = 0
            val next = java.lang.reflect.Proxy.newProxyInstance(loader, arrayOf(continuation)) { _, method, args ->
                when (method.name) {
                    "getContext" -> context
                    "resumeWith" -> { values += args[0]; null }
                    else -> error(method.name)
                }
            }
            val tracker = QuickSettingsClickSuspensions(SystemBarMembers(loader), { held++; AutoCloseable { held-- } })
            assertThrows(IllegalArgumentException::class.java) { tracker.observe(Any(), World().next(), {}) { Unit } }
            assertEquals(0, held)
            val request = Any(); var wrapped: Any? = null
            assertSame(marker, tracker.observe(request, next, { assertNull(it); exits++ }) {
                wrapped = it; assertSame(context, continuation.getMethod("getContext").invoke(it)); marker
            })
            assertSame(request, tracker.token(wrapped)); assertEquals(1, held)
            continuation.getMethod("resumeWith", Any::class.java).invoke(wrapped, "foreign result")
            assertEquals(listOf("foreign result"), values); assertEquals(1, exits); assertEquals(0, held)
            assertNull(tracker.token(wrapped)); tracker.close(); assertTrue(tracker.awaitClosed(0))
        } finally { loader.close() }
    }

}
