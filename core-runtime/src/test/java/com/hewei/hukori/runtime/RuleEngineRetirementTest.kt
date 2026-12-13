package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class RuleEngineRetirementTest {
    @Test fun shutdownWaitsForPreparationAndExecutionCleanupWithIndependentOwners() {
        val actionEntered=CountDownLatch(1)
        val finishAction=CompletableFuture<Unit>()
        val cleanupEntered=CountDownLatch(1)
        val finishCleanup=CompletableFuture<Unit>()
        val prepareEntered=CountDownLatch(1)
        val finishPrepare=CompletableFuture<Unit>()
        val runningPlanClosed=AtomicInteger()
        val unpublishedPlanClosed=AtomicInteger()
        val worker=java.util.concurrent.Executors.newSingleThreadExecutor()
        val engine=RuleEngine("merged-retirement",configureHandlers={ handlers ->
            handlers.registerPrepared("test.running", { object : PreparedScript {
                override fun execute(bindings:Map<String,Any?>,token:RunToken):Any {
                    token.ownUntilExecutionEnds(AutoCloseable {
                        cleanupEntered.countDown();finishCleanup.join()
                        assertEquals(0,runningPlanClosed.get())
                    })
                    actionEntered.countDown();finishAction.join();return true
                }
                override fun close() { runningPlanClosed.incrementAndGet() }
            } },ConditionHandler { true })
            handlers.registerPrepared("test.preparing", {
                prepareEntered.countDown();finishPrepare.join()
                object : PreparedScript {
                    override fun execute(bindings:Map<String,Any?>,token:RunToken):Any=true
                    override fun close() { unpublishedPlanClosed.incrementAndGet() }
                }
            },ConditionHandler { true })
        })
        try {
            val running=Samples.command().copy(id="running",actions=listOf(ScriptNode(provider="test.running")))
            engine.prepareRule(running)
            val id=engine.run(running)
            assertTrue(actionEntered.await(5,TimeUnit.SECONDS))
            val preparation=worker.submit { engine.prepareRule(Samples.command().copy(id="preparing",
                actions=listOf(ScriptNode(provider="test.preparing")))) }
            assertTrue(prepareEntered.await(5,TimeUnit.SECONDS))
            engine.close()
            finishAction.complete(Unit)
            assertTrue(cleanupEntered.await(5,TimeUnit.SECONDS))
            assertFalse(engine.awaitClosed(0))
            finishPrepare.complete(Unit)
            preparation.get(5,TimeUnit.SECONDS)
            assertEquals(1,unpublishedPlanClosed.get())
            assertEquals(0,runningPlanClosed.get())
            assertFalse(engine.awaitRetired(id,0))
            assertFalse(engine.awaitClosed(0))
            finishCleanup.complete(Unit)
            assertTrue(engine.awaitClosed(5000))
            assertTrue(engine.awaitRetired(id,0))
            assertEquals(1,runningPlanClosed.get())
        } finally {
            finishAction.complete(Unit);finishPrepare.complete(Unit);finishCleanup.complete(Unit)
            engine.close();worker.shutdown()
            assertTrue(worker.awaitTermination(5,TimeUnit.SECONDS))
            assertTrue(engine.awaitClosed(5000))
        }
    }
    @Test fun shutdownWaitsForCancellationCleanupDispatchedOutsideThePool() {
        val pending = CompletableFuture<Any?>()
        val entered = CountDownLatch(1)
        val workersEntered = CountDownLatch(2)
        val releaseWorkers = CompletableFuture<Unit>()
        val cleanupEntered = CountDownLatch(1)
        val releaseCleanup = CompletableFuture<Unit>()
        val released = AtomicInteger()
        lateinit var engine: RuleEngine
        engine = RuleEngine("retirement-test", configureHandlers = { handlers ->
            handlers.register("test.pending", ActionHandler { _, _, token ->
                token.ownUntilExecutionEnds(AutoCloseable {
                    // A cleanup callback must not wait for its own execution to retire.
                    assertFalse(engine.awaitClosed(5000))
                    cleanupEntered.countDown()
                    releaseCleanup.join()
                    released.incrementAndGet()
                })
                entered.countDown()
                PendingAction(pending) { pending.cancel(false) }
            }, ConditionHandler { true })
            handlers.register("test.block", ActionHandler { _, _, _ ->
                workersEntered.countDown()
                releaseWorkers.join()
                true
            }, ConditionHandler { true })
        })
        fun rule(id: String, provider: String) = Samples.command().copy(id = id,
            actions = listOf(ScriptNode(provider = provider)))
        try {
            val target = engine.run(rule("pending", "test.pending"))
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            engine.run(rule("block-a", "test.block"))
            engine.run(rule("block-b", "test.block"))
            assertTrue(workersEntered.await(5, TimeUnit.SECONDS))
            // Both workers are occupied. Cancellation removes its queued continuation and
            // sends it to the existing fallback dispatcher, where cleanup remains in flight.
            engine.cancel(target)
            assertTrue(cleanupEntered.await(5, TimeUnit.SECONDS))
            engine.close()
            releaseWorkers.complete(Unit)
            assertFalse(engine.awaitClosed(200))
            assertFalse(engine.awaitRetired(target, 0))
            assertEquals(0, released.get())
            releaseCleanup.complete(Unit)
            assertTrue(engine.awaitClosed(5000))
            assertTrue(engine.awaitRetired(target, 0))
            assertEquals(1, released.get())
        } finally {
            releaseWorkers.complete(Unit)
            releaseCleanup.complete(Unit)
            pending.complete(true)
            engine.close()
            assertTrue(engine.awaitClosed(5000))
        }
    }
    @Test fun cleanupFailureKeepsTheHostTicketAndBlocksFalseRetirement() {
        val entered = CountDownLatch(1)
        val allowReturn = CompletableFuture<Unit>()
        val healthy = AtomicInteger()
        val failed = AtomicInteger()
        val retired = AtomicInteger()
        val failure = IllegalStateException("owned resource still live")
        val engine = RuleEngine("cleanup-failure-test", configureHandlers = { handlers ->
            handlers.register("test.resource", ActionHandler { _, _, token ->
                token.ownUntilExecutionEnds(AutoCloseable { healthy.incrementAndGet() })
                token.ownUntilExecutionEnds(AutoCloseable { failed.incrementAndGet(); throw failure })
                entered.countDown()
                allowReturn.join()
                true
            }, ConditionHandler { true })
        })
        try {
            val rule = Samples.command().copy(id="cleanup-failed", actions=listOf(ScriptNode(provider="test.resource")))
            val id = engine.run(rule, retirementLease=AutoCloseable { retired.incrementAndGet() })
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            engine.cancel(id)
            allowReturn.complete(Unit)
            engine.close()
            assertFalse(engine.awaitClosed(1000))
            assertSame(failure, engine.cleanupErrors(id).single())
            assertEquals(1, healthy.get())
            assertTrue("failed handle remains live after shutdown/recovery",failed.get() >= 1)
            assertEquals(0, retired.get())
            assertTrue(engine.isRuleRunning(rule.id))
            assertTrue(engine.faulted.get())
            assertFalse(engine.isIdleForReload())
            assertFalse(engine.awaitRetired(id, 0))
            assertTrue(engine.executionRecords(listOf(id)).single().error!!.contains("资源清理失败"))
            engine.close()
            assertFalse(engine.awaitClosed(100))
            assertTrue("explicit recovery must not conceal a repeated failure", failed.get() >= 2)
            assertSame(failure,engine.cleanupErrors(id).single())
            assertEquals(0,retired.get())
        } finally { allowReturn.complete(Unit); engine.close() }
    }
    @Test fun failedRejectedLeaseKeepsItsOwnerAndDoesNotReleaseTheRetirementTicket() {
        val engine = RuleEngine("rejected-cleanup-test")
        engine.close()
        assertTrue(engine.awaitClosed(5000))
        val attempts = AtomicInteger()
        val retired = AtomicInteger()
        val failure = IllegalStateException("rejected lease failed")
        val id = engine.run(Samples.command(), executionLease=AutoCloseable { attempts.incrementAndGet(); throw failure },
            retirementLease=AutoCloseable { retired.incrementAndGet() })
        assertSame(failure, engine.cleanupErrors(id).single())
        assertEquals(1, attempts.get())
        assertEquals(0, retired.get())
        assertFalse(engine.awaitRetired(id, 0))
        assertFalse(engine.awaitClosed(0))
        assertFalse(engine.isIdleForReload())
        assertTrue(engine.executionRecords(listOf(id)).single().error!!.contains("资源清理失败"))
    }

    @Test fun shutdownRetainsPreparedDependenciesUntilExecutionCleanupHasReturned() {
        val executed = CountDownLatch(1)
        val allowReturn = CompletableFuture<Unit>()
        val cleanupEntered = CountDownLatch(1)
        val allowCleanup = CompletableFuture<Unit>()
        val preparedClosed = AtomicInteger()
        val engine = RuleEngine("prepared-retirement-test", configureHandlers = { handlers ->
            handlers.registerPrepared("test.prepared", {
                object : PreparedScript {
                    override fun execute(bindings: Map<String, Any?>, token: RunToken): Any {
                        token.ownUntilExecutionEnds(AutoCloseable {
                            cleanupEntered.countDown()
                            allowCleanup.join()
                            assertEquals(0, preparedClosed.get())
                        })
                        executed.countDown()
                        allowReturn.join()
                        return true
                    }
                    override fun close() { preparedClosed.incrementAndGet() }
                }
            }, ConditionHandler { true })
        })
        try {
            val rule = Samples.command().copy(actions=listOf(ScriptNode(provider="test.prepared")))
            engine.prepareRule(rule)
            engine.run(rule)
            assertTrue(executed.await(5, TimeUnit.SECONDS))
            engine.close()
            assertEquals(0, preparedClosed.get())
            allowReturn.complete(Unit)
            assertTrue(cleanupEntered.await(5, TimeUnit.SECONDS))
            assertFalse(engine.awaitClosed(100))
            assertEquals(0, preparedClosed.get())
            allowCleanup.complete(Unit)
            assertTrue(engine.awaitClosed(5000))
            assertEquals(1, preparedClosed.get())
        } finally { allowReturn.complete(Unit); allowCleanup.complete(Unit); engine.close() }
    }

    @Test fun admittedInitializationKeepsThePlanAndTicketUntilItsLateResourceCloses() {
        checkAdmittedInitializationRetirement(false)
    }

    @Test fun admittedInitializationCloseFailureCannotRetireThePlanOrTicket() {
        checkAdmittedInitializationRetirement(true)
    }

    private fun checkAdmittedInitializationRetirement(failClose: Boolean) {
        val entered = CountDownLatch(1)
        val terminal = CountDownLatch(1)
        val finishInitialization = CompletableFuture<Unit>()
        val acquired = CompletableFuture<Unit>()
        val initializer = java.util.concurrent.Executors.newSingleThreadExecutor()
        val closedResources = AtomicInteger()
        val closedPlans = AtomicInteger()
        val retiredTickets = AtomicInteger()
        val failure = IllegalStateException("late initializer cleanup failed")
        val engine = RuleEngine("admitted-resource-test", configureHandlers = { handlers ->
            handlers.registerPrepared("test.admitted", { _ -> object : PreparedScript {
                override fun execute(bindings: Map<String, Any?>, token: RunToken): Any {
                    initializer.execute {
                        try {
                            token.executionResources.retain("admitted", RunToken()) {
                                entered.countDown()
                                finishInitialization.join()
                                AutoCloseable {
                                    closedResources.incrementAndGet()
                                    if (failClose) throw failure
                                }
                            }
                            acquired.complete(Unit)
                        } catch (error: Throwable) { acquired.completeExceptionally(error) }
                    }
                    check(entered.await(5, TimeUnit.SECONDS))
                    return true
                }
                override fun close() { closedPlans.incrementAndGet() }
            } }, ConditionHandler { true })
        }, changed = { if (it.status != RunStatus.RUNNING) terminal.countDown() })
        try {
            val rule = Samples.command().copy(id = "admitted-resource", actions = listOf(ScriptNode(provider = "test.admitted")))
            // Exercise the retained rule plan. Without preparation, the fallback handler owns
            // only a per-call script, whose close is independent of the run's plan retirement.
            engine.prepareRule(rule)
            val id = engine.run(rule, retirementLease = AutoCloseable { retiredTickets.incrementAndGet() })
            assertTrue(terminal.await(5, TimeUnit.SECONDS))
            engine.close()
            assertFalse(engine.awaitClosed(0))
            assertFalse(engine.awaitRetired(id, 0))
            assertEquals(0, closedPlans.get())
            assertEquals(0, retiredTickets.get())
            finishInitialization.complete(Unit)
            assertThrows(java.util.concurrent.ExecutionException::class.java) { acquired.get(5, TimeUnit.SECONDS) }
            assertEquals(1, closedResources.get())
            if (failClose) {
                assertFalse(engine.awaitClosed(0))
                assertFalse(engine.awaitRetired(id, 0))
                assertEquals(0, closedPlans.get())
                assertEquals(0, retiredTickets.get())
                assertSame(failure, engine.cleanupErrors(id).single())
            } else {
                assertTrue(engine.awaitClosed(5000))
                assertTrue(engine.awaitRetired(id, 0))
                assertEquals(1, closedPlans.get())
                assertEquals(1, retiredTickets.get())
            }
        } finally {
            finishInitialization.complete(Unit)
            initializer.shutdown()
            assertTrue(initializer.awaitTermination(5, TimeUnit.SECONDS))
            engine.close()
        }
    }

}
