package com.hewei.hukori.hook

import io.github.libxposed.api.XposedInterface
import org.junit.Assert.*
import org.junit.Test
import java.lang.reflect.Executable
import java.lang.reflect.Proxy
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED

/** Executes the production guard around controlled originals with exact sample Method objects. */
class QuickSettingsClickStageGuardTest {
    private class World {
        val loader = QuickSettingsClickContractsTest.Loader(QuickSettingsClickContractsTest().source)
        val members = SystemBarMembers(loader, { it })
        val contracts = QuickSettingsClickContracts(members)
        var held = 0
        val suspensions = QuickSettingsClickSuspensions(members, { held++; AutoCloseable { held-- } })
        val action = contracts.newAction()
        val request = Request(allocate(contracts.model))
        val guard = QuickSettingsClickStageGuard(contracts, suspensions, find = { if (it === action) request else null })
        val delivered = ArrayList<Result<Any?>>()
        val next = object : Continuation<Any?> {
            override val context = EmptyCoroutineContext
            override fun resumeWith(result: Result<Any?>) { delivered += result }
        }
        fun receiver(kind: QuickSettingsClickContracts.Kind, user: Int = 0): Pair<QuickSettingsClickContracts.Stage, Any> {
            val stage = contracts.stages.single { it.kind == kind }
            val receiver = allocate(stage.method.declaringClass)
            stage.owner?.set(receiver, request.model)
            stage.user?.set(receiver, allocate(contracts.user).also { contracts.user.getField("identifier").setInt(it, user) })
            return stage to receiver
        }
        fun run(stage: QuickSettingsClickContracts.Stage, receiver: Any, args: List<Any?>,
            original: (Array<Any?>) -> Any?): Any? {
            var calls = 0
            val chain = Proxy.newProxyInstance(XposedInterface.Chain::class.java.classLoader, arrayOf(XposedInterface.Chain::class.java)) { _, method, passed ->
                when (method.name) {
                    "getExecutable" -> stage.method as Executable
                    "getThisObject" -> receiver
                    "getArgs" -> args
                    "getArg" -> args[(passed[0] as Int)]
                    "proceed" -> {
                        calls++; check(calls == 1) { "original invoked twice" }
                        @Suppress("UNCHECKED_CAST")
                        original(if (passed.isNullOrEmpty()) args.toTypedArray() else passed[0] as Array<Any?>)
                    }
                    else -> error(method.name)
                }
            } as XposedInterface.Chain
            return guard.intercept(stage, chain)
        }
        fun clean() { assertEquals(0, held); assertTrue(suspensions.idle); suspensions.close(); assertTrue(suspensions.awaitClosed(0)) }
    }
    private class Request(override val model: Any) : QuickSettingsClickStageGuard.Request {
        override val user = 0
        override val inputFlow = Any()
        var cancelled = false
        var entered = 0
        var exited = 0
        val failures = ArrayList<Throwable>()
        override fun check() { check(!cancelled) { "owned input cancelled" } }
        override fun failed(failure: Throwable) { failures += failure }
        override fun entered(kind: QuickSettingsClickContracts.Kind) { entered++ }
        override fun exited(kind: QuickSettingsClickContracts.Kind, failure: Throwable?) { exited++; failure?.let(failures::add) }
        override fun noConsumer() = error("unexpected source")
        override fun producer(value: Any) = error("unexpected producer")
        override fun queued(kind: QuickSettingsClickContracts.Kind, job: Any) = error("unexpected child")
        override fun submitted() = error("unexpected submission")
    }
    companion object {
        private fun allocate(type: Class<*>): Any {
            val unsafe = Class.forName("sun.misc.Unsafe")
            val field = unsafe.getDeclaredField("theUnsafe").apply { isAccessible = true }
            return requireNotNull(unsafe.getMethod("allocateInstance", Class::class.java).invoke(field.get(null), type))
        }
    }
    @Test fun unownedInputPreservesOriginalArgumentsReturnAndError() {
        val w = World(); val (stage, receiver) = w.receiver(QuickSettingsClickContracts.Kind.POLICY, user = 10)
        val native = w.contracts.newAction(); val result = Any()
        assertSame(result, w.run(stage, receiver, listOf(native, w.next)) {
            assertSame(native, it[0]); assertSame(w.next, it[1]); result
        })
        val error = IllegalArgumentException("native policy error")
        assertSame(error, assertThrows(IllegalArgumentException::class.java) {
            w.run(stage, receiver, listOf(native, w.next)) { throw error }
        })
        assertEquals(0, w.request.entered); assertTrue(w.request.failures.isEmpty()); w.clean()
    }
    @Test fun capturedWrongUserDropsOnlyOwnedActionBeforePolicySideEffects() {
        val w = World(); val (stage, receiver) = w.receiver(QuickSettingsClickContracts.Kind.POLICY, user = 10)
        assertSame(w.contracts.unit, w.run(stage, receiver, listOf(w.action, w.next)) { fail("wrong-user policy ran"); Unit })
        assertEquals(1, w.request.failures.size); assertEquals(0, w.request.entered)
        assertTrue(w.delivered.isEmpty()); w.clean()
    }
    @Test fun upstreamObservationCannotHideOwnedInputFromDownstreamUserGuard() {
        val w = World()
        val (outer, outerReceiver) = w.receiver(QuickSettingsClickContracts.Kind.FALSE_FILTER)
        val (inner, innerReceiver) = w.receiver(QuickSettingsClickContracts.Kind.POLICY, user = 10)
        assertSame(w.contracts.unit, w.run(outer, outerReceiver, listOf(w.action, w.next)) { args ->
            w.run(inner, innerReceiver, listOf(w.action, args[1])) { fail("wrong-user downstream policy ran"); Unit }
        })
        assertEquals(1, w.request.entered); assertEquals(1, w.request.exited)
        assertEquals(1, w.request.failures.size); w.clean()
    }
    @Test fun nestedInitialStagesKeepDistinctObservationAndExitCounts() {
        val w = World()
        val (outer, outerReceiver) = w.receiver(QuickSettingsClickContracts.Kind.FALSE_FILTER)
        val (inner, innerReceiver) = w.receiver(QuickSettingsClickContracts.Kind.POLICY)
        assertSame(w.contracts.unit, w.run(outer, outerReceiver, listOf(w.action, w.next)) { args ->
            w.run(inner, innerReceiver, listOf(w.action, args[1])) {
                assertEquals(2, w.held); assertEquals(2, w.request.entered)
                w.contracts.unit
            }
        })
        assertEquals(2, w.request.exited); assertTrue(w.request.failures.isEmpty()); w.clean()
    }
    @Test fun originalPolicyResumptionWithNullInputStillChecksCancellation() {
        val w = World(); val (stage, receiver) = w.receiver(QuickSettingsClickContracts.Kind.POLICY)
        var wrapped: Any? = null
        assertSame(COROUTINE_SUSPENDED, w.run(stage, receiver, listOf(w.action, w.next)) { wrapped = it[1]; COROUTINE_SUSPENDED })
        assertEquals(1, w.held); assertEquals(1, w.request.entered); assertEquals(0, w.request.exited)
        w.request.cancelled = true
        assertSame(w.contracts.unit, w.run(stage, receiver, listOf(null, wrapped)) { fail("cancelled resumed policy ran"); Unit })
        assertEquals(1, w.request.failures.size)
        @Suppress("UNCHECKED_CAST") (wrapped as Continuation<Any?>).resumeWith(Result.success(w.contracts.unit))
        assertEquals(1, w.request.exited); assertTrue(w.delivered.single().isSuccess); w.clean()
    }
    @Test fun originalSynchronousFailurePropagatesOnceAndStillClosesStage() {
        val w = World(); val (stage, receiver) = w.receiver(QuickSettingsClickContracts.Kind.POLICY)
        val error = IllegalStateException("original failure")
        assertSame(error, assertThrows(IllegalStateException::class.java) {
            w.run(stage, receiver, listOf(w.action, w.next)) { throw error }
        })
        assertEquals(1, w.request.entered); assertEquals(1, w.request.exited)
        assertSame(error, w.request.failures.single()); w.clean()
    }
    @Test fun localObservationRefusalCannotFallThroughOrCancelBorrowedCollector() {
        val w = World(); val (stage, receiver) = w.receiver(QuickSettingsClickContracts.Kind.POLICY)
        w.suspensions.close()
        assertSame(w.contracts.unit, w.run(stage, receiver, listOf(w.action, w.next)) { fail("refused original ran"); Unit })
        assertEquals(1, w.request.entered); assertEquals(1, w.request.exited)
        assertTrue(w.delivered.isEmpty()); w.clean()
    }
}
