package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import java.time.ZonedDateTime
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicInteger

class EventConditionWaiterTest {
    private class Clock : WaitClock {
        var time = 0L
        var wall = ZonedDateTime.parse("2026-11-23T12:00:00Z")
        val tasks = linkedMapOf<Long, () -> Unit>()
        var scheduled = 0; var clockListeners = 0; var held = 0
        override fun elapsedMillis() = time
        override fun now() = wall
        override fun at(elapsedMillis: Long, callback: () -> Unit): AutoCloseable {
            scheduled++; tasks[elapsedMillis] = callback
            return AutoCloseable { tasks.remove(elapsedMillis, callback) }
        }
        override fun changes(callback: () -> Unit): AutoCloseable { clockListeners++; return AutoCloseable { clockListeners-- } }
        override fun deliveryLease(): AutoCloseable { held++; return AutoCloseable { held-- } }
        fun reach(value: Long) { time = value; tasks.filterKeys { it <= value }.toList().forEach { (key, action) -> tasks.remove(key);action() } }
    }
    private class Port : ConditionObservationPort {
        data class Subscription(val request: WaitObservationRequest, val emit: (WaitUpdate) -> Unit,
            override val initial: CompletableFuture<WaitUpdate> = CompletableFuture()) : WaitObservationLease {
            var closed = false
            override fun close() { closed = true }
            fun seed(value: Boolean) { initial.complete(update(value)) }
            fun update(value: Boolean) = WaitUpdate(samples = request.conditions.associate { it.id to ObservedCondition { _, _ -> value } })
        }
        val subscriptions = arrayListOf<Subscription>()
        var seed: Boolean? = false
        var initialize: ((Subscription) -> Unit)? = null
        override fun supports(provider: String) = provider == StateConditions.APP || provider == StateConditions.SCREEN_ON
        override fun dependencyKey(request: WaitObservationRequest): Any = request.conditions.map {
            InputReferences.resolve((it.configuration["packageName"] as? JsonPrimitive)?.content.orEmpty(), request.references).value
        }
        override fun subscribe(request: WaitObservationRequest, publish: (WaitUpdate) -> Unit): WaitObservationLease =
            Subscription(request, publish).also { subscriptions += it; initialize?.invoke(it); seed?.let(it::seed) }
    }
    private class Fixture : AutoCloseable {
        val local = LocalRuntimeHost(null, ShellExecutor("/bin/sh")).apply { variables.command(RuleDefinition(id="owner",hook=null)) }
        val clock = Clock(); val port = Port(); val token = RunToken().apply { executionScope=0 }
        val bindings = linkedMapOf<String, Any?>()
        val host = object : RuntimeHost by local { override val conditionObservations = port; override val waitClock = clock }
        var reads = 0; var idles = 0; var timeouts = 0
        suspend fun wait(spec: WaitUntilSpec): Map<String, Any?> = EventConditionWaiter(host, clock, "owner", "wait", token, bindings,
            idle = { idles++ }, timeout = { timeouts++ }).await(spec) { condition ->
            reads++
            fun matches(group: FlowCondition): Boolean {
                val value = group.node?.let { node ->
                    @Suppress("UNCHECKED_CAST")
                    val sample = (bindings[EventConditionWaiter.SAMPLES] as? Map<String, ObservedCondition>)?.get(node.id)
                    val result = sample?.matches(node, RuntimeInputReferences(host, bindings, "owner")) ?: when(node.provider) {
                        "variable.global.compare" -> {
                            val name=(node.configuration["name"] as JsonPrimitive).content
                            ObservedCells.cell(local.variables,local.variables.global,name,bindings)?.value == true
                        }
                        else -> error("missing test sample for ${node.provider}")
                    }
                    if(node.invert)!result else result
                } ?: if(group.mode==ConditionMode.ALL)group.children.all(::matches)else group.children.any(::matches)
                return if(group.invert)!value else value
            }
            matches(condition)
        }
        override fun close() { token.cancelled=true; local.close() }
    }
    private fun screen() = FlowCondition(node = ScriptNode(provider = StateConditions.SCREEN_ON))
    @Test fun subscribesBeforeFirstReadAndRetainsRapidTrueThenFalse() = runBlocking {
        Fixture().use { f ->
            f.port.initialize = { subscription -> subscription.seed(false); subscription.emit(subscription.update(true)); subscription.emit(subscription.update(false)) }
            val value = withTimeout(3000) { f.wait(WaitUntilSpec(condition=screen())) }
            assertEquals("MATCHED",value["reason"]); assertEquals(2,f.reads)
            assertTrue(f.port.subscriptions.single().closed); assertEquals(0,f.clock.held)
            assertEquals(0,f.clock.scheduled); assertTrue(f.bindings.isEmpty())
        }
    }
    @Test fun idleWaitHasNoTimerAndCancellationRemovesEverything() = runBlocking {
        Fixture().use { f ->
            val running = async(start=CoroutineStart.UNDISPATCHED) { f.wait(WaitUntilSpec(condition=screen())) }
            assertEquals(1,f.reads); assertEquals(1,f.idles); assertTrue(f.clock.tasks.isEmpty())
            f.clock.reach(86_400_000)
            assertEquals(1,f.reads); assertFalse(running.isCompleted)
            f.token.cancelled=true
            try { running.await();fail("cancelled wait resumed") } catch(_:java.util.concurrent.CancellationException) { }
            assertTrue(f.port.subscriptions.single().closed); assertTrue(f.bindings.isEmpty())
            f.port.subscriptions.single().emit(f.port.subscriptions.single().update(true))
            assertEquals(1,f.reads); assertEquals(0,f.clock.held)
        }
    }
    @Test fun timeoutAbortsAnUnfinishedInitialSnapshotWithoutPolling() = runBlocking {
        Fixture().use { f ->
            f.port.seed=null
            val running=async(start=CoroutineStart.UNDISPATCHED) { runCatching { f.wait(WaitUntilSpec(condition=screen(),timeoutMs="100")) } }
            f.clock.reach(100)
            assertTrue(withTimeout(3000) { running.await() }.exceptionOrNull() is DeadlineExceeded)
            assertEquals(1,f.timeouts);assertEquals(0,f.reads);assertTrue(f.port.subscriptions.single().closed)
            assertTrue(f.clock.tasks.isEmpty());assertEquals(0,f.clock.held)
        }
    }
    @Test fun overflowAndSourceFailureCannotHangInitialization() = runBlocking {
        for(overflow in listOf(false,true)) Fixture().use { f ->
            f.port.seed=null
            val running=async(start=CoroutineStart.UNDISPATCHED) { runCatching { f.wait(WaitUntilSpec(condition=screen())) } }
            val source=f.port.subscriptions.single()
            if(overflow)repeat(129) { source.emit(source.update(false)) }
            else source.emit(WaitUpdate(failure=CapabilityUnavailable("source failed")))
            val failure=withTimeout(3000) { running.await() }.exceptionOrNull()
            assertTrue(failure.toString(),failure is CapabilityUnavailable)
            assertTrue(source.closed); assertEquals(0,f.clock.held)
        }
    }
    @Test fun quitRequiresBothEventAndConditionAndEmptyQuitConditionPasses() = runBlocking {
        Fixture().use { f ->
            val quit=TriggerInstance(spec=TriggerSpec(Providers.BROADCAST,broadcast=BroadcastSpec(setOf("hukori.test.QUIT"))))
            val running=async(start=CoroutineStart.UNDISPATCHED) { f.wait(WaitUntilSpec(condition=screen(),quitEnabled=true,quitEvents=listOf(quit))) }
            f.port.subscriptions.single().emit(WaitUpdate(event=TriggerEvent(provider=Providers.BROADCAST,userId=0,triggerIds=listOf(quit.id)),quit=true))
            try { withTimeout(3000) { running.await() };fail("quit continued") } catch(_:java.util.concurrent.CancellationException) { }
            assertTrue(f.port.subscriptions.single().closed)
        }
    }
    @Test fun replacementRejectsOldFailureWhileSuccessorIsInitializing() = runBlocking {
        Fixture().use { f ->
            f.local.variables.create(f.local.variables.global,"package",VariableKind.STRING,"first.app")
            val node=ScriptNode(provider=StateConditions.APP,configuration=mapOf("packageName" to JsonPrimitive("globalVarOf\$package")))
            val running=async(start=CoroutineStart.UNDISPATCHED) { f.wait(WaitUntilSpec(condition=FlowCondition(node=node))) }
            val old=f.port.subscriptions.single()
            f.port.seed=null
            f.local.variables.set(f.local.variables.global,"package","next.app")
            yield()
            val next=f.port.subscriptions.last();assertNotSame(old,next)
            old.emit(WaitUpdate(failure=CapabilityUnavailable("late old failure")))
            next.seed(true)
            assertEquals("MATCHED",withTimeout(3000) { running.await() }["reason"])
            assertTrue(old.closed && next.closed); assertEquals(0,f.local.variables.stateSubscriptionCount)
        }
    }
    @Test fun variablesUseBusinessSnapshotsRatherThanConflatedUiInvalidations() = runBlocking {
        Fixture().use { f ->
            f.local.variables.create(f.local.variables.global,"ready",VariableKind.BOOLEAN,false)
            val node=ScriptNode(provider="variable.global.compare",configuration=mapOf("name" to JsonPrimitive("ready")))
            val running=async(start=CoroutineStart.UNDISPATCHED) { f.wait(WaitUntilSpec(condition=FlowCondition(node=node))) }
            f.local.variables.set(f.local.variables.global,"ready",true)
            f.local.variables.set(f.local.variables.global,"ready",false)
            assertEquals("MATCHED",withTimeout(3000) { running.await() }["reason"])
            assertEquals(2,f.reads);assertEquals(0,f.local.variables.stateSubscriptionCount);assertTrue(f.port.subscriptions.isEmpty())
        }
    }
    @Test fun abandonedInitialSnapshotClosesReturnedCellLease() = runBlocking {
        Fixture().use { f ->
            f.port.seed=null
            val running=async(start=CoroutineStart.UNDISPATCHED) { f.wait(WaitUntilSpec(condition=screen())) }
            running.cancelAndJoin()
            val closed=AtomicInteger();val key=ObservedCellKey(f.local.variables,"","held")
            f.port.subscriptions.single().initial.complete(WaitUpdate(cellLeases=mapOf(key to AutoCloseable { closed.incrementAndGet() })))
            assertEquals(1,closed.get());assertEquals(0,f.clock.held)
        }
    }
    @Test fun closingTheHostAbortsARuleStateOnlyWait() = runBlocking {
        Fixture().use { f ->
            f.local.update { it.copy(rules=listOf(RuleDefinition(id="target",hook=null,automatic=true,enabled=false))) }
            val state=ScriptNode(provider=ControlCapabilities.RULE_ENABLED,configuration=mapOf("ruleId" to JsonPrimitive("target")))
            val running=async(start=CoroutineStart.UNDISPATCHED) { f.wait(WaitUntilSpec(condition=FlowCondition(node=state))) }
            assertEquals(1,f.reads);assertFalse(running.isCompleted)
            f.local.close()
            try { withTimeout(3000) { running.await() };fail("closed state source kept waiting") }
            catch(_:java.util.concurrent.CancellationException) { }
            assertTrue(f.bindings.isEmpty());assertTrue(f.port.subscriptions.isEmpty());assertEquals(0,f.clock.held)
        }
    }
    @Test fun mutableCallbackReceiversCannotPreventRuleStateUnsubscription() {
        RuleSwitchEvents().use { source ->
            val seen=mutableListOf<RuleSwitchSnapshot>()
            val lease=source.subscribe(setOf("rule"),{mapOf("rule" to RuleSwitchState(true,false))},seen::add)
            source.committed(mapOf("rule" to RuleSwitchState(true,true)))
            assertEquals(2,seen.size)
            lease.close();assertEquals(0,source.listenerCount)
            source.committed(mapOf("rule" to RuleSwitchState(true,false)))
            assertEquals(2,seen.size)
        }
    }
}
