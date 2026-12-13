package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class PreparedPlanRetirementTest {
    private class Fixture {
        val fail=AtomicBoolean(true)
        val attempts=AtomicInteger()
        val successfulCloses=AtomicInteger()
        val reached=CountDownLatch(1)
        val failure=IllegalStateException("prepared resource close failed")
        fun register(handlers:CapabilityHandlers,failPreparingSecond:Boolean=false) {
            handlers.registerPrepared("test.prepared-retirement", { object:PreparedScript {
                override fun execute(bindings:Map<String,Any?>,token:RunToken):Any? = true
                override fun close() {
                    attempts.incrementAndGet();reached.countDown()
                    if(fail.get())throw failure
                }
            } },ConditionHandler {true})
            handlers.registerPrepared("test.prepared-independent", {
                if(failPreparingSecond)error("preparation failed")
                object:PreparedScript {
                    override fun execute(bindings:Map<String,Any?>,token:RunToken):Any? = true
                    override fun close() {successfulCloses.incrementAndGet()}
                }
            },ConditionHandler {true})
        }
        fun rule()=RuleDefinition(hook=null,actions=listOf(
            ScriptNode(provider="test.prepared-retirement"),ScriptNode(provider="test.prepared-independent")))
    }
    @Test fun failedLastRunPlanRetriesOnlyFailedScriptsWithoutDecrementingTwice() {
        LocalRuntimeHost(null,ShellExecutor()).use {host->
            val f=Fixture()
            val engine=RuleEngine("plan-last-run",host=host,configureHandlers={f.register(it)})
            try {
                // Transient plans have no stored-rule owner after execution.
                engine.runTransient(f.rule())
                assertTrue(f.reached.await(5,TimeUnit.SECONDS))
                engine.close();assertFalse(engine.awaitClosed(50));assertFalse(engine.isIdleForReload())
                f.fail.set(false);engine.close();assertTrue(engine.awaitClosed(5000))
                assertTrue(f.attempts.get()>=2)
                assertEquals("already closed independent script was closed twice",1,f.successfulCloses.get())
                assertTrue(engine.isIdleForReload())
            } finally {f.fail.set(false);engine.close()}
        }
    }
    @Test fun forgettingAFailedPreparedPlanRetainsItUntilExplicitRecovery() {
        LocalRuntimeHost(null,ShellExecutor()).use {host->
            val f=Fixture();val engine=RuleEngine("plan-forget",host=host,configureHandlers={f.register(it)})
            try {
                val rule=f.rule();engine.prepareRule(rule)
                assertSame(f.failure,assertThrows(IllegalStateException::class.java){engine.forgetRule(rule.id)})
                assertFalse("failed forgotten plan was reported idle",engine.isIdleForReload())
                engine.close();assertFalse(engine.awaitClosed(50))
                f.fail.set(false);engine.close();assertTrue(engine.awaitClosed(5000))
                assertEquals(1,f.successfulCloses.get());assertTrue(f.attempts.get()>=2)
                assertTrue(engine.isIdleForReload())
            } finally {f.fail.set(false);engine.close()}
        }
    }
    @Test fun partiallyPreparedFailureKeepsOriginalErrorAndFailedCleanupOwner() {
        LocalRuntimeHost(null,ShellExecutor()).use {host->
            val f=Fixture();val engine=RuleEngine("plan-prepare-failed",host=host,configureHandlers={f.register(it,true)})
            try {
                val error=assertThrows(IllegalStateException::class.java){engine.prepareRule(f.rule())}
                assertEquals("preparation failed",error.message)
                assertTrue(error.suppressed.any {it===f.failure})
                assertFalse(engine.isIdleForReload())
                f.fail.set(false);engine.close();assertTrue(engine.awaitClosed(5000))
                assertTrue(f.attempts.get()>=2);assertEquals(0,f.successfulCloses.get())
                assertTrue(engine.isIdleForReload())
            } finally {f.fail.set(false);engine.close()}
        }
    }
    @Test fun closedEngineCannotAcquireAnotherPreparedPlan() {
        LocalRuntimeHost(null,ShellExecutor()).use {host->
            val prepared=AtomicInteger()
            val engine=RuleEngine("plan-after-close",host=host,configureHandlers={handlers->
                handlers.registerPrepared("test.closed-plan",{
                    prepared.incrementAndGet();PreparedScript {_,_->true}
                },ConditionHandler {true})
            })
            engine.close();assertTrue(engine.awaitClosed(5000))
            assertThrows(IllegalStateException::class.java) {
                engine.prepareRule(RuleDefinition(hook=null,actions=listOf(ScriptNode(provider="test.closed-plan"))))
            }
            assertEquals(0,prepared.get())
        }
    }

    @Test fun forgottenPlanRemainsInFlightUntilItsCloseReturns() {
        LocalRuntimeHost(null,ShellExecutor()).use {host->
            val entered=CountDownLatch(1);val release=CountDownLatch(1)
            val worker=java.util.concurrent.Executors.newSingleThreadExecutor()
            val engine=RuleEngine("plan-close-in-flight",host=host,configureHandlers={handlers->
                handlers.registerPrepared("test.blocking-plan-close",{object:PreparedScript {
                    override fun execute(bindings:Map<String,Any?>,token:RunToken):Any?=true
                    override fun close() {entered.countDown();check(release.await(5,TimeUnit.SECONDS))}
                }},ConditionHandler {true})
            })
            try {
                val rule=RuleDefinition(hook=null,actions=listOf(ScriptNode(provider="test.blocking-plan-close")))
                engine.prepareRule(rule)
                val closing=worker.submit {engine.forgetRule(rule.id)}
                assertTrue(entered.await(5,TimeUnit.SECONDS))
                assertFalse("close callback still executing",engine.isIdleForReload())
                release.countDown();closing.get(5,TimeUnit.SECONDS)
                engine.close();assertTrue(engine.awaitClosed(5000));assertTrue(engine.isIdleForReload())
            } finally {release.countDown();engine.close();worker.shutdownNow()}
        }
    }

}
