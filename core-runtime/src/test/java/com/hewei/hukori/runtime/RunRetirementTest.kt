package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class RunRetirementTest {
    @Test fun retirementCallbackCanImmediatelySubmitTheSameRule() {
        LocalRuntimeHost(null,ShellExecutor()).use { host ->
            val done=LinkedBlockingQueue<ExecutionRecord>();val retired=CountDownLatch(1)
            RuleEngine("retirement-reentry",host=host,changed={if(it.status!=RunStatus.RUNNING)done.offer(it)}).use { engine ->
                val rule=RuleDefinition(hook=null,actions=listOf(ScriptNode(language=Language.MVEL,source="42")))
                engine.prepareRule(rule)
                engine.run(rule,retirementLease=AutoCloseable {
                    engine.run(rule,retirementLease=AutoCloseable {retired.countDown()})
                })
                repeat(2) {assertEquals(RunStatus.SUCCESS,done.poll(5,TimeUnit.SECONDS)?.status)}
                assertTrue(retired.await(5,TimeUnit.SECONDS))
                engine.close();assertTrue(engine.awaitClosed(5000));assertTrue(engine.isIdleForReload())
            }
        }
    }
    @Test fun cleanupFailureRetainsTheRunUntilExplicitRetrySucceeds() {
        LocalRuntimeHost(null,ShellExecutor()).use { host ->
            val fail=AtomicBoolean(true);val attempts=AtomicInteger();val independent=AtomicInteger()
            val closed=CountDownLatch(1);val retired=CountDownLatch(1);val done=LinkedBlockingQueue<ExecutionRecord>()
            val engine=RuleEngine("retirement-cleanup",host=host,changed={if(it.status!=RunStatus.RUNNING)done.offer(it)},configureHandlers={handlers ->
                handlers.register("test.owned",ActionHandler {_,_,token ->
                    token.ownUntilExecutionEnds(AutoCloseable {independent.incrementAndGet()})
                    token.ownUntilExecutionEnds(AutoCloseable {attempts.incrementAndGet();closed.countDown();check(!fail.get()) {"owned close failed"}})
                    true
                },ConditionHandler {it==true})
            })
            try {
                val rule=RuleDefinition(hook=null,actions=listOf(ScriptNode(provider="test.owned")))
                engine.run(rule,retirementLease=AutoCloseable {retired.countDown()})
                assertEquals(RunStatus.SUCCESS,done.poll(5,TimeUnit.SECONDS)?.status)
                assertTrue(closed.await(5,TimeUnit.SECONDS))
                engine.close();assertFalse(engine.awaitClosed(50))
                assertEquals(1L,retired.count);assertFalse(engine.isIdleForReload())
                fail.set(false);engine.close()
                assertTrue(retired.await(5,TimeUnit.SECONDS));assertTrue(engine.awaitClosed(5000))
                assertEquals(1,independent.get());assertTrue(attempts.get()>=2)
                assertTrue(engine.isIdleForReload())
            } finally {fail.set(false);engine.close()}
        }
    }
    @Test fun retirementCallbackRemainsInFlightUntilItReturns() {
        LocalRuntimeHost(null,ShellExecutor()).use { host ->
            val entered=CountDownLatch(1);val release=CountDownLatch(1)
            val engine=RuleEngine("retirement-inflight",host=host)
            try {
                val rule=RuleDefinition(hook=null,actions=listOf(ScriptNode(language=Language.MVEL,source="42")))
                engine.run(rule,retirementLease=AutoCloseable {entered.countDown();check(release.await(5,TimeUnit.SECONDS))})
                assertTrue(entered.await(5,TimeUnit.SECONDS))
                assertFalse(engine.isIdleForReload())
                engine.close();assertFalse(engine.awaitClosed(50))
                release.countDown();assertTrue(engine.awaitClosed(5000));assertTrue(engine.isIdleForReload())
            } finally {release.countDown();engine.close()}
        }
    }
    @Test fun failedRetirementCallbackIsRetainedForExplicitRecovery() {
        LocalRuntimeHost(null,ShellExecutor()).use { host ->
            val fail=AtomicBoolean(true);val attempts=AtomicInteger();val called=CountDownLatch(1)
            val engine=RuleEngine("retirement-callback-failure",host=host)
            try {
                engine.run(RuleDefinition(hook=null,actions=emptyList()),retirementLease=AutoCloseable {
                    attempts.incrementAndGet();called.countDown();check(!fail.get()) {"retirement failed"}
                })
                assertTrue(called.await(5,TimeUnit.SECONDS))
                engine.close();assertFalse(engine.awaitClosed(50));assertFalse(engine.isIdleForReload())
                fail.set(false);engine.close();assertTrue(engine.awaitClosed(5000))
                assertTrue(attempts.get()>=2);assertTrue(engine.isIdleForReload())
            } finally {fail.set(false);engine.close()}
        }
    }
    @Test fun cancellationWaitsForTerminalObserverBeforeRetirement() {
        LocalRuntimeHost(null,ShellExecutor()).use { host ->
            val started=CountDownLatch(1);val observing=CountDownLatch(1);val release=CountDownLatch(1);val retired=CountDownLatch(1)
            val canceller=Executors.newSingleThreadExecutor()
            val engine=RuleEngine("retirement-terminal-observer",host=host,changed={record->
                if(record.status!=RunStatus.RUNNING) {observing.countDown();check(release.await(5,TimeUnit.SECONDS))}
            },configureHandlers={h->h.register("test.pending",ActionHandler {_,_,_->
                started.countDown();PendingAction(CompletableFuture<Any?>()) {}
            },ConditionHandler {true})})
            try {
                val id=engine.run(RuleDefinition(hook=null,actions=listOf(ScriptNode(provider="test.pending"))),retirementLease=AutoCloseable {retired.countDown()})
                assertTrue(started.await(5,TimeUnit.SECONDS))
                val cancelled=canceller.submit {engine.cancel(id)}
                assertTrue(observing.await(5,TimeUnit.SECONDS))
                engine.close();assertFalse(engine.awaitClosed(50));assertEquals(1L,retired.count)
                release.countDown();cancelled.get(5,TimeUnit.SECONDS)
                assertTrue(retired.await(5,TimeUnit.SECONDS));assertTrue(engine.awaitClosed(5000))
            } finally {release.countDown();engine.close();canceller.shutdownNow()}
        }
    }
    @Test fun failedExecutionLeaseIsRetainedForExplicitRecovery() {
        LocalRuntimeHost(null,ShellExecutor()).use { host ->
            val fail=AtomicBoolean(true);val attempts=AtomicInteger();val called=CountDownLatch(1);val retired=CountDownLatch(1)
            val engine=RuleEngine("execution-lease-failure",host=host)
            try {
                engine.run(RuleDefinition(hook=null,actions=emptyList()),executionLease=AutoCloseable {
                    attempts.incrementAndGet();called.countDown();check(!fail.get()) {"execution lease failed"}
                },retirementLease=AutoCloseable {retired.countDown()})
                assertTrue(called.await(5,TimeUnit.SECONDS))
                engine.close();assertFalse(engine.awaitClosed(50));assertEquals(1L,retired.count)
                fail.set(false);engine.close();assertTrue(engine.awaitClosed(5000))
                assertTrue(attempts.get()>=2);assertEquals(0L,retired.count);assertTrue(engine.isIdleForReload())
            } finally {fail.set(false);engine.close()}
        }
    }
    @Test fun repeatedThrowableDoesNotSkipIndependentCleanup() {
        val resources=ExecutionResources();val independent=AtomicInteger();val fail=AtomicBoolean(true)
        val shared=IllegalStateException("same cleanup error")
        resources.own(AutoCloseable {independent.incrementAndGet()})
        repeat(2) { resources.own(AutoCloseable {if(fail.get())throw shared}) }
        assertSame(shared,assertThrows(IllegalStateException::class.java) {resources.close()})
        assertEquals(1,independent.get())
        fail.set(false);resources.close();assertEquals(1,independent.get())
    }
    @Test fun failedLateAcquisitionIsNotForgotten() {
        val resources=ExecutionResources();resources.close()
        val fail=AtomicBoolean(true);val calls=AtomicInteger()
        assertThrows(IllegalStateException::class.java) {resources.own(AutoCloseable {
            calls.incrementAndGet();check(!fail.get()) {"late close failed"}
        })}
        fail.set(false);resources.close();resources.close()
        assertEquals(2,calls.get())
    }
}
