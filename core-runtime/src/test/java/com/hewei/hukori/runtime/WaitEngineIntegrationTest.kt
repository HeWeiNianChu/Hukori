package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger

/** Real RuleEngine / condition handlers / variable commits, with only the platform source
 * and elapsed clock replaced. Latches preserve event order without timing-dependent sleeps. */
class WaitEngineIntegrationTest {
    private class Clock : WaitClock {
        @Volatile var elapsed=0L
        val tasks=ConcurrentHashMap<Long,()->Unit>()
        override fun elapsedMillis()=elapsed
        override fun at(elapsedMillis:Long,callback:()->Unit):AutoCloseable {
            tasks[elapsedMillis]=callback
            return AutoCloseable { tasks.remove(elapsedMillis,callback) }
        }
        fun advance(to:Long) { elapsed=to;tasks.entries.filter { it.key<=to }.sortedBy { it.key }.forEach { if(tasks.remove(it.key,it.value))it.value() } }
    }
    private class Port : ConditionObservationPort {
        val registered=CompletableFuture<WaitObservationRequest>()
        val seed=CompletableFuture<WaitUpdate>()
        val closed=AtomicInteger()
        override fun supports(provider:String)=provider==StateConditions.SCREEN_ON
        override fun subscribe(request:WaitObservationRequest,publish:(WaitUpdate)->Unit):WaitObservationLease {
            registered.complete(request)
            return object:WaitObservationLease {
                override val initial=seed
                override fun close() { closed.incrementAndGet() }
            }
        }
        fun ready() { seed.complete(WaitUpdate(samples=registered.join().conditions.associate { it.id to ObservedCondition { _,_->false } })) }
    }
    private fun compare(expected:Boolean)=ScriptNode(provider="variable.global.compare",configuration=mapOf(
        "name" to JsonPrimitive("flag"),"operation" to JsonPrimitive("EqualTo"),"value" to JsonPrimitive(expected.toString())))
    private fun mark()=ScriptNode(id="continued",language=Language.MVEL,source="true")
    @Test fun nestedAnyAndInversionObserveTheTransientCommittedVariableState() {
        for(mode in listOf("native", "script", "parallel-domain")) LocalRuntimeHost(null,ShellExecutor("/bin/sh")).use { local ->
            local.variables.create(local.variables.global,"flag",VariableKind.BOOLEAN,false)
            val port=Port();val clock=Clock()
            val host=object:RuntimeHost by local { override val conditionObservations=port;override val waitClock=clock }
            val done=CompletableFuture<ExecutionRecord>()
            val engine=RuleEngine("wait-integration",host=host,configureHandlers={ handlers ->
                handlers.register(StateConditions.SCREEN_ON,ActionHandler { _,_,_->error("must use observed platform state") },ConditionHandler { it==true })
            },changed={ if(it.status!=RunStatus.RUNNING)done.complete(it) })
            try {
                val baseTarget=if(mode=="script")FlowCondition(node=ScriptNode(language=Language.MVEL,source="globalVarOf\$flag == 'true'"))
                    else FlowCondition(mode=ConditionMode.ANY,children=listOf(
                        FlowCondition(invert=true,children=listOf(FlowCondition(node=compare(false)))),
                        FlowCondition(node=ScriptNode(provider=StateConditions.SCREEN_ON))))
                val target=if(mode=="parallel-domain")FlowCondition(node=ScriptNode(provider=ExecutionDomains.CONDITION,
                    configuration=ExecutionDomains.config(ExecutionDomainSpec(execution=FlowExecution.PARALLEL,condition=baseTarget)))) else baseTarget
                val wake=if(mode=="script")listOf(TriggerInstance(spec=TriggerSpec(Providers.BROADCAST,broadcast=BroadcastSpec(setOf("hukori.test.WAKE")))))else emptyList()
                val wait=ControlCapabilities.withWait(ScriptNode(provider=ControlCapabilities.WAIT),WaitUntilSpec(condition=target,wakeEvents=wake))
                val rule=RuleDefinition(hook=null,actions=listOf(wait,mark()))
                engine.prepareRule(rule);engine.run(rule)
                port.registered.get(3,TimeUnit.SECONDS)
                local.variables.set(local.variables.global,"flag",true)
                local.variables.set(local.variables.global,"flag",false)
                port.ready()
                val result=done.get(5,TimeUnit.SECONDS)
                assertEquals(result.error,RunStatus.SUCCESS,result.status)
                assertTrue(result.steps.any { it.nodeId=="continued" })
                assertEquals(false,local.variables.cell(local.variables.global,"flag")!!.value)
                assertFalse("wait evaluations must not publish ordinary condition steps", result.steps.any { it.condition })
                assertTrue(clock.tasks.isEmpty())
            } finally { engine.close();assertTrue(engine.awaitClosed(5000)) }
            assertEquals(0,local.variables.stateSubscriptionCount);assertEquals(1,port.closed.get())
        }
    }
    @Test fun timeoutEndsTheInvocationEvenWhenTheWaitIsNestedAndContinueOnErrorIsSet() {
        LocalRuntimeHost(null,ShellExecutor("/bin/sh")).use { local ->
            val clock=Clock();val port=Port()
            val host=object:RuntimeHost by local { override val conditionObservations=port;override val waitClock=clock }
            val done=CompletableFuture<ExecutionRecord>()
            val engine=RuleEngine("wait-timeout",host=host,configureHandlers={ handlers ->
                handlers.register(StateConditions.SCREEN_ON,ActionHandler { _,_,_->false },ConditionHandler { it==true })
            },changed={if(it.status!=RunStatus.RUNNING)done.complete(it)})
            try {
                val wait=ControlCapabilities.withWait(ScriptNode(provider=ControlCapabilities.WAIT,continueOnError=true),
                    WaitUntilSpec(condition=FlowCondition(node=ScriptNode(provider=StateConditions.SCREEN_ON)),timeoutMs="50"))
                val group=ScriptNode(provider=FlowCapabilities.IF,configuration=FlowCapabilities.config(FlowSpec(branches=listOf(FlowBranch(
                    condition=FlowCondition(node=ScriptNode(language=Language.MVEL,source="true")),block=FlowBlock(listOf(wait,mark())))))))
                engine.run(RuleDefinition(hook=null,actions=listOf(group,mark().copy(id="root-tail"))))
                port.registered.get(3,TimeUnit.SECONDS);clock.advance(50)
                val result=done.get(5,TimeUnit.SECONDS)
                assertEquals(result.error,RunStatus.TIMED_OUT,result.status)
                assertFalse(result.steps.any { it.nodeId in setOf("continued","root-tail") })
                port.ready()
            } finally { engine.close();assertTrue(engine.awaitClosed(5000)) }
            assertTrue(clock.tasks.isEmpty());assertEquals(1,port.closed.get())
        }
    }
    @Test fun eventWaitContainersSubscribeAlongsideFourPendingLeaves() {
        LocalRuntimeHost(null,ShellExecutor("/bin/sh")).use { local ->
            val seeds=LinkedBlockingQueue<Pair<WaitObservationRequest,CompletableFuture<WaitUpdate>>>()
            val leaves=LinkedBlockingQueue<CompletableFuture<Any?>>()
            val closed=AtomicInteger()
            val port=object:ConditionObservationPort {
                override fun supports(provider:String)=provider==StateConditions.SCREEN_ON
                override fun subscribe(request:WaitObservationRequest,publish:(WaitUpdate)->Unit):WaitObservationLease {
                    val seed=CompletableFuture<WaitUpdate>()
                    seeds.offer(request to seed)
                    return object:WaitObservationLease {
                        override val initial=seed
                        override fun close() { closed.incrementAndGet() }
                    }
                }
            }
            val host=object:RuntimeHost by local { override val conditionObservations=port }
            val done=CompletableFuture<ExecutionRecord>()
            val retired=CountDownLatch(1)
            val engine=RuleEngine("wait-leaf-budget",host=host,configureHandlers={ handlers ->
                handlers.register(StateConditions.SCREEN_ON,
                    ActionHandler { _,_,_->error("must use observed state") },ConditionHandler { it==true })
                handlers.register("fixture.pending.leaf",ActionHandler { _,_,_->
                    val future=CompletableFuture<Any?>();leaves.offer(future)
                    PendingAction(future) { future.cancel(false) }
                },ConditionHandler { false })
            },changed={if(it.status!=RunStatus.RUNNING)done.complete(it)})
            try {
                val waits=List(5) { ControlCapabilities.withWait(ScriptNode(provider=ControlCapabilities.WAIT),
                    WaitUntilSpec(condition=FlowCondition(node=ScriptNode(provider=StateConditions.SCREEN_ON)))) }
                val scope=ScriptNode(provider=ExecutionDomains.ACTION,configuration=ExecutionDomains.config(
                    ExecutionDomainSpec(execution=FlowExecution.PARALLEL,
                        actions=waits+List(4) { ScriptNode(provider="fixture.pending.leaf") })))
                engine.run(RuleDefinition(hook=null,actions=listOf(scope)),
                    retirementLease=AutoCloseable { retired.countDown() })
                // All five event subscriptions and four leaves must start before any completes.
                val subscriptions=List(5) { requireNotNull(seeds.poll(5,TimeUnit.SECONDS)) }
                val pending=List(4) { requireNotNull(leaves.poll(5,TimeUnit.SECONDS)) }
                assertFalse(done.isDone)
                pending.forEach { it.complete(true) }
                subscriptions.forEach { (request,seed)->seed.complete(WaitUpdate(samples=
                    request.conditions.associate { it.id to ObservedCondition { _,_->true } })) }
                val result=done.get(5,TimeUnit.SECONDS)
                assertEquals(result.error,RunStatus.SUCCESS,result.status)
                assertTrue(retired.await(5,TimeUnit.SECONDS))
                assertEquals(5,closed.get())
            } finally { engine.close();assertTrue(engine.awaitClosed(5000)) }
        }
    }

}
