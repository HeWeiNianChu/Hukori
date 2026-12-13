package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Exercises the real queue reservation, command stop snapshot and retained plan cleanup together. */
class VariableCommandStopIntegrationTest {
    private fun rule() = RuleDefinition(id = "owned-variable-stop", name = "Owned variable stop", hook = null,
        triggers = listOf(TriggerInstance(id = "owned-variable-event", spec = TriggerSpec(VariableTriggers.ID,
            configuration = mapOf("name" to JsonPrimitive("owned"))))),
        actions = listOf(ScriptNode(provider = "owned.variable-stop", timeoutMs = 10_000)))
    private fun event() = TriggerEvent(provider = VariableTriggers.ID, userId = 0,
        triggerIds = listOf("owned-variable-event"), values = mapOf("name" to JsonPrimitive("owned")))

    private fun stopReserved(all: Boolean) {
        val host = LocalRuntimeHost(null, ShellExecutor("/bin/sh"))
        val completed = LinkedBlockingQueue<ExecutionRecord>()
        val calls = AtomicInteger()
        val engine = RuleEngine("owned-variable-stop", host = host, changed = {
            if (it.status != RunStatus.RUNNING) completed.offer(it)
        }, configureHandlers = {
            it.register("owned.variable-stop", ActionHandler { _, _, token -> token.check(); calls.incrementAndGet() }, ConditionHandler { true })
        })
        val reserved = CountDownLatch(1)
        val release = Semaphore(0)
        val checks = AtomicInteger()
        val cause = VariableFeedback()
        val rule = rule()
        try {
            engine.prepareRule(rule)
            assertTrue(engine.enqueueVariableTrigger(rule, event(), cause) {
                // offer + queue validation precede this check after reservation, outside the queue lock.
                if (checks.incrementAndGet() == 3) { reserved.countDown(); release.acquireUninterruptibly() }
                true
            })
            assertTrue(reserved.await(5, TimeUnit.SECONDS))
            assertTrue(engine.isRuleRunning(rule.id))
            assertEquals(1, engine.cancelSnapshot(if (all) null else rule.id))
            assertEquals(0, engine.cancelSnapshot(if (all) null else rule.id))
            assertFalse("a stop snapshot must not poison later feedback events", cause.cancelled)
            release.release()
            val cancelled = requireNotNull(completed.poll(5, TimeUnit.SECONDS))
            assertEquals(RunStatus.CANCELLED, cancelled.status)
            assertTrue(engine.awaitRetired(cancelled.id, 5000))
            assertFalse(engine.isRuleRunning(rule.id))
            assertEquals(0, calls.get())
            assertTrue(engine.enqueueVariableTrigger(rule, event(), cause) { true })
            val later = requireNotNull(completed.poll(5, TimeUnit.SECONDS))
            assertEquals(RunStatus.SUCCESS, later.status)
            assertTrue(engine.awaitRetired(later.id, 5000))
            assertEquals(1, calls.get())
            assertFalse(cause.cancelled)
        } finally {
            release.release(); engine.close(); assertTrue(engine.awaitClosed(5000)); host.close()
        }
    }

    @Test fun stopAllIncludesTheVariableReservationButAllowsLaterEvents() = stopReserved(true)
    @Test fun stopIdIncludesTheVariableReservationButAllowsLaterEvents() = stopReserved(false)

    @Test fun snapshotReadFailureReleasesAReservedSlotExactlyOnce() {
        val base = LocalRuntimeHost(null, ShellExecutor("/bin/sh"))
        val reject = AtomicBoolean(false)
        val host = object : RuntimeHost by base {
            override fun snapshot(): RuleSnapshot {
                if (reject.getAndSet(false)) error("owned snapshot failure")
                return base.snapshot()
            }
        }
        val completed = LinkedBlockingQueue<ExecutionRecord>()
        val calls = AtomicInteger()
        val engine = RuleEngine("owned-variable-reject", host = host, changed = {
            if (it.status != RunStatus.RUNNING) completed.offer(it)
        }, configureHandlers = {
            it.register("owned.variable-stop", ActionHandler { _, _, _ -> calls.incrementAndGet() }, ConditionHandler { true })
        })
        try {
            val rule = rule(); engine.prepareRule(rule); reject.set(true)
            assertTrue(engine.enqueueVariableTrigger(rule, event(), VariableFeedback()) { true })
            val failed = requireNotNull(completed.poll(5, TimeUnit.SECONDS))
            assertEquals(RunStatus.UNAVAILABLE, failed.status)
            assertTrue(engine.awaitRetired(failed.id, 5000))
            assertFalse(engine.isRuleRunning(rule.id))
            assertEquals(0, calls.get())
            assertTrue(engine.enqueueVariableTrigger(rule, event(), VariableFeedback()) { true })
            val later = requireNotNull(completed.poll(5, TimeUnit.SECONDS))
            assertEquals(RunStatus.SUCCESS, later.status)
            assertTrue(engine.awaitRetired(later.id, 5000))
            assertEquals(1, calls.get())
        } finally {
            engine.close(); assertTrue("reservation accounting must reach zero", engine.awaitClosed(5000)); base.close()
        }
    }

    @Test fun failedUnstartedVariableCleanupRemainsOwnedUntilExplicitClose() {
        val base = LocalRuntimeHost(null, ShellExecutor("/bin/sh"))
        val preparing = CountDownLatch(1)
        val release = Semaphore(0)
        val gate = AtomicBoolean(false)
        val host = object : RuntimeHost by base {
            override fun executionScope(): Long {
                if (gate.getAndSet(false)) {
                    preparing.countDown(); release.acquireUninterruptibly(); error("owned preparation failure")
                }
                return base.executionScope()
            }
        }
        val closed = AtomicInteger()
        val completed = LinkedBlockingQueue<ExecutionRecord>()
        val engine = RuleEngine("owned-variable-cleanup", host = host, changed = {
            if (it.status != RunStatus.RUNNING) completed.offer(it)
        }, configureHandlers = { handlers ->
            handlers.registerPrepared("owned.variable-stop", {
                object : PreparedScript {
                    override fun execute(bindings: Map<String, Any?>, token: RunToken): Any? = error("cancelled preparation executed")
                    override fun close() { if (closed.incrementAndGet() == 1) error("owned release failure") }
                }
            }, ConditionHandler { true })
        })
        try {
            val rule = rule(); engine.prepareRule(rule); gate.set(true)
            val cause = VariableFeedback()
            assertTrue(engine.enqueueVariableTrigger(rule, event(), cause) { true })
            assertTrue(preparing.await(5, TimeUnit.SECONDS))
            engine.forgetRule(rule.id, cancelRunning = false)
            assertFalse(cause.cancelled)
            assertEquals(1, engine.cancelSnapshot(rule.id))
            release.release()
            val terminal = requireNotNull(completed.poll(5, TimeUnit.SECONDS))
            assertEquals(RunStatus.CANCELLED, terminal.status)
            assertEquals(1, closed.get())
            assertTrue(engine.cleanupErrors(terminal.id).isNotEmpty())
            assertFalse(engine.awaitRetired(terminal.id, 25))
            assertFalse(engine.isIdleForReload())
            engine.close()
            assertTrue(engine.awaitClosed(5000))
            assertEquals(2, closed.get())
            assertTrue(engine.cleanupErrors(terminal.id).isEmpty())
            assertTrue(engine.isIdleForReload())
        } finally {
            release.release(); engine.close(); assertTrue(engine.awaitClosed(5000)); base.close()
        }
    }
}
