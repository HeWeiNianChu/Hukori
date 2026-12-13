package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class UnstartedRunRetirementTest {
    @Test fun rejectedLeaseFailureCanRecoverWithoutRepeatingSuccessfulCleanup() {
        val engine = RuleEngine("rejected-lease-recovery")
        val fail = AtomicBoolean(true)
        val attempts = AtomicInteger()
        val retirement = AtomicInteger()
        val failure = IllegalStateException("rejected execution lease still live")
        try {
            engine.close()
            assertTrue(engine.awaitClosed(5000))
            val id = engine.run(Samples.command(), executionLease = AutoCloseable {
                attempts.incrementAndGet()
                if (fail.get()) throw failure
            }, retirementLease = AutoCloseable { retirement.incrementAndGet() })
            assertSame(failure, engine.cleanupErrors(id).single())
            assertEquals(1, attempts.get())
            assertEquals(0, retirement.get())
            assertFalse(engine.awaitRetired(id, 0))
            assertFalse(engine.isIdleForReload())
            fail.set(false)
            engine.close()
            assertTrue(engine.awaitClosed(5000))
            assertTrue(engine.awaitRetired(id, 0))
            assertTrue(engine.isIdleForReload())
            assertEquals(2, attempts.get())
            assertEquals(1, retirement.get())
            engine.close()
            assertTrue(engine.awaitClosed(5000))
            assertEquals(2, attempts.get())
            assertEquals(1, retirement.get())
            assertTrue("original failure evidence must survive recovery",
                engine.executionRecords(listOf(id)).single().error!!.contains("资源清理失败"))
        } finally { fail.set(false); engine.close() }
    }

    @Test fun rejectedRetirementFailureDoesNotCloseSuccessfulExecutionLeaseAgain() {
        val engine = RuleEngine("rejected-retirement-recovery")
        val fail = AtomicBoolean(true)
        val execution = AtomicInteger()
        val retirement = AtomicInteger()
        try {
            engine.close()
            assertTrue(engine.awaitClosed(5000))
            val id = engine.run(Samples.command(), executionLease = AutoCloseable { execution.incrementAndGet() },
                retirementLease = AutoCloseable {
                    retirement.incrementAndGet()
                    check(!fail.get()) { "host retirement failed" }
                })
            assertFalse(engine.awaitRetired(id, 0))
            assertFalse(engine.awaitClosed(0))
            assertEquals(1, execution.get())
            assertEquals(1, retirement.get())
            fail.set(false)
            engine.close()
            assertTrue(engine.awaitClosed(5000))
            assertEquals(1, execution.get())
            assertEquals(2, retirement.get())
            assertTrue(engine.isIdleForReload())
        } finally { fail.set(false); engine.close() }
    }

    @Test fun rejectedCleanupRemainsInFlightAndDoesNotWaitOnItself() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val selfWait = CompletableFuture<Boolean>()
        val retired = AtomicInteger()
        val worker = Executors.newSingleThreadExecutor()
        val engine = RuleEngine("rejected-cleanup-in-flight")
        try {
            engine.close()
            assertTrue(engine.awaitClosed(5000))
            val pending = worker.submit<String> {
                engine.run(Samples.command(), executionLease = AutoCloseable {
                    selfWait.complete(engine.awaitClosed(5000))
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                }, retirementLease = AutoCloseable { retired.incrementAndGet() })
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertFalse(selfWait.get(5, TimeUnit.SECONDS))
            assertFalse(engine.isIdleForReload())
            assertFalse(engine.awaitClosed(50))
            assertEquals(0, retired.get())
            release.countDown()
            val id = pending.get(5, TimeUnit.SECONDS)
            assertTrue(engine.awaitRetired(id, 5000))
            assertTrue(engine.awaitClosed(5000))
            assertEquals(1, retired.get())
        } finally {
            release.countDown(); engine.close(); worker.shutdown()
            assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    @Test fun admissionFailureRetriesPlanCleanupWithoutReleasingItsReferenceTwice() {
        LocalRuntimeHost(null, ShellExecutor()).use { local ->
            val host = object : RuntimeHost by local {
                override fun executionScope(): Long = error("execution scope unavailable")
            }
            val fail = AtomicBoolean(true)
            val failedCloses = AtomicInteger()
            val successfulCloses = AtomicInteger()
            val engine = RuleEngine("unstarted-plan-recovery", host = host, configureHandlers = { handlers ->
                handlers.registerPrepared("test.unstarted-failed", { object : PreparedScript {
                    override fun execute(bindings: Map<String, Any?>, token: RunToken): Any? = error("must not run")
                    override fun close() {
                        failedCloses.incrementAndGet()
                        check(!fail.get()) { "prepared close failed" }
                    }
                } }, ConditionHandler { true })
                handlers.registerPrepared("test.unstarted-successful", { object : PreparedScript {
                    override fun execute(bindings: Map<String, Any?>, token: RunToken): Any? = error("must not run")
                    override fun close() { successfulCloses.incrementAndGet() }
                } }, ConditionHandler { true })
            })
            try {
                val id = engine.runTransient(Samples.command().copy(actions = listOf(
                    ScriptNode(provider = "test.unstarted-failed"), ScriptNode(provider = "test.unstarted-successful"))))
                assertEquals(RunStatus.UNAVAILABLE, engine.executionRecords(listOf(id)).single().status)
                assertFalse(engine.awaitRetired(id, 0))
                assertFalse(engine.isIdleForReload())
                assertEquals(1, failedCloses.get())
                assertEquals(1, successfulCloses.get())
                fail.set(false)
                engine.close()
                assertTrue(engine.awaitClosed(5000))
                assertTrue(engine.awaitRetired(id, 0))
                assertTrue(engine.isIdleForReload())
                assertEquals(2, failedCloses.get())
                assertEquals(1, successfulCloses.get())
            } finally { fail.set(false); engine.close() }
        }
    }
}
