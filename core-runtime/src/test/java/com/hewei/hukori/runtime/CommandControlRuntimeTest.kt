package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger

class CommandControlRuntimeTest {
    private fun node(provider: String, id: String = "", op: String = "ENABLE") = ScriptNode(provider = provider,
        configuration = mapOf("ruleId" to JsonPrimitive(id), "operation" to JsonPrimitive(op)))
    @Test fun enableDisableAndToggleUseStableIdsAndRejectCommands() {
        val host = LocalRuntimeHost(null, ShellExecutor())
        val a = RuleDefinition(id = "a", name = "same", enabled = true)
        val b = a.copy(id = "b")
        host.update { it.copy(rules = listOf(a, b, Samples.command().copy(id = "command"))) }
        val handlers = CapabilityHandlers(); CommandControlRuntime.register(handlers, host) { 0 }
        try {
            handlers.execute(CommandControls.ENABLED, node(CommandControls.ENABLED, "a", "DISABLE"), emptyMap(), RunToken().apply { executionScope = host.executionScope() })
            assertFalse(host.snapshot().rules.first { it.id == "a" }.enabled)
            assertTrue(host.snapshot().rules.first { it.id == "b" }.enabled)
            handlers.execute(CommandControls.ENABLED, node(CommandControls.ENABLED, "a", "TOGGLE"), emptyMap(), RunToken().apply { executionScope = host.executionScope() })
            assertTrue(host.snapshot().rules.first { it.id == "a" }.enabled)
            assertThrows(IllegalArgumentException::class.java) { handlers.execute(CommandControls.ENABLED, node(CommandControls.ENABLED, "command"), emptyMap(), RunToken().apply { executionScope = host.executionScope() }) }
        } finally { host.close() }
    }
    @Test fun removingOnlyAdmissionLeavesAnExistingPreparedRunAlive() {
        val entered = CountDownLatch(1); val finish = CompletableFuture<Any?>(); val completed = CompletableFuture<ExecutionRecord>()
        val host = LocalRuntimeHost(null, ShellExecutor())
        val rule = RuleDefinition(id = "retained", actions = listOf(ScriptNode(provider = "test.hold")))
        val engine = RuleEngine("test", host = host, configureHandlers = {
            it.register("test.hold", ActionHandler { _,_,_ -> entered.countDown(); PendingAction(finish) {} }, ConditionHandler { true })
        }, changed = { if (it.status != RunStatus.RUNNING) completed.complete(it) })
        try {
            engine.prepareRule(rule); engine.run(rule); assertTrue(entered.await(5, TimeUnit.SECONDS))
            engine.forgetRule(rule.id, cancelRunning = false)
            assertFalse(completed.isDone)
            finish.complete(true)
            assertEquals(RunStatus.SUCCESS, completed.get(5, TimeUnit.SECONDS).status)
        } finally { finish.complete(true); engine.close(); assertTrue(engine.awaitClosed(5000)); host.close() }
    }
    @Test fun stopAllIncludesItselfAndDoesNotDisableFutureRuns() {
        val after = AtomicInteger(); val completed = LinkedBlockingQueue<ExecutionRecord>()
        val host = LocalRuntimeHost(null, ShellExecutor())
        val engine = RuleEngine("test", host = host, configureHandlers = {
            it.register("test.after", ActionHandler { _,_,_ -> after.incrementAndGet() }, ConditionHandler { true })
        }, changed = { if (it.status != RunStatus.RUNNING) completed.offer(it) })
        try {
            val stopped = engine.run(Samples.command().copy(id = "stop", actions = listOf(node(CommandControls.STOP_ALL), ScriptNode(provider = "test.after"))))
            assertEquals(RunStatus.CANCELLED, completed.poll(5, TimeUnit.SECONDS)?.status)
            assertEquals(0, after.get())
            assertTrue(engine.awaitRetired(stopped, 5000))
            engine.run(Samples.command().copy(id = "later", actions = listOf(ScriptNode(provider = "test.after"))))
            assertEquals(RunStatus.SUCCESS, completed.poll(5, TimeUnit.SECONDS)?.status)
            assertEquals(1, after.get())
        } finally { engine.close(); assertTrue(engine.awaitClosed(5000)); host.close() }
    }
    @Test fun stopRuleKeepsOtherIdsAndIndependentPreviewRuntimesAlive() {
        val entered=LinkedBlockingQueue<String>();val completed=LinkedBlockingQueue<ExecutionRecord>()
        val waits=ConcurrentHashMap<String,CompletableFuture<Any?>>()
        val resources=ConcurrentHashMap<String,CountDownLatch>()
        val host=LocalRuntimeHost(null,ShellExecutor())
        fun engine(name:String)=RuleEngine(name,host=host,configureHandlers={ handlers ->
            handlers.register("test.hold",ActionHandler { n,_,token ->
                val key=n.configuration.getValue("key").toString().trim('"')
                val gate=CompletableFuture<Any?>();waits[key]=gate
                token.ownUntilExecutionEnds(AutoCloseable { resources.getValue(key).countDown() })
                entered.offer(key);PendingAction(gate) { gate.cancel(false) }
            },ConditionHandler { true })
        },changed={ if(it.status!=RunStatus.RUNNING)completed.offer(it) })
        fun rule(id:String,key:String)=Samples.command().copy(id=id,name="same name",actions=listOf(
            ScriptNode(provider="test.hold",configuration=mapOf("key" to JsonPrimitive(key)))))
        val system=engine("system");val preview=engine("preview")
        try {
            listOf("target","other","preview","later").forEach { resources[it]=CountDownLatch(1) }
            val target = system.run(rule("a","target"));assertEquals("target",entered.poll(5,TimeUnit.SECONDS))
            system.run(rule("b","other"));assertEquals("other",entered.poll(5,TimeUnit.SECONDS))
            preview.run(rule("a","preview"));assertEquals("preview",entered.poll(5,TimeUnit.SECONDS))
            assertEquals(0,system.cancelSnapshot("missing"))
            assertEquals(1,system.cancelSnapshot("a"));assertEquals(0,system.cancelSnapshot("a"))
            assertTrue(resources.getValue("target").await(5,TimeUnit.SECONDS))
            assertTrue(system.awaitRetired(target, 5000))
            assertTrue(system.isRuleRunning("b"));assertTrue(preview.isRuleRunning("a"))
            assertFalse(waits.getValue("other").isDone);assertFalse(waits.getValue("preview").isDone)
            // Only the original snapshot was cancelled; a later independent ID can run normally.
            system.run(rule("c","later"));assertEquals("later",entered.poll(5,TimeUnit.SECONDS))
            waits.getValue("other").complete(true);waits.getValue("later").complete(true);waits.getValue("preview").complete(true)
            val records=List(4) { requireNotNull(completed.poll(5,TimeUnit.SECONDS)) }
            assertEquals(1,records.count { it.status==RunStatus.CANCELLED })
            assertEquals(3,records.count { it.status==RunStatus.SUCCESS })
        } finally {
            waits.values.forEach { it.complete(true) };system.close();preview.close()
            assertTrue(system.awaitClosed(5000));assertTrue(preview.awaitClosed(5000));host.close()
        }
    }

