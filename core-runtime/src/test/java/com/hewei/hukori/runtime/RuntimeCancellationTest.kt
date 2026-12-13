package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class RuntimeCancellationTest {
    private fun CapabilityHandlers.registerTest(id:String, action:ActionHandler) = register(id,action,ConditionHandler {it == true})
    class Probe(val entered: CountDownLatch = CountDownLatch(1)) {
        val ticks = AtomicInteger()
        val lateEffects = AtomicInteger()
        val activeCalls = AtomicInteger()
        val release = CountDownLatch(1)
        fun tick() { ticks.incrementAndGet(); entered.countDown() }
        fun lateEffect() { lateEffects.incrementAndGet() }
        fun blockIgnoringInterrupts() {
            activeCalls.incrementAndGet(); entered.countDown()
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
            try {
                while (release.count > 0 && System.nanoTime() < until) {
                    try { release.await(20, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) { }
                }
            } finally { activeCalls.decrementAndGet() }
        }
    }
    private class Host(probe: Probe) : RuntimeHost by LocalRuntimeHost(probe, ShellExecutor("/bin/sh")), AutoCloseable {
        private val ui = Executors.newSingleThreadExecutor { Thread(it, "owned-script-ui").apply { isDaemon = true } }.asCoroutineDispatcher()
        override fun onThread(thread: ScriptThread, token: RunToken, block: () -> Any?): Any? =
            onScriptDispatcher(when (thread) { ScriptThread.Default -> Dispatchers.Default; ScriptThread.IO -> Dispatchers.IO; ScriptThread.UI -> ui }, token, block)
        override suspend fun onThreadSuspending(thread: ScriptThread, token: RunToken, block: () -> Any?): Any? =
            onScriptDispatcherSuspending(when (thread) { ScriptThread.Default -> Dispatchers.Default; ScriptThread.IO -> Dispatchers.IO; ScriptThread.UI -> ui },token,block)
        override fun close() { ui.close() }
    }
    private fun rule(language: Language, source: String, timeout: Long = 0, thread: ScriptThread = ScriptThread.Default) =
        RuleDefinition(hook = null, actions = listOf(ScriptNode(language = language, source = source, timeoutMs = timeout, thread = thread)))
    private fun eventually(message: String, check: () -> Boolean) {
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!check() && System.nanoTime() < until) Thread.sleep(5)
        assertTrue(message, check())
    }
    private fun terminal(engine: RuleEngine, id: String): ExecutionRecord {
        eventually("execution did not finish") { engine.executionRecords(listOf(id)).single().status != RunStatus.RUNNING }
        return engine.executionRecords(listOf(id)).single()
    }
    private fun recovered(engine: RuleEngine, rule: RuleDefinition) {
        eventually("actual script did not stop") { !engine.isRuleRunning(rule.id) && !engine.faulted.get() }
        for (language in listOf(Language.JS, Language.MVEL)) {
            val result = terminal(engine, engine.run(rule(language, "40 + 2")))
            assertEquals(RunStatus.SUCCESS, result.status)
            assertEquals("42", result.steps.single().output.values.single())
        }
    }
    @Test fun sleepingMvelTimeoutInterruptsAllDispatchersAndKeepsBothLanguagesUsable() {
        for (thread in ScriptThread.entries) {
            val probe = Probe()
            Host(probe).use { host -> RuleEngine("owned", host = host).use { engine ->
                val rule = rule(Language.MVEL,
                    "values = []; foreach (item : [1,2,3,4,5,6,7,8]) { context.tick(); values.add(item); Thread.sleep(300); } context.lateEffect(); values.size();",
                    250, thread)
                engine.prepareRule(rule)
                val id = engine.run(rule)
                assertTrue(probe.entered.await(2, TimeUnit.SECONDS))
                assertEquals(RunStatus.TIMED_OUT, terminal(engine, id).status)
                recovered(engine, rule)
                val ticks = probe.ticks.get(); Thread.sleep(350)
                assertEquals(ticks, probe.ticks.get())
                assertEquals(0, probe.lateEffects.get())
                assertFalse(engine.faulted.get())
                assertEquals(RunStatus.TIMED_OUT, terminal(engine, id).status)
            } }
        }
    }
    @Test fun manualCancellationInterruptsJsAndMvelOnAllDispatchers() {
        for (language in listOf(Language.JS, Language.MVEL)) for (thread in ScriptThread.entries) {
            val probe = Probe()
            Host(probe).use { host -> RuleEngine("owned", host = host).use { engine ->
                val rule = rule(language, "context.tick(); java.lang.Thread.sleep(8000); context.lateEffect(); 7;", thread = thread)
                engine.prepareRule(rule)
                val id = engine.run(rule)
                assertTrue(probe.entered.await(2, TimeUnit.SECONDS))
                engine.cancel(id)
                assertEquals(RunStatus.CANCELLED, terminal(engine, id).status)
                recovered(engine, rule)
                assertEquals(0, probe.lateEffects.get())
            } }
        }
    }
    @Test fun uninterruptibleCallBlocksNewWorkUntilActualExitThenRecovers() {
        val probe = Probe()
        Host(probe).use { host -> RuleEngine("owned", host = host).use { engine ->
            val slow = rule(Language.MVEL, "context.blockIgnoringInterrupts(); 7;", 250).let {
                it.copy(actions = listOf(it.actions.single().copy(continueOnError = true), ScriptNode(source = "context.lateEffect();")))
            }
            engine.prepareRule(slow)
            try {
                val id = engine.run(slow)
                assertTrue(probe.entered.await(2, TimeUnit.SECONDS))
                assertEquals(RunStatus.TIMED_OUT, terminal(engine, id).status)
                Thread.sleep(350)
                assertEquals(1, probe.activeCalls.get())
                assertTrue(engine.isRuleRunning(slow.id))
                assertTrue(engine.faulted.get())
                repeat(12) {
                    assertEquals(RunStatus.UNAVAILABLE, terminal(engine, engine.run(rule(Language.JS, "context.lateEffect();"))).status)
                }
                assertEquals(0, probe.lateEffects.get())
                probe.release.countDown()
                recovered(engine, slow)
                assertEquals(0, probe.activeCalls.get())
                assertEquals(0, probe.lateEffects.get())
                val result = terminal(engine, id)
                assertEquals(RunStatus.TIMED_OUT, result.status)
                assertEquals(1, result.steps.size)
            } finally { probe.release.countDown() }
        } }
    }
    @Test fun bothCancelledCallsMustExitBeforeRecovery() {
        val probe = Probe(); val secondProbe = Probe()
        Host(probe).use { host -> RuleEngine("owned", host = host).use { engine ->
            val a = rule(Language.MVEL, "context.blockIgnoringInterrupts();")
            val b = rule(Language.JS, "secondProbe.blockIgnoringInterrupts();")
            try {
                val first = engine.run(a); val second = engine.run(b, mapOf("secondProbe" to secondProbe))
                assertTrue(probe.entered.await(2, TimeUnit.SECONDS))
                assertTrue(secondProbe.entered.await(2, TimeUnit.SECONDS))
                engine.cancel(first); engine.cancel(second)
                assertEquals(RunStatus.CANCELLED, terminal(engine, first).status)
                assertEquals(RunStatus.CANCELLED, terminal(engine, second).status)
                assertEquals(1, probe.activeCalls.get()); assertEquals(1, secondProbe.activeCalls.get())
                assertTrue(engine.faulted.get())
                probe.release.countDown()
                eventually("first call did not exit") { !engine.isRuleRunning(a.id) }
                assertTrue(engine.faulted.get())
                assertTrue(engine.isRuleRunning(b.id))
                assertEquals(RunStatus.UNAVAILABLE, terminal(engine, engine.run(rule(Language.JS, "42"))).status)
                secondProbe.release.countDown()
                recovered(engine, a); recovered(engine, b)
                assertEquals(0, probe.activeCalls.get()); assertEquals(0, secondProbe.activeCalls.get())
            } finally { probe.release.countDown(); secondProbe.release.countDown() }
        } }
    }
    /** Occupy continuation workers deliberately; script dispatch no longer blocks them. */
    @Test fun queuedWorkDoesNotStartWhileCancelledCallIsStillExecuting() {
        val entered=CountDownLatch(2)
        val release=List(2) { CompletableFuture<Unit>() }
        val effects=AtomicInteger()
        RuleEngine("owned-queue",configureHandlers={ handlers ->
            handlers.registerTest("test.queue-block",ActionHandler { node,_,_ ->
                entered.countDown();release[node.source.toInt()].join();true
            })
            handlers.registerTest("test.queue-effect",ActionHandler { _,_,_ -> effects.incrementAndGet() })
        }).use { engine ->
            val rules=List(2) { RuleDefinition(hook=null,actions=listOf(ScriptNode(provider="test.queue-block",source="$it"))) }
            val first=engine.run(rules[0]);val second=engine.run(rules[1])
            try {
                assertTrue(entered.await(5,TimeUnit.SECONDS))
                val queued=engine.run(RuleDefinition(hook=null,actions=listOf(ScriptNode(provider="test.queue-effect"))))
                engine.cancel(first)
                assertEquals(RunStatus.CANCELLED,terminal(engine,first).status)
                release[1].complete(Unit)
                assertEquals(RunStatus.SUCCESS,terminal(engine,second).status)
                assertEquals(RunStatus.UNAVAILABLE,terminal(engine,queued).status)
                assertEquals(0,effects.get())
                assertTrue(engine.isRuleRunning(rules[0].id))
                release[0].complete(Unit)
                recovered(engine,rules[0])
            } finally { release.forEach {it.complete(Unit)} }
        }
    }
    @Test fun cancellingQueuedExecutionsReleasesTheirQueueSlots() {
        val entered=CountDownLatch(2);val release=CompletableFuture<Unit>()
        val effects=AtomicInteger();val retired=CountDownLatch(30)
        RuleEngine("owned-queue",configureHandlers={ handlers ->
            handlers.registerTest("test.queue-block",ActionHandler { _,_,_ -> entered.countDown();release.join();true })
            handlers.registerTest("test.queue-effect",ActionHandler { _,_,_ -> effects.incrementAndGet() })
        }).use { engine ->
            fun queuedRule()=RuleDefinition(hook=null,actions=listOf(ScriptNode(provider="test.queue-effect")))
            val first=engine.run(RuleDefinition(hook=null,actions=listOf(ScriptNode(provider="test.queue-block"))))
            val second=engine.run(RuleDefinition(hook=null,actions=listOf(ScriptNode(provider="test.queue-block"))))
            try {
                assertTrue(entered.await(5,TimeUnit.SECONDS))
                val queued=List(30) {engine.run(queuedRule(),retirementLease=AutoCloseable {retired.countDown()})}
                assertEquals("32 total admitted runs",RunStatus.SKIPPED,terminal(engine,engine.run(queuedRule())).status)
                queued.forEach {engine.cancel(it);assertEquals(RunStatus.CANCELLED,terminal(engine,it).status)}
                assertTrue(retired.await(5,TimeUnit.SECONDS))
                assertFalse(engine.faulted.get())
                val next=engine.run(rule(Language.JS,"42"))
                assertEquals(RunStatus.RUNNING,engine.executionRecords(listOf(next)).single().status)
                release.complete(Unit)
                assertEquals(RunStatus.SUCCESS,terminal(engine,first).status)
                assertEquals(RunStatus.SUCCESS,terminal(engine,second).status)
                assertEquals(RunStatus.SUCCESS,terminal(engine,next).status)
                assertEquals(0,effects.get())
            } finally {release.complete(Unit)}
        }
    }
}
