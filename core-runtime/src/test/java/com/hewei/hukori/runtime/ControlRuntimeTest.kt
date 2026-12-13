package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger

class ControlRuntimeTest {
    private fun stop(scope: StopScope = StopScope.CURRENT) = ScriptNode(provider = ControlCapabilities.STOP,
        configuration = mapOf("scope" to JsonPrimitive(scope.name)))
    private fun mark(name: String) = ScriptNode(id = name, language = Language.MVEL, source = "true")
    private fun group(vararg nodes: ScriptNode, parallel: Boolean = false) = ScriptNode(provider = FlowCapabilities.IF,
        configuration = FlowCapabilities.config(FlowSpec(branches = listOf(FlowBranch(
            condition = FlowCondition(node = ScriptNode(language = Language.MVEL, source = "true")),
            block = FlowBlock(nodes.toList(), if(parallel) FlowExecution.PARALLEL else FlowExecution.SEQUENTIAL))))))
    private fun run(nodes: List<ScriptNode>, configure: (CapabilityHandlers) -> Unit = {}): ExecutionRecord {
        val done = CompletableFuture<ExecutionRecord>()
        val engine = RuleEngine("control-test", configureHandlers = configure, changed = {
            if(it.status != RunStatus.RUNNING) done.complete(it)
        })
        try {
            val rule = RuleDefinition(hook = null, actions = nodes)
            engine.prepareRule(rule); engine.run(rule)
            return done.get(8, TimeUnit.SECONDS)
        } finally { engine.close(); assertTrue(engine.awaitClosed(5000)) }
    }
    @Test fun currentStopsOnlyItsListAndRootParentStopsTheInvocation() {
        val result = run(listOf(group(mark("before"), stop(), mark("skip")), mark("after")))
        assertEquals(result.error, RunStatus.SUCCESS, result.status)
        assertTrue(result.steps.any { it.nodeId == "before" }); assertTrue(result.steps.any { it.nodeId == "after" })
        assertFalse(result.steps.any { it.nodeId == "skip" })
        val root = run(listOf(stop(StopScope.PARENT), mark("skip")))
        assertEquals(root.error, RunStatus.SUCCESS, root.status); assertFalse(root.steps.any { it.nodeId == "skip" })
    }
    @Test fun nestedParentAndRootHaveDifferentBoundaries() {
        fun nodes(scope: StopScope) = listOf(group(group(stop(scope), mark("inner-skip")), mark("parent-skip")), mark("root-tail"))
        val parent = run(nodes(StopScope.PARENT))
        assertEquals(parent.error, RunStatus.SUCCESS, parent.status)
        assertTrue(parent.steps.any { it.nodeId == "root-tail" }); assertFalse(parent.steps.any { it.nodeId.endsWith("skip") })
        val root = run(nodes(StopScope.ROOT))
        assertEquals(root.error, RunStatus.SUCCESS, root.status)
        assertFalse(root.steps.any { it.nodeId == "root-tail" || it.nodeId.endsWith("skip") })
    }
    @Test fun stopCannotEraseAnEarlierContinuedFailure() {
        val bad = ScriptNode(language = Language.MVEL, source = "throw new RuntimeException('previous');", continueOnError = true)
        val result = run(listOf(bad, stop(), mark("skip")))
        assertEquals(RunStatus.FAILED, result.status)
        assertTrue(result.steps.any { it.nodeId == bad.id && it.status == RunStatus.FAILED })
        assertFalse(result.steps.any { it.nodeId == "skip" })
    }
    @Test fun parallelStopCancelsAnUnfinishedSiblingAndContinuesItsParent() {
        val entered = CountDownLatch(1); val cancelled = AtomicInteger()
        val waiter = ScriptNode(provider = "test.pending")
        val orderedStop = group(ScriptNode(provider = "test.entered"), stop(StopScope.PARENT))
        val result = run(listOf(group(waiter, orderedStop, parallel = true), mark("after"))) { handlers ->
            handlers.register("test.pending", ActionHandler { _, _, _ ->
                entered.countDown(); PendingAction(CompletableFuture()) { cancelled.incrementAndGet() }
            }, ConditionHandler { false })
            handlers.register("test.entered", ActionHandler { _, _, _ -> check(entered.await(3, TimeUnit.SECONDS)); true }, ConditionHandler { false })
        }
        assertEquals(result.error, RunStatus.SUCCESS, result.status)
        assertEquals(1, cancelled.get()); assertTrue(result.steps.any { it.nodeId == "after" })
    }
    @Test fun anotherInvocationSurvivesRootStop() {
        val entered = CountDownLatch(1); val pending = CompletableFuture<Any?>(); val cancelled = AtomicInteger()
        val results = LinkedBlockingQueue<ExecutionRecord>()
        val engine = RuleEngine("control-test", configureHandlers = { handlers ->
            handlers.register("test.pending", ActionHandler { _, _, _ -> entered.countDown(); PendingAction(pending) { cancelled.incrementAndGet() } }, ConditionHandler { false })
        }, changed = { if(it.status != RunStatus.RUNNING) results.offer(it) })
        try {
            val slow = RuleDefinition(hook = null, actions = listOf(ScriptNode(provider = "test.pending")))
            val slowId = engine.run(slow); assertTrue(entered.await(3, TimeUnit.SECONDS))
            val otherId = engine.run(RuleDefinition(hook = null, actions = listOf(stop(StopScope.ROOT))))
            assertEquals(otherId, results.poll(5, TimeUnit.SECONDS)!!.id)
            assertEquals(0, cancelled.get()); pending.complete(true)
            val result = results.poll(5, TimeUnit.SECONDS)!!
            assertEquals(slowId, result.id); assertEquals(RunStatus.SUCCESS, result.status)
        } finally { pending.complete(true); engine.close(); assertTrue(engine.awaitClosed(5000)) }
    }
    @Test fun callbackCurrentReturnsToParentAndSavedCommandParentStopsOnlyTheCallbackList() {
        LocalRuntimeHost(null,ShellExecutor("/bin/sh")).use { host ->
            val child=RuleDefinition(id="child",hook=null,actions=listOf(stop(StopScope.PARENT),mark("child-skip")))
            host.update { it.copy(rules=listOf(child)) }
            for(saved in listOf(false,true)) {
                val done=CompletableFuture<ExecutionRecord>()
                val callbacks=if(saved)listOf(DialogActionStep(commandId="child"),DialogActionStep(node=mark("callback-skip")))
                    else listOf(DialogActionStep(node=stop()),DialogActionStep(node=mark("callback-skip")))
                val engine=RuleEngine("callback-control",host=host,configureHandlers={ handlers ->
                    handlers.register("test.callback",ActionHandler { _,_,_->DialogResult(DialogSpec(),DialogReply("confirmed"),emptyMap(),callbacks) },ConditionHandler { false })
                },changed={if(it.status!=RunStatus.RUNNING)done.complete(it)})
                try {
                    engine.run(RuleDefinition(hook=null,actions=listOf(ScriptNode(provider="test.callback"),mark("parent-tail"))))
                    val result=done.get(5,TimeUnit.SECONDS)
                    assertEquals(result.error,RunStatus.SUCCESS,result.status)
                    assertTrue(result.steps.any { it.nodeId=="parent-tail" });assertFalse(result.steps.any { it.nodeId.endsWith("skip") })
                } finally { engine.close();assertTrue(engine.awaitClosed(3000)) }
            }
        }
    }
    private fun domain(vararg nodes:ScriptNode, mode:FlowExecution=FlowExecution.SEQUENTIAL)=ScriptNode(
        provider=ExecutionDomains.ACTION,configuration=ExecutionDomains.config(ExecutionDomainSpec(mode,nodes.toList())))
    @Test fun explicitDomainsPreserveAllThreeStopBoundaries() {
        for(scope in StopScope.entries) {
            val result=run(listOf(domain(domain(stop(scope),mark("inner-skip")),mark("outer-tail")),mark("root-tail")))
            assertEquals(result.error,RunStatus.SUCCESS,result.status)
            val ids=result.steps.map { it.nodeId }.toSet()
            assertFalse("inner-skip" in ids)
            assertEquals(scope==StopScope.CURRENT,"outer-tail" in ids)
            assertEquals(scope!=StopScope.ROOT,"root-tail" in ids)
        }
    }
    @Test fun parallelDomainStopRetiresPendingSiblingAndContinuesTheParent() {
        val entered=CountDownLatch(1);val cancelled=AtomicInteger()
        val waiter=ScriptNode(provider="test.pending")
        val stop=domain(ScriptNode(provider="test.entered"),stop(StopScope.PARENT))
        val result=run(listOf(domain(waiter,stop,mode=FlowExecution.PARALLEL),mark("after"))) { handlers ->
            handlers.register("test.pending",ActionHandler { _,_,_->
                entered.countDown();PendingAction(CompletableFuture()) { cancelled.incrementAndGet() }
            },ConditionHandler { false })
            handlers.register("test.entered",ActionHandler { _,_,_->check(entered.await(3,TimeUnit.SECONDS));true },ConditionHandler { false })
        }
        assertEquals(result.error,RunStatus.SUCCESS,result.status)
        assertEquals(1,cancelled.get());assertTrue(result.steps.any { it.nodeId=="after" })
    }
    @Test fun ruleSwitchConditionDistinguishesMissingCommandsAndDisabledRules() {
        assertTrue(RuleStateConditions.match(RuleSwitchState(true, false), false))
        assertFalse(RuleStateConditions.match(RuleSwitchState(true, false), true))
        assertThrows(CapabilityUnavailable::class.java) { RuleStateConditions.match(null, false) }
        assertThrows(CapabilityUnavailable::class.java) { RuleStateConditions.match(RuleSwitchState(false, false), false) }
        LocalRuntimeHost(null, ShellExecutor("/bin/sh")).use { host ->
            val auto = RuleDefinition(id = "auto", automatic = true, enabled = false)
            host.update { it.copy(rules = listOf(auto)) }
            val handlers = CapabilityHandlers(); RuleStateConditions.register(handlers, host)
            val node = ScriptNode(provider = ControlCapabilities.RULE_ENABLED,
                configuration = mapOf("ruleId" to JsonPrimitive("auto"), "state" to JsonPrimitive("OFF")))
            assertEquals(true, handlers.execute(node.provider, node, emptyMap(), RunToken().apply { executionScope=0 }))
            host.update { it.copy(rules = listOf(auto.copy(enabled = true))) }
            assertEquals(false, handlers.execute(node.provider, node, emptyMap(), RunToken().apply { executionScope=0 }))
        }
    }
    @Test fun notificationRootStopAndMissingOwnerBothReleaseTheirClickLease() {
        LocalRuntimeHost(null,ShellExecutor("/bin/sh")).use { host ->
            val owner=RuleDefinition(id="notification-owner",hook=null)
            host.update { it.copy(rules=listOf(owner)) }
            val publication=NotificationPublication(NotificationHandle(0,owner.id,"node","key",NotificationPublisher.APP),NotificationSpec())
            val released=AtomicInteger();val done=CompletableFuture<ExecutionRecord>()
            val engine=RuleEngine("notification-stop",host=host,changed={if(it.status!=RunStatus.RUNNING)done.complete(it)})
            try {
                engine.runNotificationCallbacks(publication,listOf(DialogActionStep(node=stop(StopScope.ROOT)),DialogActionStep(node=mark("skip"))),"",AutoCloseable { released.incrementAndGet() })
                val result=done.get(5,TimeUnit.SECONDS)
                assertEquals(result.error,RunStatus.SUCCESS,result.status);assertFalse(result.steps.any { it.nodeId=="skip" })
            } finally { engine.close();assertTrue(engine.awaitClosed(5000)) }
            assertEquals(1,released.get())
            host.update { it.copy(rules=emptyList()) }
            val missing=RuleEngine("notification-missing",host=host)
            try {
                assertThrows(IllegalStateException::class.java) { missing.runNotificationCallbacks(publication,emptyList(),"",AutoCloseable { released.incrementAndGet() }) }
            } finally { missing.close();assertTrue(missing.awaitClosed(5000)) }
            assertEquals(2,released.get())
        }
    }
}