    @Test fun stopRuleIncludesAnAdmittedNotificationStillPreparingItsResources() = stopDuringPreparation(false)
    @Test fun stopAllIncludesAnAdmittedNotificationStillPreparingItsResources() = stopDuringPreparation(true)
    private fun stopDuringPreparation(all: Boolean) {
        val entered = CountDownLatch(1)
        val release = CompletableFuture<Unit>()
        val completed = LinkedBlockingQueue<ExecutionRecord>()
        val calls = AtomicInteger()
        val plansClosed = AtomicInteger()
        val leasesClosed = AtomicInteger()
        val host = LocalRuntimeHost(null, ShellExecutor())
        val owner = Samples.command().copy(id = "preparing-notification")
        host.update { it.copy(rules = listOf(owner)) }
        val engine = RuleEngine("system", host = host, configureHandlers = { handlers ->
            handlers.registerPrepared("test.prepare-blocked", {
                entered.countDown(); release.join()
                object : PreparedScript {
                    override fun execute(bindings: Map<String, Any?>, token: RunToken): Any = calls.incrementAndGet()
                    override fun close() { plansClosed.incrementAndGet() }
                }
            }, ConditionHandler { true })
        }, changed = { if(it.status != RunStatus.RUNNING) completed.offer(it) })
        val worker = Executors.newSingleThreadExecutor()
        fun run(key: String): String = engine.runNotificationCallbacks(
            NotificationPublication(NotificationHandle(0, owner.id, "notice", key, NotificationPublisher.APP), NotificationSpec()),
            listOf(DialogActionStep(node = ScriptNode(provider = "test.prepare-blocked"))), "",
            AutoCloseable { leasesClosed.incrementAndGet() })
        try {
            val pending = worker.submit<String> { run("preparing") }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertEquals(1, engine.cancelSnapshot(if(all) null else owner.id))
            assertEquals(0, engine.cancelSnapshot(if(all) null else owner.id))
            assertEquals(0, plansClosed.get())
            assertEquals(0, leasesClosed.get())
            release.complete(Unit)
            val stopped = pending.get(5, TimeUnit.SECONDS)
            val record = requireNotNull(completed.poll(5, TimeUnit.SECONDS))
            assertEquals(stopped, record.id)
            assertEquals(RunStatus.CANCELLED, record.status)
            assertTrue(engine.awaitRetired(stopped, 5000))
            assertEquals(0, calls.get())
            assertEquals(1, plansClosed.get())
            assertEquals(1, leasesClosed.get())
            // A later instance of the same command is outside the earlier stop snapshot.
            val later = run("later")
            val success = requireNotNull(completed.poll(5, TimeUnit.SECONDS))
            assertEquals(later, success.id)
            assertEquals(RunStatus.SUCCESS, success.status)
            assertTrue(engine.awaitRetired(later, 5000))
            assertEquals(1, calls.get())
            assertEquals(2, plansClosed.get())
            assertEquals(2, leasesClosed.get())
        } finally {
            release.complete(Unit); engine.close(); worker.shutdown()
            assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS))
            assertTrue(engine.awaitClosed(5000)); host.close()
        }
    }

    @Test fun stopRuleCancelsEveryCurrentNotificationInstanceWithTheSameOwnerId() {
        val entered = LinkedBlockingQueue<String>()
        val completed = LinkedBlockingQueue<ExecutionRecord>()
        val waits = ConcurrentHashMap<String, CompletableFuture<Any?>>()
        val retired = AtomicInteger()
        val host = LocalRuntimeHost(null, ShellExecutor())
        val owner = Samples.command().copy(id = "multi-owner")
        host.update { it.copy(rules = listOf(owner)) }
        val engine = RuleEngine("system", host = host, configureHandlers = { handlers ->
            handlers.register("test.hold", ActionHandler { _, context, _ ->
                val key = context.getValue("notificationKey") as String
                val gate = CompletableFuture<Any?>()
                waits[key] = gate
                entered.offer(key)
                PendingAction(gate) { gate.cancel(false) }
            }, ConditionHandler { true })
        }, changed = { if (it.status != RunStatus.RUNNING) completed.offer(it) })
        try {
            val ids = (1..3).map { index ->
                val key = "owned-notice-$index"
                val publication = NotificationPublication(
                    NotificationHandle(0, owner.id, "notice", key, NotificationPublisher.APP),
                    NotificationSpec())
                engine.runNotificationCallbacks(publication,
                    listOf(DialogActionStep(node = ScriptNode(provider = "test.hold"))), "",
                    AutoCloseable { retired.incrementAndGet() })
                    .also { assertEquals(key, entered.poll(5, TimeUnit.SECONDS)) }
            }
            assertEquals(3, ids.toSet().size)
            assertEquals(3, engine.cancelSnapshot(owner.id))
            assertEquals(0, engine.cancelSnapshot(owner.id))
            val records = List(3) { requireNotNull(completed.poll(5, TimeUnit.SECONDS)) }
            assertEquals(ids.toSet(), records.map { it.id }.toSet())
            assertTrue(records.all { it.status == RunStatus.CANCELLED })
        } finally {
            waits.values.forEach { it.complete(true) }
            engine.close()
            assertTrue(engine.awaitClosed(5000))
            host.close()
        }
        assertEquals(3, retired.get())
    }

}
